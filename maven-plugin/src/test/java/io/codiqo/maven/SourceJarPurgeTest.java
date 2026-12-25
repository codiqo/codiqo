package io.codiqo.maven;

import static io.codiqo.maven.ScriptedMaven.out;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.apache.commons.io.FileUtils;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.io.xpp3.SettingsXpp3Reader;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;
import io.codiqo.submit.outcome.BuildVerdict;

/**
 * the source jars the language server hangs on are purged from the repository it reads: on a commit the time machine
 * pinned, the fork's private repository, which the session does not resolve from
 */
class SourceJarPurgeTest {
    private static final String SOURCES_JAR = "org/scala-lang/scala-library/2.13.16/scala-library-2.13.16-sources.jar";
    /** the position of the reactor projects among MavenReactorWalk.buildAndCollectModules's arguments */
    private static final int REACTORS_ARGUMENT = 6;

    @TempDir
    Path tempDir;

    private Git git;

    @AfterEach
    void close() {
        Optional.ofNullable(git).ifPresent(Git::close);
    }

    @Test
    void theSourceJarIsPurgedFromTheRepositoryTheLanguageServerReads() throws Exception {
        Path sessionRepository = tempDir.resolve("session");
        Path privateRepository = tempDir.resolve("private");
        Path inSession = sourceJar(sessionRepository);
        Path inPrivate = sourceJar(privateRepository);

        MavenSession session = mock(MavenSession.class, RETURNS_DEEP_STUBS);
        when(session.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir()).thenReturn(sessionRepository.toFile());
        when(session.getRepositorySession().getLocalRepositoryManager().getPathForLocalArtifact(any())).thenReturn(SOURCES_JAR);

        MavenProject project = new MavenProject();
        project.setArtifacts(Set.of(new DefaultArtifact("org.scala-lang", "scala-library", "2.13.16", Artifact.SCOPE_COMPILE, "jar", null, new DefaultArtifactHandler("jar"))));

        assertTrue(MavenProjects.purgeNonJavaSourceJars(new SystemStreamLog(), session, privateRepository.toFile(), "org.scala-lang", List.of(project)));

        assertFalse(Files.exists(inPrivate), "the source jar the language server would read is gone");
        assertTrue(Files.exists(inSession), "the session's repository, which the language server does not read, is left alone");
    }
    /**
     * A commit the time machine pinned nothing for builds into the session's repository, which the language server's
     * settings then name and the source jar is purged from. Before, the server was left on the user's own settings, so
     * it read ~/.m2's repository while the purge cleaned the session's, and a session started with -Dmaven.repo.local
     * or a settings file of its own purged a copy the server never read.
     */
    @Test
    void aCommitBuiltWithoutTheTimeMachinePurgesTheRepositoryTheLanguageServerReads() throws Exception {
        RunArgs args = args(false);

        assertPurgedFromTheLanguageServersRepository(args, new ScriptedMaven(request -> 0));
    }
    /** the latest-snapshots fallback builds into the session's repository too, after the pinned rung that failed */
    @Test
    void theLatestSnapshotsFallbackPurgesTheRepositoryTheLanguageServerReads() throws Exception {
        RunArgs args = args(true);
        ScriptedMaven maven = new ScriptedMaven(request -> {
            out(request,
                    "[ERROR] Failed to execute goal on project app: Could not resolve dependencies for project demo:app:jar:1",
                    "[ERROR] [Help 1] http://cwiki.apache.org/confluence/display/MAVEN/DependencyResolutionException");
            return 1;
        }, request -> 0);

        try {
            assertPurgedFromTheLanguageServersRepository(args, maven);
            assertEquals(2, maven.requests.size(), "the pinned rung failed and the fallback built");
        } finally {
            /** the pinned rung made the project's private local repository, which outlives a real run */
            maven.requests.stream().findFirst().map(request -> request.getLocalRepositoryDirectory(null)).ifPresent(FileUtils::deleteQuietly);
        }
    }
    /**
     * The analysis readies the work tree a second time while the server runs and the review asks it, and a source jar can
     * have been downloaded since the first. The shared index is what the running server finds library classes in.
     */
    @Test
    void aSourceJarThatArrivesAfterTheImportLeavesTheRunningServersIndex() throws Exception {
        RunArgs args = args(false);
        Path sharedIndex = args.sharedIndexDir();

        try {
            Path downloadedAgain = readiedTwice(args);
            assertFalse(Files.exists(downloadedAgain), "a source jar the test run downloaded is gone before the server loads again");
            assertTrue(Files.exists(sharedIndex), "the index the running server searches is still there");
        } finally {
            FileUtils.deleteQuietly(sharedIndex.toFile());
        }
    }
    private Path readiedTwice(RunArgs args) throws Exception {
        Path sessionRepository = tempDir.resolve("session");
        MavenSession session = session(sessionRepository);
        try (MavenFork fork = fork(session, new ScriptedMaven(request -> 0))) {
            MavenCommitBuild build = build(args, fork, session);
            assertTrue(build.compile() instanceof BuildVerdict.Passed);
            assertTrue(build.modules() instanceof BuildVerdict.Passed);

            build.importable().close();
            Path toReturn = sourceJar(sessionRepository);
            build.importable().close();
            return toReturn;
        }
    }
    /** compiles the commit, walks its modules and readies the import, as a commit's run does */
    private void assertPurgedFromTheLanguageServersRepository(RunArgs args, ScriptedMaven maven) throws Exception {
        Path sessionRepository = tempDir.resolve("session");
        Path inSession = sourceJar(sessionRepository);

        MavenSession session = session(sessionRepository);
        try (MavenFork fork = fork(session, maven)) {
            MavenCommitBuild build = build(args, fork, session);

            assertTrue(build.compile() instanceof BuildVerdict.Passed);
            assertTrue(build.modules() instanceof BuildVerdict.Passed);
            try (AutoCloseable readied = build.importable()) {
                Settings languageServerSettings;
                try (Reader reader = Files.newBufferedReader(args.getMavenUserSettings().toPath(), StandardCharsets.UTF_8)) {
                    languageServerSettings = new SettingsXpp3Reader().read(reader);
                }
                assertEquals(sessionRepository.toString(), languageServerSettings.getLocalRepository(), "the language server reads the session's repository");
                assertFalse(Files.exists(inSession), "the source jar the language server would read is gone");
            }
        }
    }
    private MavenFork fork(MavenSession session, ScriptedMaven maven) {
        MavenFork.Extensions extensions = new MavenFork.Extensions(List.of(tempDir.resolve("time-machine.jar").toFile()), null, null, null, null);
        return new MavenFork(session, extensions, null, maven.invoker, new SystemStreamLog());
    }
    private static MavenCommitBuild build(RunArgs args, MavenFork fork, MavenSession session) throws Exception {
        MavenProject project = scalaProject();
        MavenReactorWalk walk = mock(MavenReactorWalk.class);
        when(walk.buildAndCollectModules(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            call.<Collection<MavenProject>>getArgument(REACTORS_ARGUMENT).add(project);
            return Optional.empty();
        });

        return MavenCommitBuild.builder()
                .args(args)
                .fork(fork)
                .walk(walk)
                .mavenSession(session)
                .jdtSourceExclusions("org.scala-lang")
                .log(new SystemStreamLog())
                .build();
    }
    private RunArgs args(boolean timeMachine) throws Exception {
        Path workTree = tempDir.resolve("work");
        Files.createDirectories(workTree);
        Files.writeString(workTree.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        git = Git.init().setInitialBranch("main").setDirectory(workTree.toFile()).call();
        git.add().addFilepattern(".").call();
        RevCommit commit = git.commit().setMessage("add pom").setAuthor("Author", "author@example.com").setSign(false).call();

        /** a purge drops the JDT shared index of the version it names: a version of its own keeps this machine's index */
        RunArgs toReturn = spy(new RunArgs());
        doReturn("source-jar-purge-test-" + UUID.randomUUID()).when(toReturn).effectiveJdtlsVersion();
        toReturn.setGit(git.getRepository());
        toReturn.setCommitId(commit.getName());
        toReturn.setTimeMachineEnabled(timeMachine);
        toReturn.setFailOnUninstrumentedModule(false);
        return toReturn;
    }
    /** the session a commit's run reads: the project its private repository is named after, its settings and repository */
    @SuppressWarnings("deprecation")
    private MavenSession session(Path repository) {
        MavenProject top = new MavenProject();
        top.setFile(tempDir.resolve("work").resolve("pom.xml").toFile());

        MavenSession toReturn = mock(MavenSession.class, RETURNS_DEEP_STUBS);
        when(toReturn.getTopLevelProject()).thenReturn(top);
        when(toReturn.getSettings()).thenReturn(new Settings());
        when(toReturn.getProjectBuildingRequest()).thenReturn(new DefaultProjectBuildingRequest().setRepositorySession(new DefaultRepositorySystemSession()));
        when(toReturn.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir()).thenReturn(repository.toFile());
        when(toReturn.getRepositorySession().getLocalRepositoryManager().getPathForLocalArtifact(any())).thenReturn(SOURCES_JAR);
        return toReturn;
    }
    private static MavenProject scalaProject() {
        MavenProject toReturn = new MavenProject();
        toReturn.setArtifacts(Set.of(new DefaultArtifact("org.scala-lang", "scala-library", "2.13.16", Artifact.SCOPE_COMPILE, "jar", null, new DefaultArtifactHandler("jar"))));
        return toReturn;
    }
    private static Path sourceJar(Path repository) throws Exception {
        Path toReturn = repository.resolve(SOURCES_JAR);
        Files.createDirectories(toReturn.getParent());
        Files.writeString(toReturn, "sources");
        return toReturn;
    }
}
