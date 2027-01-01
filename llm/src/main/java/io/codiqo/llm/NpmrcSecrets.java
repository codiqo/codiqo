package io.codiqo.llm;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.MatchResult;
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
 * is read like any other line, since a login that somebody switched off can still be valid. Not recognised are a token
 * that stands in a URL as the user, without a password, since nothing tells it from a name, and a client key that the file
 * holds itself ({@code key}), in whose place npm now wants the path of a file.
 */
public final class NpmrcSecrets extends ImmutableTriple<Set<String>, Set<String>, Set<String>> {
    /** a key may stand in quotes, as its value may */
    private static final Pattern LOGIN = Pattern.compile("_(authToken|auth|password)[\"']?\\h*=\\h*[\"']?([^\"'\\s]+)");
    /**
     * The user and the password in an address, percent-encoded there or not. A user can be an e-mail address, a password that
     * holds an {@code @} is often pasted as it is, and pnpm takes a proxy without the scheme in front.
     */
    private static final Pattern ADDRESS = Pattern.compile("(?:://|proxy[\"']?\\h*=\\h*[\"']?)([^\\s/:]*):([^\\s/]+)@");
    private static final Pattern USERNAME = Pattern.compile("username[\"']?\\h*=\\h*[\"']?([^\"'\\s]+)");
    /** a comment behind a value; a line that is one as a whole stays */
    private static final Pattern COMMENT = Pattern.compile("(?m)^([;#\\s]*[^;#\\v]*).*");
    /**
     * npm takes one with a question mark behind its name as well, and pnpm one with a default there. It ends on its line:
     * a brace that a comment leaves open would otherwise take in every line up to the next one that closes, logins included.
     */
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\w+)(?:\\?|:?-([^${}\\v]*))?}");
    /** a login that the file leaves open: a variable without a value, or a template such as {@code <password>} */
    private static final Pattern UNKNOWN = Pattern.compile(VARIABLE.pattern() + "|^<[A-Za-z_-]+>$");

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
    private void addLogin(String kind, String login) {
        add(login);
        /** npm keeps a password as its Base64 text, and an {@code _auth} as that of the user, a colon and the password, or of a token alone */
        if (BooleanUtils.and(new boolean[] { BooleanUtils.negate("authToken".equals(kind)), BaseEncoding.base64().canDecode(login) })) {
            String decoded = new String(BaseEncoding.base64().decode(login), StandardCharsets.UTF_8);
            getValues().add("auth".equals(kind) ? decoded.substring(decoded.indexOf(':') + 1) : decoded);
        }
    }
    /**
     * An open login is no credential, and as one it would be taken out of the code under review: the line of a workflow that
     * names the same variable, or every XML element {@code <password>}.
     */
    private void add(String credential) {
        if (BooleanUtils.negate(UNKNOWN.matcher(credential).find())) {
            getValues().add(credential);
        }
    }
    /** @param environment what npm puts in the place of a variable the file names */
    public static NpmrcSecrets read(String npmrc, Map<String, String> environment) {
        List<MatchResult> variables = Stream.of(LOGIN, ADDRESS)
                .flatMap(pattern -> pattern.matcher(npmrc).results())
                .flatMap(credential -> VARIABLE.matcher(credential.group(2)).results())
                .toList();
        NpmrcSecrets toReturn = new NpmrcSecrets(Sets.newHashSet(), variables.stream().map(variable -> variable.group(1)).collect(Collectors.toSet()), Sets.newHashSet());
        /** a default can be a part of a login, which the file then never spells as a whole */
        variables.stream().map(variable -> variable.group(2)).filter(Objects::nonNull).forEach(toReturn.getValues()::add);

        /**
         * npm ends a value at the sign of a comment, before it fills in a variable, whose value may hold that sign. In quotes
         * the sign ends nothing, which these patterns do not see: so the file is read whole as well, or a login that holds the
         * sign would stay in what the model reads. And each is read once more as if no variable had a value, since the default
         * behind one is a login that the file holds.
         */
        String uncommented = COMMENT.matcher(npmrc).replaceAll("$1");
        for (String text : List.of(resolved(npmrc, environment), resolved(npmrc, Map.of()), resolved(uncommented, environment), resolved(uncommented, Map.of()))) {
            LOGIN.matcher(text).results().forEach(login -> toReturn.addLogin(login.group(1), login.group(2)));
            USERNAME.matcher(text).results().forEach(username -> toReturn.getUsernames().add(username.group(1)));
            ADDRESS.matcher(text).results().forEach(address -> {
                toReturn.getUsernames().add(MavenSettingsSecrets.percentDecoded(address.group(1)));
                for (String password : MavenSettingsSecrets.passwords(address.group(2))) {
                    toReturn.add(password);
                    toReturn.add(MavenSettingsSecrets.percentDecoded(password));
                }
            });
        }
        return toReturn;
    }
    /**
     * A text with the values of the variables it names, as npm reads its configuration and the variables that configure it.
     * One without a value gives way to the default that pnpm takes behind its name, and else stays as it is written: an
     * empty text in its place would make a credential of a token's fixed first part, which can be a word of the code.
     */
    public static String resolved(String written, Map<String, String> environment) {
        return VARIABLE.matcher(written).replaceAll(variable -> Matcher.quoteReplacement(
                StringUtils.firstNonEmpty(environment.get(variable.group(1)), variable.group(2), variable.group())));
    }
}
