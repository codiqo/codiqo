package io.codiqo.maven.timemachine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.maven.artifact.repository.metadata.io.DefaultMetadataReader;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.plugin.MavenPluginManager;
import org.apache.maven.plugin.PluginIncompatibleException;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.version.DefaultPluginVersionRequest;
import org.apache.maven.plugin.version.PluginVersionRequest;
import org.apache.maven.plugin.version.PluginVersionResolver;
import org.apache.maven.plugin.version.PluginVersionResult;
import org.eclipse.aether.DefaultSessionData;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.SessionData;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.MetadataRequest;
import org.eclipse.aether.resolution.MetadataResult;
import org.eclipse.aether.util.version.GenericVersionScheme;
import org.eclipse.aether.version.InvalidVersionSpecificationException;
import org.eclipse.aether.version.VersionScheme;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatcher;
import org.mockito.InOrder;

import com.google.common.collect.Maps;
import com.google.common.util.concurrent.MoreExecutors;

import io.codiqo.maven.timemachine.repo.ReleaseDateClient;

class TimeMachinePluginVersionResolverTest {
    private static final String GROUP_ID = "org.apache.maven.plugins";
    private static final String ARTIFACT_ID = "maven-enforcer-plugin";
    private static final String OTHER_ARTIFACT_ID = "maven-compiler-plugin";
    /** the commit Spring AI's own build ran maven-enforcer-plugin 3.6.3 on */
    private static final String COMMIT_TIMESTAMP = "2026-09-11T08:24:10Z";
    private static final String PUBLISHED_3_6_3 = "2026-05-15T10:39:16Z";
    private static final String PUBLISHED_3_7_0 = "2026-10-26T22:26:45Z";
    private static final int MODULES = 4;
    private static final long TIMEOUT_SECONDS = 10;

    private final Map<RemoteRepository, Path> metadata = Maps.newConcurrentMap();
    private PluginVersionResolver delegate;
    private RepositorySystem repositorySystem;
    private MavenPluginManager pluginManager;
    private ReleaseDateClient releaseDates;
    private RepositorySystemSession session;
    private RemoteRepository central;
    private TimeMachinePluginVersionResolver resolver;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        delegate = mock(PluginVersionResolver.class);
        repositorySystem = mock(RepositorySystem.class);
        pluginManager = mock(MavenPluginManager.class);
        releaseDates = mock(ReleaseDateClient.class);
        session = session();
        central = repository("central");
        resolver = new TimeMachinePluginVersionResolver(delegate, repositorySystem, new DefaultMetadataReader(), pluginManager, releaseDates);

