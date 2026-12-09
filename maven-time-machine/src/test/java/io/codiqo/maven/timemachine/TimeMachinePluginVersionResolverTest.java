package io.codiqo.maven.timemachine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MavenPluginManager;
import org.apache.maven.plugin.PluginIncompatibleException;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.version.DefaultPluginVersionRequest;
import org.apache.maven.plugin.version.PluginVersionRequest;
import org.apache.maven.plugin.version.PluginVersionResolver;
import org.apache.maven.plugin.version.PluginVersionResult;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.impl.MetadataResolver;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.MetadataRequest;
import org.eclipse.aether.resolution.MetadataResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.maven.timemachine.repo.ReleaseDateClient;

class TimeMachinePluginVersionResolverTest {
    private static final String GROUP_ID = "org.apache.maven.plugins";
    private static final String ARTIFACT_ID = "maven-enforcer-plugin";
    /** the commit Spring AI's own build ran maven-enforcer-plugin 3.6.3 on */
    private static final String COMMIT_TIMESTAMP = "2026-09-11T08:24:10Z";

    private PluginVersionResolver delegate;
    private MetadataResolver metadataResolver;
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
        metadataResolver = mock(MetadataResolver.class);
        pluginManager = mock(MavenPluginManager.class);
        releaseDates = mock(ReleaseDateClient.class);
        session = mock(RepositorySystemSession.class);
        central = new RemoteRepository.Builder("central", "default", "https://repo.maven.apache.org/maven2").build();
        resolver = new TimeMachinePluginVersionResolver(delegate, metadataResolver, pluginManager, releaseDates);

        stubMetadata(copyFixture("/fixtures/maven-enforcer-plugin-metadata.xml"));
        when(pluginManager.getPluginDescriptor(any(), any(), any())).thenReturn(new PluginDescriptor());
        stubPublished("3.6.1", "2025-07-01T10:00:00Z");
        stubPublished("3.6.2", "2025-09-28T21:23:00Z");
        stubPublished("3.6.3", "2026-05-15T10:39:16Z");
        stubPublished("3.7.0", "2026-10-26T22:26:45Z");
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP);
        System.clearProperty(TimeMachineConfig.PROP_TARGET_OFFSET);
    }

    @Test
    void delegatesWhenNoTimestampConfigured() throws Exception {
        PluginVersionRequest request = request();
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        verify(metadataResolver, never()).resolveMetadata(any(), any());
    }

    @Test
    void delegatesWhenPomDeclaresTheVersion() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        PluginVersionRequest request = request();
        request.setPom(pomDeclaring("3.0.0"));
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        verify(metadataResolver, never()).resolveMetadata(any(), any());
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
    void resolvesAsMavenDoesWhenAPublishDateIsUnknown() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);
        when(releaseDates.publishedAt(any(), any(), argThat(pom -> "3.7.0".equals(pom.getVersion())))).thenReturn(Optional.empty());
        PluginVersionRequest request = request();
        PluginVersionResult expected = mock(PluginVersionResult.class);
        when(delegate.resolve(request)).thenReturn(expected);

        assertSame(expected, resolver.resolve(request));
        verify(releaseDates, never()).publishedAt(any(), any(), argThat(pom -> "3.6.3".equals(pom.getVersion())));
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
        verify(metadataResolver, times(1)).resolveMetadata(any(), any());
    }

    @Test
    void decidesOncePerPluginAndTarget() throws Exception {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, COMMIT_TIMESTAMP);

        assertEquals("3.6.3", resolver.resolve(request()).getVersion());
        assertEquals("3.6.3", resolver.resolve(request()).getVersion());
        verify(metadataResolver, times(1)).resolveMetadata(any(), any());
        verify(releaseDates, times(1)).publishedAt(any(), any(), argThat(pom -> "3.7.0".equals(pom.getVersion())));

        /** the host JVM resolves again under each back-off rung, whose target is earlier */
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "P180D");
        assertEquals("3.6.2", resolver.resolve(request()).getVersion());
    }

    private PluginVersionRequest request() {
        Plugin plugin = new Plugin();
        plugin.setGroupId(GROUP_ID);
        plugin.setArtifactId(ARTIFACT_ID);
        return new DefaultPluginVersionRequest(plugin, session, List.of(central));
    }

    private void stubPublished(String version, String instant) {
        when(releaseDates.publishedAt(eq(session), eq(central), argThat(pom -> Objects.nonNull(pom) && version.equals(pom.getVersion()))))
                .thenReturn(Optional.of(Instant.parse(instant)));
    }

    @SuppressWarnings("deprecation")
    private void stubIncompatible(PluginDescriptor descriptor) throws Exception {
        doThrow(new PluginIncompatibleException(new Plugin(), "Required Maven version 4.0.0 is not met")).when(pluginManager).checkRequiredMavenVersion(same(descriptor));
    }

    @SuppressWarnings("deprecation")
    private void stubMetadata(Path file) {
        when(metadataResolver.resolveMetadata(eq(session), any())).thenAnswer(invocation -> {
            List<MetadataRequest> requests = invocation.getArgument(1);
            return requests.stream().map(request -> {
                MetadataResult result = new MetadataResult(request);
                result.setMetadata(request.getMetadata().setFile(file.toFile()));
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

    private static Model pomDeclaring(String version) {
        Plugin plugin = new Plugin();
        plugin.setGroupId(GROUP_ID);
        plugin.setArtifactId(ARTIFACT_ID);
        plugin.setVersion(version);

        Build build = new Build();
        build.addPlugin(plugin);
        Model toReturn = new Model();
        toReturn.setBuild(build);
        return toReturn;
    }
}
