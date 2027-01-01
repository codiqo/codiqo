package io.codiqo.llm;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.text.StringEscapeUtils;

import com.google.common.collect.Sets;

import io.netty.handler.codec.http.QueryStringDecoder;

/**
 * The credentials a Maven {@code settings.xml} holds: every element named like a secret (a server's {@code password} and
 * {@code passphrase}, a profile's {@code gpg.passphrase}), the password in a mirror's or a repository's URL and every HTTP header that carries one, where a GitLab registry's
 * token is. A comment holds none, so an example password in one masks nothing. The text is matched, never parsed as XML:
 * Maven's own reader is lenient and accepts a byte order mark, an HTML entity and an undeclared namespace prefix, each of
 * which ends a standard parser before it reaches the servers, and their passwords would then reach the model.
 */
public final class MavenSettingsSecrets extends ImmutableTriple<Set<String>, Set<String>, Set<String>> {
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern CDATA = Pattern.compile("<!\\[CDATA\\[(.*?)]]>", Pattern.DOTALL);
    /** an element that holds text alone; possessive, since a long text would otherwise overflow the matcher's stack */
    private static final Pattern LEAF = Pattern.compile("<([\\w.:-]+)(?:\\s[^>]*)?>((?:<!\\[CDATA\\[.*?]]>|[^<]++)*+)</\\1\\s*>", Pattern.DOTALL);
    /**
     * The user and the password a URL carries, percent-encoded there or not. A user can be an e-mail address, and a password
     * that holds an {@code @} is often pasted as it is.
     */
    private static final Pattern URL_CREDENTIALS = Pattern.compile("://([^\\s/:<]*):([^\\s/<]+)@");
    /** a host holds no {@code &}, which in XML begins a character reference, whose {@code #} begins no query */
    private static final Pattern HOST_AND_QUERY = Pattern.compile("@[^@&]*[?#].*");
    private static final Pattern PROPERTY = Pattern.compile("<property>(.*?)</property>", Pattern.DOTALL);
    /** headers whose names do not say secret or token: {@code Authorization}, {@code X-Auth}, {@code X-JFrog-Art-Api} */
    private static final Pattern CREDENTIAL_HEADER = Pattern.compile("(?i).*(?:auth|cookie|api).*");
    /** elements named like a secret that hold a server's id or a file: {@code gpg.passphraseServerId}, a server's {@code privateKey} */
    private static final Pattern POINTER = Pattern.compile("(?i).*(?:ServerId|Name|Dir|Path|File)|privateKey");
    /** a value taken from elsewhere as a whole, a header's scheme aside, holds no credential itself */
    private static final Pattern REFERENCE = Pattern.compile("(?:\\S+\\s+)?\\$\\{[^}]+}");
    /** Maven resolves an environment variable without the prefix as well */
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(?:env\\.)?([^}]+)}");

    private MavenSettingsSecrets(Set<String> values, Set<String> variables, Set<String> usernames) {
        super(values, variables, usernames);
    }
    /** the credentials written in the settings themselves, as they are and as the file spells them */
    public Set<String> getValues() {
        return getLeft();
    }
    /** the environment variables the settings take a credential from, whose own names may not say that they hold one */
    public Set<String> getVariables() {
        return getMiddle();
    }
    public Set<String> getUsernames() {
        return getRight();
    }
    private void add(String written) {
        String value = decoded(written);
        VARIABLE.matcher(value).results().map(found -> found.group(1)).forEach(getVariables()::add);
        if (BooleanUtils.negate(REFERENCE.matcher(value).matches())) {
            getValues().add(written);
            getValues().add(value);
            /** the token of a header such as {@code Authorization: Bearer <token>}, which is also used on its own */
            getValues().add(StringUtils.substringAfterLast(value, StringUtils.SPACE));
        }
    }
    /** @param environment what a username that names a variable is read from */
    public static MavenSettingsSecrets read(String settings, Map<String, String> environment) {
        MavenSettingsSecrets toReturn = new MavenSettingsSecrets(Sets.newHashSet(), Sets.newHashSet(), Sets.newHashSet());
        String text = COMMENT.matcher(settings).replaceAll(StringUtils.EMPTY);
        for (Pair<String, String> leaf : leaves(text)) {
            if ("username".equals(leaf.getKey())) {
                toReturn.getUsernames().add(resolved(decoded(leaf.getValue()), environment));
            } else if (isCredential(leaf.getKey())) {
                toReturn.add(leaf.getValue());
            }
        }
        PROPERTY.matcher(text).results().map(found -> leaves(found.group(1))).forEach(property -> {
            if (property.stream().anyMatch(leaf -> BooleanUtils.and(new boolean[] { "name".equals(leaf.getKey()), isCredentialHeader(decoded(leaf.getValue())) }))) {
                property.stream().filter(leaf -> "value".equals(leaf.getKey())).map(Pair::getValue).forEach(toReturn::add);
            }
        });
        URL_CREDENTIALS.matcher(text).results().forEach(found -> {
            toReturn.getUsernames().add(resolved(percentDecoded(decoded(found.group(1))), environment));
            for (String password : passwords(found.group(2))) {
                toReturn.add(password);
                toReturn.add(percentDecoded(decoded(password)));
            }
        });
        return toReturn;
    }
    /**
     * What may be the password in front of the last {@code @} before a URL's path: all of it, and the part in front of a host
     * that a query follows, which can name another address.
     */
    public static Set<String> passwords(String written) {
        return Sets.newHashSet(written, HOST_AND_QUERY.matcher(written).replaceFirst(StringUtils.EMPTY));
    }
    /** a percent sign that encodes nothing leaves the text as it is: a password is often pasted into a URL unencoded */
    public static String percentDecoded(String written) {
        try {
            return QueryStringDecoder.decodeComponent(Strings.CS.replace(written, "+", "%2B"));
        } catch (IllegalArgumentException err) {
            return written;
        }
    }
    private static String resolved(String username, Map<String, String> environment) {
        return VARIABLE.matcher(username).replaceAll(found -> Matcher.quoteReplacement(environment.getOrDefault(found.group(1), found.group())));
    }
    private static boolean isCredential(String name) {
        return BooleanUtils.and(new boolean[] { SecretRedaction.isSecretName(name), BooleanUtils.negate(POINTER.matcher(name).matches()) });
    }
    private static boolean isCredentialHeader(String name) {
        return BooleanUtils.or(new boolean[] { CREDENTIAL_HEADER.matcher(name).matches(), SecretRedaction.isSecretName(name) });
    }
    private static List<Pair<String, String>> leaves(String text) {
        return LEAF.matcher(text).results().map(found -> Pair.of(found.group(1), found.group(2).strip())).toList();
    }
    /**
     * A reference to a character that does not exist leaves the text as the file spells it: Maven refuses such settings, so
     * they are found only beside a Gradle build, and failing over them would lose the halt that is being scrubbed.
     */
    private static String decoded(String written) {
        if (CDATA.matcher(written).find()) {
            return CDATA.matcher(written).replaceAll("$1").strip();
        }
        try {
            return StringEscapeUtils.unescapeXml(written);
        } catch (IllegalArgumentException err) {
            return written;
        }
    }
}
