package io.codiqo.util;

import java.net.URI;
import java.net.URISyntaxException;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.jgit.transport.URIish;

import lombok.experimental.UtilityClass;

@UtilityClass
public class RepositoryUrls {
    /**
     * The repository URL Codiqo stores and shows for a project, without the URL's user and password. A CI job often
     * clones with a token as the URL's user (GitHub takes a personal access token there, {@code https://<token>@github.com/...}),
     * and JGit's {@link URIish#toString()} drops only the password: the token went to Codiqo with every index batch and
     * submission, was stored as the project's repository URL and shown in codiqo-web. The server identifies a repository
     * without the user part, so dropping it changes no match.
     */
    public static URI toUri(String raw) throws URISyntaxException {
        String normalized = Strings.CS.removeStart(StringUtils.trim(raw), "scm:git:");
        URIish uriIsh = new URIish(normalized).setUser(null).setPass(null);
        if (StringUtils.isNotEmpty(uriIsh.getScheme())) {
            return URI.create(uriIsh.toString());
        }

        String path = Strings.CS.removeStart(uriIsh.getPath(), "/");
        return new URI("https", uriIsh.getHost(), "/" + path, null);
    }
}