package io.codiqo.maven.timemachine.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.api.client.http.HttpStatusCodes;
import com.google.common.collect.Lists;
import com.google.common.io.BaseEncoding;
import com.google.common.net.HttpHeaders;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class ReleaseDateClientTest {
    private static final String POM_PATH = "/maven2/org/apache/maven/plugins/maven-enforcer-plugin/3.6.3/maven-enforcer-plugin-3.6.3.pom";
    private static final String LAST_MODIFIED = "Fri, 15 May 2026 10:39:16 GMT";
    private static final Artifact POM = new DefaultArtifact("org.apache.maven.plugins", "maven-enforcer-plugin", "pom", "3.6.3");

    private final List<String> requests = Lists.newCopyOnWriteArrayList();
    private final List<String> authorizations = Lists.newCopyOnWriteArrayList();
    private HttpServer server;
    private RepositorySystemSession session;
    private ReleaseDateClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::answer);
        server.start();
        session = mock(RepositorySystemSession.class);
        client = new ReleaseDateClient();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void readsLastModifiedOfTheReleasePom() {
        Optional<Instant> publishedAt = client.publishedAt(session, repository("/maven2"), POM);

        assertEquals(Optional.of(Instant.parse("2026-05-15T10:39:16Z")), publishedAt);
        assertEquals(List.of("HEAD " + POM_PATH), requests);
    }

    @Test
    void sendsTheRepositoryCredentials() {
        RemoteRepository repo = new RemoteRepository.Builder(repository("/maven2/"))
                .setAuthentication(new AuthenticationBuilder().addUsername("reader").addPassword("secret").build())
                .build();

        assertTrue(client.publishedAt(session, repo, POM).isPresent());
        assertEquals(List.of("Basic " + BaseEncoding.base64().encode("reader:secret".getBytes(StandardCharsets.UTF_8))), authorizations);
    }

    @Test
    void emptyWhenTheRepositoryHasNoSuchRelease() {
        assertEquals(Optional.empty(), client.publishedAt(session, repository("/other"), POM));
    }

    @Test
    void asksNothingOffline() {
        when(session.isOffline()).thenReturn(true);

        assertEquals(Optional.empty(), client.publishedAt(session, repository("/maven2"), POM));
        assertTrue(requests.isEmpty());
    }

    private RemoteRepository repository(String path) {
        String url = String.format("http://%s:%d%s", server.getAddress().getHostString(), server.getAddress().getPort(), path);
        return new RemoteRepository.Builder("central", "default", url).build();
    }

    private void answer(HttpExchange exchange) throws IOException {
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
        Optional.ofNullable(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION)).ifPresent(authorizations::add);
        if (POM_PATH.equals(exchange.getRequestURI().getPath())) {
            exchange.getResponseHeaders().add(HttpHeaders.LAST_MODIFIED, LAST_MODIFIED);
            exchange.sendResponseHeaders(HttpStatusCodes.STATUS_CODE_OK, -1);
        } else {
            exchange.sendResponseHeaders(HttpStatusCodes.STATUS_CODE_NOT_FOUND, -1);
        }
        exchange.close();
    }
}
