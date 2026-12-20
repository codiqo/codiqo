package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

import org.apache.commons.lang3.Strings;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.settings.Settings;
import org.apache.maven.shared.invoker.InvocationRequest;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;
import io.codiqo.maven.timemachine.TimeMachineConfig;

/**
 * The build that falls back to the latest snapshots gives up only the commit's snapshots: it loads the time machine with
 * the commit's timestamp, so a build plugin the POM names without a version still resolves to a release published by
 * the commit, and tells it to leave snapshots to Maven. A run with the time machine disabled pins nothing.
 */
class LatestSnapshotsFallbackTest {
    private static final Instant COMMITTED = Instant.parse("2026-10-16T15:23:43Z");
    private static final String EXTENSION_CLASS_PATH = "maven.ext.class.path";

    @TempDir
    Path tempDir;

    private Git git;

    @AfterEach
    void closeRepo() {
        git.close();
    }
    @Test
    void theFallbackPinsPluginsToTheCommitAndLeavesSnapshotsToMaven() throws Exception {
        File extension = tempDir.resolve("codiqo-maven-time-machine.jar").toFile();
        RunArgs args = args();

        InvocationRequest request = compiled(extension, args);
        Properties props = request.getProperties();

        assertEquals(DateTimeFormatter.ISO_INSTANT.format(COMMITTED), props.getProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP));
        assertEquals(Boolean.TRUE.toString(), props.getProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS));
        assertTrue(Strings.CS.contains(props.getProperty(EXTENSION_CLASS_PATH), extension.getAbsolutePath()), "the time machine is loaded for its plugin pins");
        assertNull(props.getProperty(TimeMachineConfig.PROP_META_DIR), "a build that pins no snapshot writes no snapshot metadata");
        assertEquals(sessionRepository().toFile(), request.getLocalRepositoryDirectory(null), "the fallback resolves from the session's own local repository");
        assertTrue(sessionRepository().toFile().isDirectory(), "maven-invoker refuses a local repository that is not a directory");
    }
    @Test
    void aRunWithTheTimeMachineDisabledPinsNothing() throws Exception {
        File extension = tempDir.resolve("codiqo-maven-time-machine.jar").toFile();
        RunArgs args = args();
        args.setTimeMachineEnabled(false);

        Properties props = Optional.ofNullable(compiled(extension, args).getProperties())
                .orElseGet(Properties::new);

        assertNull(props.getProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP));
        assertNull(props.getProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS));
        assertFalse(Strings.CS.contains(props.getProperty(EXTENSION_CLASS_PATH), extension.getAbsolutePath()));
    }
    private RunArgs args() throws Exception {
        Path repository = tempDir.resolve("repo");
        git = Git.init().setInitialBranch("main").setDirectory(repository.toFile()).call();
        Files.writeString(repository.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        git.add().addFilepattern("pom.xml").call();
        PersonIdent ident = new PersonIdent("Author", "author@example.com", COMMITTED, ZoneOffset.UTC);
        RevCommit commit = git.commit().setMessage("add pom").setAuthor(ident).setCommitter(ident).setSign(false).call();

        RunArgs toReturn = new RunArgs();
        toReturn.setGit(git.getRepository());
        toReturn.setCommitId(commit.getName());
        return toReturn;
    }
    /** the request the compile run gave the fork's Maven, which built the commit */
    private InvocationRequest compiled(File timeMachineExtension, RunArgs args) throws Exception {
        MavenSession session = mock(MavenSession.class, RETURNS_DEEP_STUBS);
        when(session.getSettings()).thenReturn(new Settings());
        when(session.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir()).thenReturn(sessionRepository().toFile());

        ScriptedMaven maven = new ScriptedMaven(request -> 0);
        try (MavenFork fork = new MavenFork(session, new MavenFork.Extensions(List.of(timeMachineExtension), null, null, null, null), null, maven.invoker, new SystemStreamLog())) {
            fork.compile(args, false, Duration.ZERO, args.getBuildTimeout());
        }
        return maven.requests.iterator().next();
    }
    private Path sessionRepository() {
        return tempDir.resolve("session-repository");
    }
}
