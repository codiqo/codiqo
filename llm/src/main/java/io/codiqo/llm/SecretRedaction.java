package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.exception.ExceptionUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.escape.Escaper;
import com.google.common.net.PercentEscaper;
import com.google.common.net.UrlEscapers;
import com.google.common.xml.XmlEscapers;

import lombok.experimental.UtilityClass;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Scrubs the values of the environment's secrets out of what leaves the machine: the review's trace, a halt's text and
 * every request a review's agents make of the model. The agents may run any command and read any file, so a tool output
 * can hold a secret of the build, most often a registry password from {@code ~/.m2/settings.xml}. The secrets are the
 * variables the GitHub Action's own log redaction names, which runs only after the submission, every variable whose name
 * says it holds a secret, and the credentials of the Maven settings ({@link MavenSettingsSecrets}) and of the npm
 * configuration ({@link NpmrcSecrets}), each as it is and as a log, a URL, a JSON or an XML document writes it. A secret
 * in another file is not recognised.
 */
@UtilityClass
public class SecretRedaction {
    public static final String PLACEHOLDER = "***";
    /** the variable the GitHub Action lists the caller's secret names in, newline or comma separated */
    public static final String REDACT_NAMES_VARIABLE = "CODIQO_REDACT_ENV_NAMES";

    /** shorter values are too likely to be ordinary words */
    private static final int MIN_LENGTH = 8;
    /** a generated password can be shorter: six or seven characters that mix both cases and digits are no ordinary word */
    private static final Pattern SHORT_TOKEN = Pattern.compile("(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9])\\S{6,}");
    /** a password of letters in one case is an ordinary word up to this length, and taken for a generated token from it on */
    private static final int WORD_LIMIT = 16;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String NAME_SEPARATORS = "," + StringUtils.LF;
    private static final String SETTINGS_VARIABLE = "CODIQO_SETTINGS_XML";
    /** the GitLab template hands the settings to the job's script, and so to everything it starts, under the second name */
    private static final Set<String> SETTINGS_VARIABLES = Set.of(SETTINGS_VARIABLE, "CODIQO_IN_SETTINGS_XML");
    /** no variable of a run: what npm's user configuration holds is kept under this name beside the environment's own */
    private static final String NPMRC_VARIABLE = "CODIQO_NPMRC";
    /**
     * npm reads the file this variable names instead of {@code ~/.npmrc}: GitHub's setup-node sets it for a registry, and
     * npm's own documentation writes it in small letters, which it takes as well
     */
    private static final List<String> NPMRC_LOCATION_VARIABLES = List.of("NPM_CONFIG_USERCONFIG", "npm_config_userconfig");
    private static final String IN_HOME = "~/";
    private static final Set<String> ALWAYS = Sets.union(SETTINGS_VARIABLES, Set.of("CODIQO_API_KEY", NPMRC_VARIABLE));
    /** a line of a multi-line secret this long is part of a key; a shorter one can be any document's */
    private static final int KEY_LINE_LENGTH = 40;
    /** a name that ends in what it points to a secret by, such as {@code SECRETS_DIR} or {@code AWS_SECRET_NAME}, holds none itself */
    private static final Pattern SECRET_NAME = Pattern.compile("(?i)(?!.*_(?:NAME|DIR|PATH|FILE)$).*(TOKEN|SECRET|PASSWORD|PASSWD|PASSPHRASE|API[_-]?KEY|PRIVATE_?KEY|CREDENTIAL).*");
    /** the agents' shells do not work without these, so a value in one that happens to equal a secret does not remove it */
    private static final Set<String> SHELL_VARIABLES = Set.of("PATH", "HOME", "USER", "SHELL", "PWD", "TMPDIR", "JAVA_HOME");
    /** what JavaScript's {@code encodeURIComponent} writes, which leaves more characters as they are than Guava's escapers */
    private static final Escaper URI_COMPONENT = new PercentEscaper("-_.!~*'()", false);

