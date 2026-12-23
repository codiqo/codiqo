package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import lombok.experimental.UtilityClass;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Scrubs the values of the environment's secrets out of what leaves the machine: the review's trace, a halt's text and
 * every request a review's agents make of the model. The agents may run any command and read any file, so a tool output
 * can hold a secret the build's environment holds as well, most often a registry password from
 * {@code ~/.m2/settings.xml}. A secret that is in no such variable is not recognised. The same rules as the GitHub Action's log redaction, which runs only after the submission: the
 * variables it names and every variable whose name says it holds a secret, raw and Base64-encoded.
 */
@UtilityClass
public class SecretRedaction {
    public static final String PLACEHOLDER = "***";
    /** the variable the GitHub Action lists the caller's secret names in, newline or comma separated */
    public static final String REDACT_NAMES_VARIABLE = "CODIQO_REDACT_ENV_NAMES";

    /** shorter values are too likely to be ordinary words */
    private static final int MIN_LENGTH = 8;
    /** a password of letters alone is an ordinary word up to this length, and taken for a generated token from it on */
    private static final int WORD_LIMIT = 16;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String NAME_SEPARATORS = "," + StringUtils.LF;
    private static final Set<String> ALWAYS = Set.of("CODIQO_API_KEY", "CODIQO_SETTINGS_XML");
    private static final Pattern SECRET_NAME = Pattern.compile("(?i).*(TOKEN|SECRET|PASSWORD|PASSWD|API_?KEY|PRIVATE_?KEY|CREDENTIAL).*");

    public void redact(JsonNode document, Map<String, String> environment) {
        List<String> secrets = secrets(environment);
        if (CollectionUtils.isNotEmpty(secrets)) {
            redact(document, secrets);
        }
    }
    /**
     * The body of a request to the model without the environment's secrets. A value that reads as an ordinary word stays,
     * unlike in a trace: a database password such as {@code postgres}, common in a CI job, is also a package, a path and
     * a dependency name, and masking it would have the agents review code and cite paths that do not exist.
     *
     * @param body a JSON document
     */
    public byte[] redactModelRequest(byte[] body, Map<String, String> environment) {
        List<String> secrets = secrets(environment).stream().filter(not(SecretRedaction::isWord)).toList();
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
    /** the variables of the environment that hold a secret: those the Action or the caller names, and those named like one */
    public Set<String> secretNames(Map<String, String> environment) {
        Set<String> named = Sets.newHashSet(ALWAYS);
        named.addAll(Splitter.on(CharMatcher.anyOf(NAME_SEPARATORS)).trimResults().omitEmptyStrings().splitToList(environment.getOrDefault(REDACT_NAMES_VARIABLE, StringUtils.EMPTY)));

        return environment.keySet().stream()
                .filter(name -> BooleanUtils.or(new boolean[] { named.contains(name), SECRET_NAME.matcher(name).matches() }))
                .collect(Collectors.toSet());
    }
    private boolean isWord(String secret) {
        return BooleanUtils.and(new boolean[] { StringUtils.isAlpha(secret), StringUtils.length(secret) < WORD_LIMIT });
    }
    /** longest first, so a secret that contains another is not left partly in place */
    private List<String> secrets(Map<String, String> environment) {
        Set<String> toReturn = Sets.newHashSet();
        for (String name : secretNames(environment)) {
            String value = environment.get(name);
            for (String variant : List.of(value, Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)))) {
                if (StringUtils.length(variant) >= MIN_LENGTH) {
                    toReturn.add(variant);
                }
            }
        }
        List<String> sorted = Lists.newArrayList(toReturn);
        sorted.sort(Comparator.comparingInt(String::length).reversed());
        return sorted;
    }
}
