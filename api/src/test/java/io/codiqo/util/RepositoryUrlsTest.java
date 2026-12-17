package io.codiqo.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;

import org.junit.jupiter.api.Test;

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
    @Test
    void aPortIsKept() throws Exception {
        assertEquals(URI.create("https://git.example.com:8443/team/app.git"), RepositoryUrls.toUri("https://user@git.example.com:8443/team/app.git"));
    }
}
