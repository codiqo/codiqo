package io.codiqo.llm;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import com.google.common.collect.Sets;
import com.google.common.io.BaseEncoding;

/**
 * The credentials an {@code .npmrc} holds, which npm, pnpm and Yarn 1 read alike: each {@code _authToken}, {@code _auth}
 * and {@code _password}, for whichever registry its line names, and the password in a URL, where a proxy's is. A comment
 * is read like any other line, since a login that somebody switched off can still be valid. A token that stands in a URL
 * as the user, without a password, is not recognised: nothing tells it from a name.
 */
public final class NpmrcSecrets extends ImmutableTriple<Set<String>, Set<String>, Set<String>> {
    /** a key may stand in quotes as well; the signs that begin a comment end a value, and neither Base64 nor a bearer token has them */
    private static final Pattern LOGIN = Pattern.compile("_(authToken|auth|password)[\"']?\\h*=\\h*[\"']?([^\"'\\s;#]+)");
    private static final Pattern USERNAME = Pattern.compile("username[\"']?\\h*=\\h*[\"']?([^\"'\\s;#]+)");
    /**
     * npm takes one with a question mark behind its name as well, and pnpm one with a default there. It ends on its line:
     * a brace that a comment leaves open would otherwise take in every line up to the next one that closes, logins included.
     */
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\w+)(?:\\?|:?-([^${}\\v]*))?}");

    private NpmrcSecrets(Set<String> values, Set<String> variables, Set<String> usernames) {
        super(values, variables, usernames);
    }
    /** each credential as the file gives it to npm, and the password behind it */
    public Set<String> getValues() {
        return getLeft();
    }
    /** the environment variables the file takes a credential from, whose own names may not say that they hold one */
    public Set<String> getVariables() {
        return getMiddle();
    }
    public Set<String> getUsernames() {
        return getRight();
    }
    private void addLogin(String kind, String written) {
        getValues().add(written);
        /** npm keeps a password as its Base64 text, and an {@code _auth} as that of the user, a colon and the password, or of a token alone */
        if (BooleanUtils.and(new boolean[] { BooleanUtils.negate("authToken".equals(kind)), BaseEncoding.base64().canDecode(written) })) {
            String decoded = new String(BaseEncoding.base64().decode(written), StandardCharsets.UTF_8);
            getValues().add("auth".equals(kind) ? decoded.substring(decoded.indexOf(':') + 1) : decoded);
        }
    }
    /** @param environment what npm puts in the place of a variable the file names */
    public static NpmrcSecrets read(String npmrc, Map<String, String> environment) {
        Set<String> variables = Stream.of(LOGIN, MavenSettingsSecrets.URL_CREDENTIALS)
                .flatMap(pattern -> pattern.matcher(npmrc).results())
                .flatMap(credential -> VARIABLE.matcher(credential.group(2)).results())
                .map(variable -> variable.group(1))
                .collect(Collectors.toSet());
        NpmrcSecrets toReturn = new NpmrcSecrets(Sets.newHashSet(), variables, Sets.newHashSet());

        /** once more as if no variable had a value: a default is a credential that the file holds, whether npm uses it or not */
        for (Map<String, String> known : List.of(environment, Map.<String, String>of())) {
            String text = resolved(npmrc, known);
            LOGIN.matcher(text).results().forEach(login -> toReturn.addLogin(login.group(1), login.group(2)));
            USERNAME.matcher(text).results().forEach(username -> toReturn.getUsernames().add(username.group(1)));
            MavenSettingsSecrets.URL_CREDENTIALS.matcher(text).results().forEach(url -> {
                toReturn.getUsernames().add(MavenSettingsSecrets.percentDecoded(url.group(1)));
                toReturn.getValues().add(url.group(2));
                toReturn.getValues().add(MavenSettingsSecrets.percentDecoded(url.group(2)));
            });
        }
        return toReturn;
    }
    /** what npm reads where a text names variables, as it does in its configuration and in the variables that configure it */
    public static String resolved(String written, Map<String, String> environment) {
        return VARIABLE.matcher(written).replaceAll(variable -> Matcher.quoteReplacement(
                StringUtils.defaultIfEmpty(environment.get(variable.group(1)), StringUtils.defaultString(variable.group(2)))));
    }
}
