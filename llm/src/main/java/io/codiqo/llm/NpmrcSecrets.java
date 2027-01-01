package io.codiqo.llm;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.Sets;
import com.google.common.io.BaseEncoding;

import lombok.experimental.UtilityClass;

/**
 * The registry logins of an {@code .npmrc}, which npm, pnpm and Yarn 1 read alike: each {@code _authToken},
 * {@code _auth} and {@code _password}, for whichever registry its line names.
 */
@UtilityClass
public class NpmrcSecrets {
    private static final String LOGIN = "_(?:authToken|auth|password)\\h*=\\h*[\"']?";
    private static final Pattern WRITTEN = Pattern.compile(LOGIN + "([^\"'\\s$]+)");
    private static final Pattern FROM_VARIABLE = Pattern.compile(LOGIN + "\\$\\{(\\w+)");

    /**
     * Each login the file holds, as it stands there and with the password behind it: npm keeps a {@code _password} as its
     * Base64 text, and an {@code _auth} as that of the user, a colon and the password.
     */
    public Set<String> values(String npmrc) {
        Set<String> toReturn = Sets.newHashSet();
        for (String login : found(WRITTEN, npmrc)) {
            toReturn.add(login);
            if (BaseEncoding.base64().canDecode(login)) {
                String decoded = new String(BaseEncoding.base64().decode(login), StandardCharsets.UTF_8);
                toReturn.add(decoded);
                toReturn.add(StringUtils.substringAfter(decoded, ":"));
            }
        }
        return toReturn;
    }
    /** the environment variables the file takes a login from, whose own names may not say that they hold one */
    public Set<String> variables(String npmrc) {
        return found(FROM_VARIABLE, npmrc);
    }
    private static Set<String> found(Pattern pattern, String npmrc) {
        return pattern.matcher(npmrc).results().map(match -> match.group(1)).collect(Collectors.toSet());
    }
}
