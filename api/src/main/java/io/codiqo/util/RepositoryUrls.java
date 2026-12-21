package io.codiqo.util;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.jgit.transport.URIish;

import lombok.experimental.UtilityClass;

@UtilityClass
public class RepositoryUrls {
    /**
     * The user info in front of a URL's host, after a scheme and any {@code scm:git:} or {@code dav:} style prefixes,
     * Maven SCM's {@code scm:git|} form included (group 1 is everything before it). It runs to the last {@code @} before the first {@code /}, {@code ?} or
     * {@code #}, so a user or a password holding an {@code @} (an e-mail address as the user) is matched whole; an
     * {@code @} after the authority belongs to the path, query or fragment and is left alone. The scp form
     * {@code git@host:path} has no scheme and no password, and is not matched.
     */
    private static final Pattern USER_INFO = Pattern.compile("^(\\s*(?:[A-Za-z][A-Za-z0-9+.-]*[:|])*?[A-Za-z][A-Za-z0-9+.-]*://)[^/?#]*@");

    /**
     * The repository URL Codiqo stores and shows for a project, without the URL's user and password. A CI job often
     * clones with a token as the URL's user (GitHub takes a personal access token there, {@code https://<token>@github.com/...}),
     * and JGit's {@link URIish#toString()} drops only the password: the token went to Codiqo with every index batch and
     * submission, was stored as the project's repository URL and shown in codiqo-web. The server identifies a repository
     * without the user part, so dropping it changes no match. The URL loses its user info through
     * {@link #withoutCredentials} before JGit reads it: JGit takes a prefix it does not know ({@code scm:svn:}) or a port
     * that is no number for an scp-like path, and its own clean-up then leaves the user and password in that path.
     */
    public static URI toUri(String raw) throws URISyntaxException {
        String normalized = Strings.CS.removeStart(withoutCredentials(StringUtils.trim(raw)), "scm:git:");
        URIish uriIsh = new URIish(normalized).setUser(null).setPass(null);
        if (StringUtils.isNotEmpty(uriIsh.getScheme())) {
            return URI.create(uriIsh.toString());
        }

        String path = Strings.CS.removeStart(uriIsh.getPath(), "/");
        return new URI("https", uriIsh.getHost(), "/" + path, null);
    }
    /**
     * The URL as written, without the user and password in front of its host: a CI job puts its token there as the
     * user ({@code https://<token>@github.com/...}) or as user and password
     * ({@code https://gitlab-ci-token:<token>@gitlab.com/...}), and a Maven repository's URL can carry its deploy
     * credentials. The rest of the URL is kept character for character. {@link #toUri} reads a URL only after this, and
     * the populators and the commit index pass one through it before they log a URL {@link #toUri} could not parse and
     * before they send a dependency's repository. A password holding a raw {@code /}, {@code ?} or {@code #} ends the
     * match early and is left in place: such a URL is malformed, and no reader can tell where its host begins.
     */
    public static String withoutCredentials(String url) {
        return USER_INFO.matcher(url).replaceFirst("$1");
    }
}