    /**
     * The process's environment with the user's Maven settings and npm configuration in it, as the GitHub Action hands the
     * settings to its own redaction: the Action writes them to {@code ~/.m2/settings.xml} and passes them to no variable
     * of the run, while a developer's have no variable at all, and that file is where agents were seen to print registry
     * passwords from. A login to an npm registry leaves its token in npm's user configuration the same way.
     */
    public Map<String, String> environment() {
        return withCredentialFiles(System.getenv());
    }
    public Map<String, String> withCredentialFiles(Map<String, String> process) {
        return withCredentialFiles(process, FileUtils.getUserDirectory().toPath());
    }
    @VisibleForTesting
    public Map<String, String> withCredentialFiles(Map<String, String> process, Path home) {
        Map<String, List<Path>> files = Map.of(
                SETTINGS_VARIABLE, List.of(home.resolve(".m2").resolve("settings.xml")),
                NPMRC_VARIABLE, npmConfigurations(process, home));
        try {
            Map<String, String> toReturn = Maps.newHashMap(process);
            for (Map.Entry<String, List<Path>> credentials : files.entrySet()) {
                List<String> texts = Lists.newArrayList();
                for (Path file : credentials.getValue()) {
                    if (BooleanUtils.and(new boolean[] { Files.isRegularFile(file), Files.isReadable(file) })) {
                        texts.add(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
                    }
                }
                if (CollectionUtils.isNotEmpty(texts)) {
                    toReturn.putIfAbsent(credentials.getKey(), Joiner.on(StringUtils.LF).join(texts));
                }
            }
            return toReturn;
        } catch (IOException err) {
            return ExceptionUtils.wrapAndThrow(err);
        }
    }
    /** the home directory's own beside the one a variable names, though npm reads only the latter: a login writes to whichever its tool knows */
    private List<Path> npmConfigurations(Map<String, String> process, Path home) {
        Stream<Path> named = NPMRC_LOCATION_VARIABLES.stream()
                .map(process::get)
                .filter(StringUtils::isNotEmpty)
                .map(file -> NpmrcSecrets.resolved(file, process))
                .map(file -> Strings.CS.startsWith(file, IN_HOME) ? home.resolve(Strings.CS.removeStart(file, IN_HOME)) : Path.of(file));
        return Stream.concat(Stream.of(home.resolve(".npmrc")), named).distinct().toList();
    }
    public void redact(JsonNode document, Map<String, String> environment) {
        List<String> secrets = secrets(environment);
        if (CollectionUtils.isNotEmpty(secrets)) {
            redact(document, secrets);
        }
    }
    /**
     * The body of a request to the model without the environment's secrets, but for the {@link #isOrdinary ordinary}
     * ones, which a trace loses: a database password such as {@code postgres}, common in a CI job, is also a package, a
     * path and a dependency name, and masking it would have the agents review code and cite paths that do not exist.
     *
     * @param body a JSON document
     */
    public byte[] redactModelRequest(byte[] body, Map<String, String> environment) {
        List<String> secrets = secrets(environment).stream().filter(not(SecretRedaction::isOrdinary)).toList();
        if (CollectionUtils.isEmpty(secrets)) {
            return body;
        }

        JsonNode document = MAPPER.readTree(body);
        redact(document, secrets);
        return MAPPER.writeValueAsBytes(document);
    }
    public String redactText(String text, Map<String, String> environment) {
        return scrub(StringUtils.defaultString(text), secrets(environment));
    }
    private void redact(JsonNode node, List<String> secrets) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                if (field.getValue().isString()) {
                    object.put(field.getKey(), scrub(field.getValue().stringValue(), secrets));
                } else {
                    redact(field.getValue(), secrets);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                if (array.get(i).isString()) {
                    array.set(i, array.stringNode(scrub(array.get(i).stringValue(), secrets)));
                } else {
                    redact(array.get(i), secrets);
                }
            }
        }
    }
    private String scrub(String value, List<String> secrets) {
        String toReturn = value;
        for (String secret : secrets) {
            toReturn = Strings.CS.replace(toReturn, secret, PLACEHOLDER);
        }
        return toReturn;
    }
    /**
     * The variables of the environment that hold a secret: those the Action or the caller names, those the Maven settings
     * or the npm configuration take a credential from, and those named like one.
     */
    public Set<String> secretNames(Map<String, String> environment) {
        Set<String> named = Sets.newHashSet(ALWAYS);
        named.addAll(Splitter.on(CharMatcher.anyOf(NAME_SEPARATORS)).trimResults().omitEmptyStrings().splitToList(environment.getOrDefault(REDACT_NAMES_VARIABLE, StringUtils.EMPTY)));
        SETTINGS_VARIABLES.stream().filter(environment::containsKey).forEach(name -> named.addAll(MavenSettingsSecrets.read(environment.get(name), environment).getVariables()));
        named.addAll(NpmrcSecrets.read(environment.getOrDefault(NPMRC_VARIABLE, StringUtils.EMPTY), environment).getVariables());
        /** settings that name a file under {@code ${env.HOME}} do not make the home directory a secret */
        named.removeAll(SHELL_VARIABLES);

        return environment.keySet().stream()
                .filter(name -> BooleanUtils.or(new boolean[] { named.contains(name), isSecretName(name) }))
                .collect(Collectors.toSet());
    }
    public boolean isSecretName(String name) {
        return SECRET_NAME.matcher(name).matches();
    }
    /**
     * The variables no agent should inherit: the ones that hold a secret, and the ones whose value contains one, such as
     * a repository URL with a token in it.
     */
    public Set<String> secretBearing(Map<String, String> environment) {
        List<String> secrets = secrets(environment).stream().filter(not(SecretRedaction::isOrdinary)).toList();

        Set<String> toReturn = secretNames(environment);
        environment.entrySet().stream()
                .filter(variable -> secrets.stream().anyMatch(variable.getValue()::contains))
                .map(Map.Entry::getKey)
                .filter(not(SHELL_VARIABLES::contains))
                .forEach(toReturn::add);
        return toReturn;
    }
    /** whether a value is no secret to tell apart from ordinary text: a word in one case, or a directory or file of this machine */
    private boolean isOrdinary(String secret) {
        boolean oneCase = BooleanUtils.or(new boolean[] { StringUtils.isAllLowerCase(StringUtils.uncapitalize(secret)), StringUtils.isAllUpperCase(secret) });
        boolean word = BooleanUtils.and(new boolean[] { oneCase, StringUtils.length(secret) < WORD_LIMIT });
        File file = new File(secret);
        return BooleanUtils.or(new boolean[] { word, BooleanUtils.and(new boolean[] { file.isAbsolute(), file.exists() }) });
    }
    /** longest first, so a secret that contains another is not left partly in place */
    private List<String> secrets(Map<String, String> environment) {
        Set<String> values = Sets.newHashSet();
        Set<String> users = Sets.newHashSet();
        for (String name : secretNames(environment)) {
            String value = environment.get(name);
            if (NPMRC_VARIABLE.equals(name)) {
                /** never the file as a whole: it can be the one line {@code save-exact=true}, which repositories have as well */
                NpmrcSecrets npmrc = NpmrcSecrets.read(value, environment);
                values.addAll(npmrc.getValues());
                users.addAll(npmrc.getUsernames());
            } else if (SETTINGS_VARIABLES.contains(name)) {
                values.add(value.strip());
                MavenSettingsSecrets settings = MavenSettingsSecrets.read(value, environment);
                values.addAll(settings.getValues());
                users.addAll(settings.getUsernames());
            } else {
                values.add(value.strip());
                /** a key inside a JSON credential is one line there, its line breaks escaped, and many once it is read */
                Strings.CS.replace(value, "\\n", StringUtils.LF).lines().map(String::strip).filter(line -> line.length() >= KEY_LINE_LENGTH).forEach(values::add);
            }
        }

        return values.stream()
                .filter(StringUtils::isNotEmpty)
                .flatMap(value -> written(value, users))
                .filter(written -> BooleanUtils.or(new boolean[] { written.length() >= MIN_LENGTH, SHORT_TOKEN.matcher(written).matches() }))
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }
    /** the secret as it is and as the documents and commands an agent prints write it, a Basic auth header included */
    private Stream<String> written(String secret, Set<String> users) {
        String json = MAPPER.writeValueAsString(secret);
        return Stream.concat(
                Stream.of(secret,
                        json.substring(1, json.length() - 1),
                        XmlEscapers.xmlAttributeEscaper().escape(secret),
                        XmlEscapers.xmlContentEscaper().escape(secret),
                        UrlEscapers.urlFormParameterEscaper().escape(secret),
                        UrlEscapers.urlPathSegmentEscaper().escape(secret),
                        URI_COMPONENT.escape(secret),
                        base64(secret),
                        base64(secret + StringUtils.LF)),
                users.stream().map(user -> base64(user + ":" + secret)));
    }
    private String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