        metadata.put(central, copyFixture("/fixtures/maven-enforcer-plugin-metadata.xml"));
        stubMetadata();
        when(pluginManager.getPluginDescriptor(any(), any(), any())).thenReturn(new PluginDescriptor());
        stubPublished(central, "3.6.1", "2025-07-01T10:00:00Z");
        stubPublished(central, "3.6.2", "2025-09-28T21:23:00Z");
        stubPublished(central, "3.6.3", PUBLISHED_3_6_3);
        stubPublished(central, "3.7.0", PUBLISHED_3_7_0);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP);
        System.clearProperty(TimeMachineConfig.PROP_TARGET_OFFSET);
        System.clearProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS);
    }

    @Test
    void delegatesWhenNoTimestampConfigured() throws Exception {
        PluginVersionRequest request = request();
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        verify(repositorySystem, never()).resolveMetadata(any(), any());
    }

    @Test
    void delegatesWhenPomDeclaresTheVersion() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        Build build = new Build();
        build.addPlugin(plugin("3.0.0"));
        PluginVersionRequest request = request();
        request.setPom(pom(build));
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        verify(repositorySystem, never()).resolveMetadata(any(), any());
    }

    @Test
    void delegatesWhenPluginManagementDeclaresTheVersion() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        PluginManagement pluginManagement = new PluginManagement();
        pluginManagement.addPlugin(plugin("3.0.0"));
        Build build = new Build();
        build.setPluginManagement(pluginManagement);
        PluginVersionRequest request = request();
        request.setPom(pom(build));
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        verify(repositorySystem, never()).resolveMetadata(any(), any());
    }

    /** the build that falls back to the latest snapshots gives up only the snapshots: the plugin still predates the commit */
    @Test
    void picksBeforeTheCommitWhenSnapshotsResolveToTheirLatestDeploy() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        System.setProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS, "true");

        assertEquals("3.6.3", resolver.resolve(request()).getVersion());
        verify(delegate, never()).resolve(any());
    }

    @Test
    void picksNewestReleasePublishedAtOrBeforeTarget() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);

        PluginVersionResult result = resolver.resolve(request());

        assertEquals("3.6.3", result.getVersion());
        assertSame(central, result.getRepository());
        verify(delegate, never()).resolve(any());
        /** a release published after the target is passed over before its descriptor (and jar) is downloaded */
        verify(pluginManager, never()).getPluginDescriptor(argThat(plugin -> "3.7.0".equals(plugin.getVersion())), any(), any());
        verify(releaseDates, never()).publishedAt(any(), any(), argThat(pom -> pom.isSnapshot()));
    }

    @Test
    void offsetShiftsTheTarget() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "P180D");

        assertEquals("3.6.2", resolver.resolve(request()).getVersion());
    }

    @Test
    void passesOverReleaseTheRunningMavenCannotRun() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        PluginDescriptor needsMaven4 = new PluginDescriptor();
        when(pluginManager.getPluginDescriptor(argThat(plugin -> "3.6.3".equals(plugin.getVersion())), any(), any())).thenReturn(needsMaven4);
        stubIncompatible(needsMaven4);

        assertEquals("3.6.2", resolver.resolve(request()).getVersion());
    }

    @Test
    void asksTheNextRepositoryListingAReleaseForItsDate() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        RemoteRepository mirror = repository("mirror");
        metadata.put(mirror, writeMetadata("mirror", "3.6.2", "3.6.3", "3.7.0"));
        when(releaseDates.publishedAt(any(), eq(central), any())).thenReturn(Optional.empty());
        stubPublished(mirror, "3.6.3", PUBLISHED_3_6_3);
        stubPublished(mirror, "3.7.0", PUBLISHED_3_7_0);

        PluginVersionResult result = resolver.resolve(request(ARTIFACT_ID, session, central, mirror));

        assertEquals("3.6.3", result.getVersion());
        assertSame(mirror, result.getRepository());
        verify(delegate, never()).resolve(any());
        InOrder asked = inOrder(releaseDates);
        asked.verify(releaseDates).publishedAt(any(), eq(central), argThat(pom -> "3.6.3".equals(pom.getVersion())));
        asked.verify(releaseDates).publishedAt(any(), eq(mirror), argThat(pom -> "3.6.3".equals(pom.getVersion())));
    }

    @Test
    void resolvesAsMavenDoesWhenNoRepositoryKnowsAPublishDate() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        when(releaseDates.publishedAt(any(), any(), versionOf("3.7.0"))).thenReturn(Optional.empty());
        PluginVersionRequest request = request();
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        verify(releaseDates, never()).publishedAt(any(), any(), argThat(pom -> "3.6.3".equals(pom.getVersion())));
    }

    /**
     * GenericVersionScheme, which the resolver parses with, accepts any string, so the test's scheme rejects one that
     * sorts between the pick and the newest release: were it not skipped, its date would be asked for, and were its
     * rejection fatal, the plugin would resolve as Maven resolves it
     */
    @Test
    void skipsAVersionTheSchemeRejects() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        metadata.put(central, writeMetadata("central", "3.6.2", "3.6.3", "3.6.4", "3.7.0"));
        resolver = new TimeMachinePluginVersionResolver(delegate, repositorySystem, new DefaultMetadataReader(), pluginManager, releaseDates, rejecting("3.6.4"));

        assertEquals("3.6.3", resolver.resolve(request()).getVersion());
        verify(releaseDates, never()).publishedAt(any(), any(), argThat(pom -> "3.6.4".equals(pom.getVersion())));
        verify(delegate, never()).resolve(any());
    }

    @Test
    void resolvesAsMavenDoesWhenNothingWasPublishedBeforeTarget() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2020-01-01T00:00:00Z");
        PluginVersionRequest request = request();
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
    }

    @Test
    void resolvesAsMavenDoesWhenPickingFails() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        when(releaseDates.publishedAt(any(), any(), any())).thenThrow(new IllegalArgumentException("malformed redirect"));
        PluginVersionRequest request = request();
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        assertSame(expected, resolver.resolve(request));
        verify(repositorySystem, times(1)).resolveMetadata(any(), any());
    }

    @Test
    void decidesOncePerPluginAndTarget() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);

        assertEquals("3.6.3", resolver.resolve(request()).getVersion());
        assertEquals("3.6.3", resolver.resolve(request()).getVersion());
        verify(repositorySystem, times(1)).resolveMetadata(any(), any());
        verify(releaseDates, times(1)).publishedAt(any(), any(), argThat(pom -> "3.7.0".equals(pom.getVersion())));

        /** the host JVM resolves again under each back-off rung, whose target is earlier */
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "P180D");
        assertEquals("3.6.2", resolver.resolve(request()).getVersion());
    }

    @Test
    void anotherSessionDecidesAgain() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);

        assertEquals("3.6.3", resolver.resolve(request()).getVersion());
        assertEquals("3.6.3", resolver.resolve(request(ARTIFACT_ID, session(), central)).getVersion());
        verify(repositorySystem, times(2)).resolveMetadata(any(), any());
        verify(releaseDates, times(2)).publishedAt(any(), any(), argThat(pom -> "3.7.0".equals(pom.getVersion())));
    }

    /**
     * the one pick waits, inside the date lookup, until every module has entered resolve, so the others ask while it
     * runs; each must then be answered with that pick rather than make its own
     */
    @Test
    void picksOnceWhileModulesAskConcurrently() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        SessionData data = new DefaultSessionData();
        CountDownLatch asking = new CountDownLatch(MODULES);
        when(session.getData()).thenAnswer(invocation -> {
            asking.countDown();
            return data;
        });
        when(releaseDates.publishedAt(any(), eq(central), versionOf("3.7.0"))).thenAnswer(invocation -> {
            assertTrue(asking.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "every module asks while the pick runs");
            return Optional.of(Instant.parse(PUBLISHED_3_7_0));
        });

        Callable<PluginVersionResult> module = () -> resolver.resolve(request());
        ExecutorService executor = Executors.newFixedThreadPool(MODULES);
        try {
            List<Future<PluginVersionResult>> results = executor.invokeAll(Collections.nCopies(MODULES, module));
            for (Future<PluginVersionResult> result : results) {
                assertEquals("3.6.3", result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).getVersion());
            }
        } finally {
            MoreExecutors.shutdownAndAwaitTermination(executor, Duration.ofSeconds(TIMEOUT_SECONDS));
        }
        verify(repositorySystem, times(1)).resolveMetadata(any(), any());
        verify(releaseDates, times(1)).publishedAt(any(), any(), argThat(pom -> "3.7.0".equals(pom.getVersion())));
    }

    /** a pick still waiting on the network must not hold up a module asking for another plugin */
    @Test
    void anotherPluginIsNotHeldUpByAPickInProgress() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        CountDownLatch picking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ArgumentMatcher<Artifact> newestEnforcer = pom -> Objects.nonNull(pom) && BooleanUtils.and(new boolean[] {
                ARTIFACT_ID.equals(pom.getArtifactId()),
                "3.7.0".equals(pom.getVersion()) });
        when(releaseDates.publishedAt(any(), eq(central), argThat(newestEnforcer))).thenAnswer(invocation -> {
            picking.countDown();
            assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            return Optional.of(Instant.parse(PUBLISHED_3_7_0));
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<PluginVersionResult> enforcer = executor.submit(() -> resolver.resolve(request()));
            assertTrue(picking.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

            assertEquals("3.6.3", resolver.resolve(request(OTHER_ARTIFACT_ID, session, central)).getVersion());

            release.countDown();
            assertEquals("3.6.3", enforcer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).getVersion());
        } finally {
            release.countDown();
            MoreExecutors.shutdownAndAwaitTermination(executor, Duration.ofSeconds(TIMEOUT_SECONDS));
        }
    }

    private PluginVersionRequest request() {
        return request(ARTIFACT_ID, session, central);
    }

    private void stubPublished(RemoteRepository repo, String version, String instant) {
        when(releaseDates.publishedAt(any(), eq(repo), versionOf(version))).thenReturn(Optional.of(Instant.parse(instant)));
    }

    @SuppressWarnings("deprecation")
    private void stubIncompatible(PluginDescriptor descriptor) throws Exception {
        doThrow(new PluginIncompatibleException(new Plugin(), "Required Maven version 4.0.0 is not met")).when(pluginManager).checkRequiredMavenVersion(same(descriptor));
    }

    /** each repository's metadata request is answered with the file {@link #metadata} holds for it, or with none */
    @SuppressWarnings("deprecation")
    private void stubMetadata() {
        when(repositorySystem.resolveMetadata(any(), any())).thenAnswer(invocation -> {
            Collection<MetadataRequest> requests = invocation.getArgument(1);
            return requests.stream().map(request -> {
                MetadataResult result = new MetadataResult(request);
                Optional.ofNullable(metadata.get(request.getRepository()))
                        .ifPresent(file -> result.setMetadata(request.getMetadata().setFile(file.toFile())));
                return result;
            }).toList();
        });
    }

    private Path copyFixture(String resource) throws IOException {
        Path target = tempDir.resolve("maven-metadata.xml");
        try (InputStream is = Objects.requireNonNull(getClass().getResourceAsStream(resource), resource)) {
            Files.copy(is, target);
        }
        return target;
    }

    private Path writeMetadata(String repo, String... versions) throws IOException {
        return Files.writeString(tempDir.resolve(repo + "-maven-metadata.xml"), String.format(
                "<metadata><groupId>%s</groupId><artifactId>%s</artifactId><versioning><versions>%s</versions></versioning></metadata>",
                GROUP_ID,
                ARTIFACT_ID,
                Arrays.stream(versions).map(version -> String.format("<version>%s</version>", version)).collect(Collectors.joining())));
    }

    private static RepositorySystemSession session() {
        RepositorySystemSession toReturn = mock(RepositorySystemSession.class);
        when(toReturn.getData()).thenReturn(new DefaultSessionData());
        return toReturn;
    }

    private static RemoteRepository repository(String id) {
        return new RemoteRepository.Builder(id, "default", String.format("https://%s.example.com/maven2", id)).build();
    }

    private static PluginVersionRequest request(String artifactId, RepositorySystemSession session, RemoteRepository... repositories) {
        Plugin plugin = new Plugin();
        plugin.setGroupId(GROUP_ID);
        plugin.setArtifactId(artifactId);
        return new DefaultPluginVersionRequest(plugin, session, List.of(repositories));
    }

    /** null-safe, since stubbing calls the mock with the null of each matcher and runs the earlier matchers on it */
    private static Artifact versionOf(String version) {
        return argThat(pom -> Objects.nonNull(pom) && version.equals(pom.getVersion()));
    }

    private static VersionScheme rejecting(String rejected) throws InvalidVersionSpecificationException {
        VersionScheme generic = new GenericVersionScheme();
        VersionScheme toReturn = mock(VersionScheme.class);
        when(toReturn.parseVersion(anyString())).thenAnswer(invocation -> generic.parseVersion(invocation.getArgument(0)));
        when(toReturn.parseVersion(rejected)).thenThrow(new InvalidVersionSpecificationException(rejected, "not a version"));
        return toReturn;
    }

    private static Plugin plugin(String version) {
        Plugin toReturn = new Plugin();
        toReturn.setGroupId(GROUP_ID);
        toReturn.setArtifactId(ARTIFACT_ID);
        toReturn.setVersion(version);
        return toReturn;
    }

    private static Model pom(Build build) {
        Model toReturn = new Model();
        toReturn.setBuild(build);
        return toReturn;
    }
}
