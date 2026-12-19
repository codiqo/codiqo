package io.codiqo.maven.timemachine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.mutable.MutableObject;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.impl.VersionResolver;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.resolution.VersionRequest;
import org.eclipse.aether.resolution.VersionResolutionException;
import org.eclipse.aether.resolution.VersionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import io.codiqo.maven.timemachine.repo.RepoClient;

class TimeMachineVersionResolverTest {
    private VersionResolver delegate;
    private RepoClient client;
    private RemoteRepository repo;
    private TimeMachineVersionResolver resolver;
    private RepositorySystemSession session;

    @TempDir
    Path metaDir;

    @BeforeEach
    void setUp() {
        delegate = mock(VersionResolver.class);
        client = mock(RepoClient.class);
        session = mock(RepositorySystemSession.class);
        repo = new RemoteRepository.Builder("test", "default", "http://example.com/repo").build();
        resolver = new TimeMachineVersionResolver(delegate, client);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP);
        System.clearProperty(TimeMachineConfig.PROP_META_DIR);
        System.clearProperty(TimeMachineConfig.PROP_TARGET_OFFSET);
        System.clearProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS);
        System.clearProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK);
    }

    @Test
    void delegatesWhenNoTimestampConfigured() throws VersionResolutionException {
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        VersionResult expected = new VersionResult(request);
        when(delegate.resolveVersion(session, request)).thenReturn(expected);

        VersionResult result = resolver.resolveVersion(session, request);

        assertSame(expected, result);
        verify(client, never()).closestSnapshotBefore(any(), any(), any(), any());
    }

    /** the latest-snapshots fallback keeps the commit's timestamp for the plugins, and leaves its snapshots to Maven */
    @Test
    void delegatesWhenSnapshotsResolveToTheirLatestDeploy() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS, "true");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        VersionResult expected = new VersionResult(request);
        when(delegate.resolveVersion(session, request)).thenReturn(expected);

        VersionResult result = resolver.resolveVersion(session, request);

        assertSame(expected, result);
        verify(client, never()).closestSnapshotBefore(any(), any(), any(), any());
        verify(client, never()).closestSnapshotAfter(any(), any(), any(), any());
    }

    @Test
    void delegatesForNonSnapshotArtifact() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        VersionRequest request = requestFor(new DefaultArtifact("com.example:dep:1.0"));
        VersionResult expected = new VersionResult(request);
        when(delegate.resolveVersion(session, request)).thenReturn(expected);

        VersionResult result = resolver.resolveVersion(session, request);

        assertSame(expected, result);
        verify(client, never()).closestSnapshotBefore(any(), any(), any(), any());
    }

    @Test
    void delegatesWhenWorkspaceHasArtifact() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        WorkspaceReader workspace = mock(WorkspaceReader.class);
        when(session.getWorkspaceReader()).thenReturn(workspace);
        when(workspace.findVersions(any())).thenReturn(Collections.singletonList("1.0-SNAPSHOT"));
        VersionResult expected = new VersionResult(request);
        when(delegate.resolveVersion(session, request)).thenReturn(expected);

        VersionResult result = resolver.resolveVersion(session, request);

        assertSame(expected, result);
        verify(client, never()).closestSnapshotBefore(any(), any(), any(), any());
    }

    @Test
    void interceptsAndReturnsTimestampedVersion() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        Instant deployedAt = Instant.parse("2024-01-05T14:30:00Z");
        when(client.closestSnapshotBefore(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240105.143000-6", deployedAt, repo)));

        VersionResult result = resolver.resolveVersion(session, request);

        assertEquals("1.0-20240105.143000-6", result.getVersion());
        assertSame(repo, result.getRepository());
        verify(delegate, never()).resolveVersion(any(), any());
    }

    @Test
    void fallsBackToDelegateWhenNoMatchBeforeOrAfter() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        when(client.closestSnapshotBefore(any(), any(), any(), any())).thenReturn(Optional.empty());
        when(client.closestSnapshotAfter(any(), any(), any(), any())).thenReturn(Optional.empty());
        VersionResult expected = new VersionResult(request);
        when(delegate.resolveVersion(session, request)).thenReturn(expected);

        VersionResult result = resolver.resolveVersion(session, request);

        assertSame(expected, result);
        verify(delegate, times(1)).resolveVersion(session, request);
    }

    @Test
    void usesForwardPickWhenNothingBeforeTarget() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        when(client.closestSnapshotBefore(any(), any(), any(), any())).thenReturn(Optional.empty());
        Instant deployedAt = Instant.parse("2024-01-10T06:00:00Z");
        when(client.closestSnapshotAfter(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240110.060000-1", deployedAt, repo)));

        VersionResult result = resolver.resolveVersion(session, request);

        assertEquals("1.0-20240110.060000-1", result.getVersion());
        assertSame(repo, result.getRepository());
        verify(delegate, never()).resolveVersion(any(), any());
    }

    @Test
    void failsWhenNearestSnapshotIsFarForwardBeyondWindow() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        when(client.closestSnapshotBefore(any(), any(), any(), any())).thenReturn(Optional.empty());
        // nearest snapshot is deployed ~8 days after the commit — far beyond the P1D forward window; must fail loudly
        Instant deployedAt = Instant.parse("2024-01-18T00:00:00Z");
        when(client.closestSnapshotAfter(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240118.000000-99", deployedAt, repo)));

        assertThrows(VersionResolutionException.class, () -> resolver.resolveVersion(session, request));
        verify(delegate, never()).resolveVersion(any(), any());
    }

    @Test
    void writesMetadataForForwardPick() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_META_DIR, metaDir.toString());
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        when(client.closestSnapshotBefore(any(), any(), any(), any())).thenReturn(Optional.empty());
        Instant deployedAt = Instant.parse("2024-01-10T06:00:00Z");
        when(client.closestSnapshotAfter(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240110.060000-1", deployedAt, repo)));

        VersionResult result = resolver.resolveVersion(session, request);

        assertEquals("1.0-20240110.060000-1", result.getVersion());
        assertEquals(1, metadataFileCount(metaDir));
    }

    @Test
    void skipsMetadataForReactorArtifactAtDifferentVersion() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_META_DIR, metaDir.toString());
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        WorkspaceReader workspace = mock(WorkspaceReader.class);
        when(session.getWorkspaceReader()).thenReturn(workspace);
        when(workspace.findVersions(any())).thenReturn(Collections.singletonList("2.0-SNAPSHOT"));
        Instant deployedAt = Instant.parse("2024-01-05T14:30:00Z");
        when(client.closestSnapshotBefore(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240105.143000-6", deployedAt, repo)));

        VersionResult result = resolver.resolveVersion(session, request);

        assertEquals("1.0-20240105.143000-6", result.getVersion());
        verify(delegate, never()).resolveVersion(any(), any());
        assertEquals(0, metadataFileCount(metaDir));
    }

    @Test
    void writesMetadataForExternalArtifact() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_META_DIR, metaDir.toString());
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        Instant deployedAt = Instant.parse("2024-01-05T14:30:00Z");
        when(client.closestSnapshotBefore(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240105.143000-6", deployedAt, repo)));

        VersionResult result = resolver.resolveVersion(session, request);

        assertEquals("1.0-20240105.143000-6", result.getVersion());
        assertEquals(1, metadataFileCount(metaDir));
        assertEquals(0L, SnapshotMetadataStore.read(metaDir.toFile(), "com.example", "dep", "1.0-SNAPSHOT").orElseThrow().getTargetOffsetSeconds());
    }

    @Test
    void offsetShiftsSelectionTarget() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "PT1H");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        Instant deployedAt = Instant.parse("2024-01-05T14:30:00Z");
        when(client.closestSnapshotBefore(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240105.143000-6", deployedAt, repo)));

        resolver.resolveVersion(session, request);

        ArgumentCaptor<Instant> target = ArgumentCaptor.forClass(Instant.class);
        verify(client).closestSnapshotBefore(any(), any(), any(), target.capture());
        assertEquals(Instant.parse("2024-01-09T23:00:00Z"), target.getValue());
    }

    @Test
    void metadataKeepsCommitTimestampUnderOffset() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "PT1H");
        System.setProperty(TimeMachineConfig.PROP_META_DIR, metaDir.toString());
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        Instant deployedAt = Instant.parse("2024-01-05T14:30:00Z");
        when(client.closestSnapshotBefore(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240105.143000-6", deployedAt, repo)));

        resolver.resolveVersion(session, request);

        SnapshotMetadataStore.SnapshotResolution resolution =
                SnapshotMetadataStore.read(metaDir.toFile(), "com.example", "dep", "1.0-SNAPSHOT").orElseThrow();
        assertEquals(Instant.parse("2024-01-10T00:00:00Z"), resolution.getTargetTimestamp());
        assertEquals(379800L, resolution.getStaleSeconds());
        assertEquals(3600L, resolution.getTargetOffsetSeconds());
    }

    @Test
    void repinsWhenTargetOffsetChanges() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        when(client.closestSnapshotBefore(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240109.235000-7", Instant.parse("2024-01-09T23:50:00Z"), repo)))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240105.143000-6", Instant.parse("2024-01-05T14:30:00Z"), repo)));

        assertEquals("1.0-20240109.235000-7", resolver.resolveVersion(session, snapshotRequest("1.0-SNAPSHOT")).getVersion());

        // same resolver instance, shifted target — the host JVM pins per commit/rung, so the cache must not reuse the offset-0 pick
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "PT4H");
        assertEquals("1.0-20240105.143000-6", resolver.resolveVersion(session, snapshotRequest("1.0-SNAPSHOT")).getVersion());
        verify(client, times(2)).closestSnapshotBefore(any(), any(), any(), any());
    }

    @Test
    void forwardWindowMeasuredFromShiftedTargetRejectsFarForward() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "PT4H");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        when(client.closestSnapshotBefore(any(), any(), any(), any())).thenReturn(Optional.empty());
        // deployed 28h after the shifted target (2024-01-09T20:00) — beyond the P1D forward window
        Instant deployedAt = Instant.parse("2024-01-11T00:00:00Z");
        when(client.closestSnapshotAfter(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240111.000000-9", deployedAt, repo)));

        assertThrows(VersionResolutionException.class, () -> resolver.resolveVersion(session, request));
        verify(delegate, never()).resolveVersion(any(), any());
    }

    @Test
    void forwardWindowMeasuredFromShiftedTargetAcceptsNearPick() throws VersionResolutionException {
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, "PT4H");
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        when(client.closestSnapshotBefore(any(), any(), any(), any())).thenReturn(Optional.empty());
        // deployed 18h after the shifted target (2024-01-09T20:00) — within the P1D forward window
        Instant deployedAt = Instant.parse("2024-01-10T14:00:00Z");
        when(client.closestSnapshotAfter(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240110.140000-2", deployedAt, repo)));

        VersionResult result = resolver.resolveVersion(session, request);

        assertEquals("1.0-20240110.140000-2", result.getVersion());
        verify(delegate, never()).resolveVersion(any(), any());
    }

    /** a later call of the job resolves each snapshot the lock lists to its first line's version, without asking a repository */
    @Test
    void resolvesALockedSnapshotToTheJobsVersion() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        Files.writeString(lock.toPath(), "io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6\nio.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.150000-7\n");
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());

        VersionResult result = resolver.resolveVersion(session, codiqoRequest("dep:1.0-SNAPSHOT"));

        assertEquals("1.0-20240105.143000-6", result.getVersion());
        verify(delegate, never()).resolveVersion(any(), any());
    }

    /**
     * The first resolution of each floating snapshot in the job keeps its deploy for the rest of it: later in the same
     * call, and in a later call that reads the file, after the repositories moved on. A snapshot the local repository
     * built names no deploy and is not kept.
     */
    @Test
    void keepsTheDeployTheFirstResolutionOfASnapshotTook() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());
        VersionRequest dep = codiqoRequest("dep:1.0-SNAPSHOT");
        VersionRequest other = codiqoRequest("other:2.0-SNAPSHOT");
        VersionRequest local = codiqoRequest("local:1.0-SNAPSHOT");
        when(delegate.resolveVersion(session, dep)).thenReturn(resolved(dep, "1.0-20240105.143000-6"), resolved(dep, "1.0-20240106.000000-7"));
        when(delegate.resolveVersion(session, other)).thenReturn(resolved(other, "2.0-20240105.150000-1"), resolved(other, "2.0-20240106.000000-2"));
        when(delegate.resolveVersion(session, local)).thenReturn(resolved(local, "1.0-SNAPSHOT"));

        assertEquals("1.0-20240105.143000-6", resolver.resolveVersion(session, dep).getVersion());
        assertEquals("1.0-20240105.143000-6", resolver.resolveVersion(session, dep).getVersion());
        assertEquals("2.0-20240105.150000-1", resolver.resolveVersion(session, other).getVersion());
        assertEquals("1.0-SNAPSHOT", resolver.resolveVersion(session, local).getVersion());

        assertEquals(List.of("io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6", "io.codiqo:other:2.0-SNAPSHOT=2.0-20240105.150000-1"), Files.readAllLines(lock.toPath()));
        TimeMachineVersionResolver later = new TimeMachineVersionResolver(delegate, client);
        assertEquals("1.0-20240105.143000-6", later.resolveVersion(session, dep).getVersion());
        assertEquals("2.0-20240105.150000-1", later.resolveVersion(session, other).getVersion());
        verify(delegate, times(1)).resolveVersion(session, dep);
        verify(delegate, times(1)).resolveVersion(session, other);
    }

    @Test
    void leavesARequestForADeployOrAReleaseToMaven() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        Files.writeString(lock.toPath(), "io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6\n");
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());

        for (VersionRequest request : List.of(codiqoRequest("dep:1.0-20240101.000000-1"), codiqoRequest("dep:1.0"))) {
            VersionResult expected = resolved(request, request.getArtifact().getVersion());
            when(delegate.resolveVersion(session, request)).thenReturn(expected);

            assertSame(expected, resolver.resolveVersion(session, request));
        }
        assertEquals(List.of("io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6"), Files.readAllLines(lock.toPath()));
    }

    /**
     * A resolution that missed the lock and resolved a snapshot across a deploy while another resolution kept one is
     * handed the kept deploy: the other resolution runs inside the first one's delegate call, the order two threads of
     * one call can take.
     */
    @Test
    void handsARacingResolutionTheDeployTheLockKept() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());
        VersionRequest request = codiqoRequest("dep:1.0-SNAPSHOT");
        MutableObject<VersionResult> first = new MutableObject<>();
        when(delegate.resolveVersion(session, request)).thenAnswer(call -> {
            first.setValue(resolver.resolveVersion(session, request));
            return resolved(request, "1.0-20240106.000000-7");
        }).thenReturn(resolved(request, "1.0-20240105.143000-6"));

        assertEquals("1.0-20240105.143000-6", resolver.resolveVersion(session, request).getVersion());
        assertEquals("1.0-20240105.143000-6", first.getValue().getVersion());
        assertEquals(List.of("io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6"), Files.readAllLines(lock.toPath()));
    }

    /** a project that depends on a codiqo artifact itself resolves it as Maven does, from the lock neither way */
    @Test
    void leavesTheProjectsOwnDependencyOnACodiqoArtifactToMaven() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        Files.writeString(lock.toPath(), "io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6\n");
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());
        VersionRequest project = codiqoRequest("dep:1.0-SNAPSHOT");
        project.setRequestContext("project");
        VersionRequest other = codiqoRequest("other:1.0-SNAPSHOT");
        other.setRequestContext("project/compile");
        VersionResult expected = resolved(project, "1.0-20240106.000000-7");
        when(delegate.resolveVersion(session, project)).thenReturn(expected);
        when(delegate.resolveVersion(session, other)).thenReturn(resolved(other, "1.0-20240106.000000-3"));

        assertSame(expected, resolver.resolveVersion(session, project));
        resolver.resolveVersion(session, other);
        assertEquals(List.of("io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6"), Files.readAllLines(lock.toPath()));
    }

    /** the lock keeps codiqo's own snapshots: the analysed project's are left to the call and the time machine */
    @Test
    void leavesTheProjectsOwnSnapshotsToMaven() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        Files.writeString(lock.toPath(), "com.example:dep:1.0-SNAPSHOT=1.0-20240105.143000-6\n");
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());
        VersionRequest request = snapshotRequest("1.0-SNAPSHOT");
        VersionResult expected = resolved(request, "1.0-20240106.000000-7");
        when(delegate.resolveVersion(session, request)).thenReturn(expected);

        assertSame(expected, resolver.resolveVersion(session, request));
        assertEquals(List.of("com.example:dep:1.0-SNAPSHOT=1.0-20240105.143000-6"), Files.readAllLines(lock.toPath()));
    }

    /** the commit's time decides while the time machine pins, and the build's own module wins over the lock */
    @Test
    void neitherAPinnedCommitNorTheReactorUsesTheLock() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        Files.writeString(lock.toPath(), "io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6\n");
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());
        VersionRequest request = codiqoRequest("dep:1.0-SNAPSHOT");
        VersionRequest other = codiqoRequest("other:1.0-SNAPSHOT");
        VersionResult expected = resolved(request, "1.0-SNAPSHOT");
        when(delegate.resolveVersion(session, request)).thenReturn(expected);

        WorkspaceReader workspace = mock(WorkspaceReader.class);
        when(session.getWorkspaceReader()).thenReturn(workspace);
        when(workspace.findVersions(any())).thenReturn(Collections.singletonList("1.0-SNAPSHOT"));
        assertSame(expected, resolver.resolveVersion(session, request));

        when(session.getWorkspaceReader()).thenReturn(null);
        System.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, "2024-01-10T00:00:00Z");
        System.setProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS, "true");
        assertSame(expected, resolver.resolveVersion(session, request));

        System.clearProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS);
        when(client.closestSnapshotBefore(any(), any(), any(), any()))
                .thenReturn(Optional.of(new SnapshotWithMetadata("1.0-20240101.000000-2", Instant.parse("2024-01-01T00:00:00Z"), repo)));
        assertEquals("1.0-20240101.000000-2", resolver.resolveVersion(session, other).getVersion());
        assertEquals(List.of("io.codiqo:dep:1.0-SNAPSHOT=1.0-20240105.143000-6"), Files.readAllLines(lock.toPath()), "a pinned commit's deploy is never kept");
    }

    @Test
    void refusesALockLineItCannotRead() throws Exception {
        File lock = metaDir.resolve("lock").toFile();
        Files.writeString(lock.toPath(), "io.codiqo:dep=1.0-20240105.143000-6\n");
        System.setProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK, lock.getPath());

        assertThrows(IllegalArgumentException.class, () -> resolver.resolveVersion(session, codiqoRequest("dep:1.0-SNAPSHOT")));
    }

    private static VersionResult resolved(VersionRequest request, String version) {
        VersionResult toReturn = new VersionResult(request);
        toReturn.setVersion(version);
        return toReturn;
    }

    private VersionRequest codiqoRequest(String artifactAndVersion) {
        return requestFor(new DefaultArtifact("io.codiqo:" + artifactAndVersion));
    }

    private VersionRequest snapshotRequest(String version) {
        return requestFor(new DefaultArtifact("com.example:dep:" + version));
    }

    private VersionRequest requestFor(Artifact artifact) {
        VersionRequest request = new VersionRequest();
        request.setArtifact(artifact);
        request.setRepositories(List.of(repo));
        return request;
    }

    private static int metadataFileCount(Path metaDir) {
        File[] files = metaDir.toFile().listFiles((dir, name) -> name.endsWith(".properties"));
        return Objects.isNull(files) ? 0 : files.length;
    }
}
