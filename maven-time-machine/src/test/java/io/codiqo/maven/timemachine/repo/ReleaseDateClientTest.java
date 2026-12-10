package io.codiqo.maven.timemachine.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;
import com.google.common.io.BaseEncoding;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;

/**
 * Runs the client through Resolver's real repository layout and HTTP transporter (maven-resolver-transport-apache, the
 * one Maven 3.10 ships) against a loopback server, since the publish date rides on the transporter copying
 * {@code Last-Modified} onto the downloaded file, which a mocked transporter would not show.
 */
class ReleaseDateClientTest {
    private static final String POM_FILE = "org/apache/maven/plugins/maven-enforcer-plugin/3.6.3/maven-enforcer-plugin-3.6.3.pom";
    private static final String PUBLIC_REPOSITORY = "/maven2/";
    private static final String PRIVATE_REPOSITORY = "/private/";
    private static final String LAST_MODIFIED = "Fri, 15 May 2026 10:39:16 GMT";
    private static final Artifact POM = new DefaultArtifact("org.apache.maven.plugins", "maven-enforcer-plugin", "pom", "3.6.3");
    private static final byte[] POM_CONTENT = "<project/>".getBytes(StandardCharsets.UTF_8);

    private final List<String> requests = Lists.newCopyOnWriteArrayList();
    private final List<String> authorizations = Lists.newCopyOnWriteArrayList();
    private volatile Optional<String> lastModified = Optional.of(LAST_MODIFIED);
    private HttpServer server;
    private RepositorySystem system;
    private CloseableSession session;
    private ReleaseDateClient client;

    @TempDir
    Path localRepository;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::answer);
        server.start();

        RepositorySystemSupplier supplier = new RepositorySystemSupplier();
        system = supplier.get();
        session = system.createSessionBuilder().withLocalRepositoryBaseDirectories(localRepository).build();
        client = new ReleaseDateClient(supplier.getRepositoryLayoutProvider(), supplier.getTransporterProvider());
    }

    @AfterEach
    void tearDown() {
        session.close();
        system.shutdown();
        server.stop(0);
    }

    @Test
    void readsLastModifiedOfTheReleasePom() {
        assertEquals(Optional.of(Instant.parse("2026-05-15T10:39:16Z")), client.publishedAt(session, repository(PUBLIC_REPOSITORY), POM));
        assertEquals(List.of("GET " + PUBLIC_REPOSITORY + POM_FILE), requests);
    }

    @Test
    void sendsTheRepositoryCredentials() {
        RemoteRepository repo = new RemoteRepository.Builder(repository(PRIVATE_REPOSITORY))
                .setAuthentication(new AuthenticationBuilder().addUsername("reader").addPassword("secret").build())
                .build();

        assertEquals(Optional.of(Instant.parse("2026-05-15T10:39:16Z")), client.publishedAt(session, repo, POM));
        assertEquals(List.of("Basic " + BaseEncoding.base64().encode("reader:secret".getBytes(StandardCharsets.UTF_8))), authorizations);
    }

    @Test
    void emptyWhenTheAnswerHasNoLastModified() {
        lastModified = Optional.empty();

        assertEquals(Optional.empty(), client.publishedAt(session, repository(PUBLIC_REPOSITORY), POM));
        assertEquals(List.of("GET " + PUBLIC_REPOSITORY + POM_FILE), requests);
    }

    @Test
    void emptyWhenLastModifiedIsNotADate() {
        lastModified = Optional.of("yesterday");

        assertEquals(Optional.empty(), client.publishedAt(session, repository(PUBLIC_REPOSITORY), POM));
        assertEquals(List.of("GET " + PUBLIC_REPOSITORY + POM_FILE), requests);
    }

    @Test
    void emptyWhenTheRepositoryHasNoSuchRelease() {
        assertEquals(Optional.empty(), client.publishedAt(session, repository("/other/"), POM));
        assertEquals(List.of("GET /other/" + POM_FILE), requests);
    }

    @Test
    void asksNothingOffline() {
        try (CloseableSession offline = system.createSessionBuilder().withLocalRepositoryBaseDirectories(localRepository).setOffline(true).build()) {
            assertEquals(Optional.empty(), client.publishedAt(offline, repository(PUBLIC_REPOSITORY), POM));
        }
        assertTrue(requests.isEmpty());
    }

    private RemoteRepository repository(String path) {
        String url = String.format("http://%s:%d%s", server.getAddress().getHostString(), server.getAddress().getPort(), path);
        return new RemoteRepository.Builder("central", "default", url).build();
    }

    /**
     * serves the release's POM in both repositories, the private one only to a request that carries credentials, and
     * challenges a request without them as a repository manager does: Resolver's HTTP transporter sends credentials
     * only once asked for them
     */
    private void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String authorization = exchange.getRequestHeaders().getFirst(HttpHeaderNames.AUTHORIZATION.toString());
        requests.add(exchange.getRequestMethod() + StringUtils.SPACE + path);
        Optional.ofNullable(authorization).ifPresent(authorizations::add);

        if (BooleanUtils.and(new boolean[] { (PRIVATE_REPOSITORY + POM_FILE).equals(path), Objects.isNull(authorization) })) {
            exchange.getResponseHeaders().add(HttpHeaderNames.WWW_AUTHENTICATE.toString(), "Basic realm=\"private\"");
            exchange.sendResponseHeaders(HttpResponseStatus.UNAUTHORIZED.code(), -1);
        } else if (Set.of(PUBLIC_REPOSITORY + POM_FILE, PRIVATE_REPOSITORY + POM_FILE).contains(path)) {
            lastModified.ifPresent(value -> exchange.getResponseHeaders().add(HttpHeaderNames.LAST_MODIFIED.toString(), value));
            exchange.sendResponseHeaders(HttpResponseStatus.OK.code(), POM_CONTENT.length);
            exchange.getResponseBody().write(POM_CONTENT);
        } else {
            exchange.sendResponseHeaders(HttpResponseStatus.NOT_FOUND.code(), -1);
        }
        exchange.close();
    }
}
