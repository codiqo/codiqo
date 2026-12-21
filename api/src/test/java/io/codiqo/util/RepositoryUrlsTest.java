package io.codiqo.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RepositoryUrlsTest {
    @Test
    void aTokenCloneSendsNoToken() throws Exception {
        assertEquals(URI.create("https://github.com/org/app.git"), RepositoryUrls.toUri("https://ci-token@github.com/org/app.git"));
    }
    @Test
    void aUserAndPasswordAreBothLeftOut() throws Exception {
        assertEquals(URI.create("https://github.com/org/app.git"), RepositoryUrls.toUri("scm:git:https://x-access-token:secret@github.com/org/app.git"));
    }
    @Test
    void anSshUrlKeepsItsHostAndPath() throws Exception {
        assertEquals(URI.create("ssh://github.com/org/app.git"), RepositoryUrls.toUri("ssh://git@github.com/org/app.git"));
    }
    @Test
    void theScpFormBecomesHttps() throws Exception {
        assertEquals(URI.create("https://github.com/org/app.git"), RepositoryUrls.toUri("git@github.com:org/app.git"));
    }
    /** Maven SCM also accepts {@code |} after {@code scm:} and the provider name */
    @Test
    void thePipeFormLosesItsUserAndPassword() {
        assertEquals("scm:git|https://git.example.com/app/%zz", RepositoryUrls.withoutCredentials("scm:git|https://ci:glcbt-secret@git.example.com/app/%zz"));
    }
    /** JGit reads these as scp-like paths, so its own clean-up would leave the user and password inside the path */
    @ParameterizedTest
    @ValueSource(strings = {
            "scm:svn:https://user:secret@svn.example.com/app",
            "https://user:secret@git.example.com:notaport/app.git" })
    void aUrlJGitReadsAsAPathSendsNoCredentials(String url) throws Exception {
        assertFalse(RepositoryUrls.toUri(url).toString().contains("secret"), url);
    }
    @Test
    void aPortIsKept() throws Exception {
        assertEquals(URI.create("https://git.example.com:8443/team/app.git"), RepositoryUrls.toUri("https://user@git.example.com:8443/team/app.git"));
    }
    /** each URL as written, then without its user and password; the rest stays character for character */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "https://gitlab-ci-token:glcbt-secret@gitlab.com/group/app.git | https://gitlab.com/group/app.git",
            "https://ci-token@github.com/org/app.git | https://github.com/org/app.git",
            "HTTPS://CI-TOKEN@GitHub.com/org/app.git | HTTPS://GitHub.com/org/app.git",
            "scm:git:https://user:p@ss@git.example.com:8443/app.git | scm:git:https://git.example.com:8443/app.git",
            "dav:https://deployer:secret@repo.example/releases | dav:https://repo.example/releases",
            "ssh://git:secret@git.example.com/app.git | ssh://git.example.com/app.git",
            "https://john@corp.example:glcbt-secret@git.example.com/app.git | https://git.example.com/app.git",
            "ssh://john@corp.example:secret@git.example.com/app.git | ssh://git.example.com/app.git",
            "https://user:pa ss@git.example.com/app.git | https://git.example.com/app.git",
            "scm:svn:https://user:secret@svn.example.com/app | scm:svn:https://svn.example.com/app",
            "ssh://git@github.com/org/app.git | ssh://github.com/org/app.git",
            "scm:git:git@github.com:org/app.git | scm:git:git@github.com:org/app.git",
            "git@github.com:org/app.git | git@github.com:org/app.git",
            "https://git.example.com:8443/app.git | https://git.example.com:8443/app.git",
            "https://repo.example/maven2?user=a@b | https://repo.example/maven2?user=a@b",
            "https://repo.example/releases/@scope/pkg | https://repo.example/releases/@scope/pkg",
            "https://token@repo.example/not a valid url | https://repo.example/not a valid url",
            "file:///var/repo@1 | file:///var/repo@1",
            "/var/repos/app.git | /var/repos/app.git" })
    void aUrlLosesOnlyItsUserAndPassword(String url, String expected) {
        assertEquals(expected, RepositoryUrls.withoutCredentials(url));
    }
}
