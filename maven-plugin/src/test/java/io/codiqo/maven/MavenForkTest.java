package io.codiqo.maven;

import static io.codiqo.maven.ScriptedMaven.err;
import static io.codiqo.maven.ScriptedMaven.out;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.apache.maven.settings.Settings;
import org.apache.maven.shared.invoker.InvocationRequest;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.testing.TestRun;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.maven.coverage.CoverageInjectorConfig;
import io.codiqo.maven.eventspy.CompileReport;
import io.codiqo.maven.timemachine.TimeMachineConfig;
import io.codiqo.submit.outcome.BuildVerdict;

/**
 * How the fork reads a Maven run that ended, with Maven Invoker answered by scripted runs: a failure on codiqo's side
 * throws, which halts the project; one the environment caused is no build its author broke; and a test run the
 * deadline cut short is scored from what its tests wrote.
 */
class MavenForkTest {
    private static final String SOURCE = "src/main/java/demo/A.java";
    private static final Duration TIMEOUT = Duration.ofMinutes(5);
    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(100);
    private static final long PAST_THE_TIMEOUT_MILLIS = 1000L;

    @TempDir
    Path workTree;

    @TempDir
    Path reports;

    @TempDir
    Path jars;

    @TempDir
    Path hostRepository;

    private Git git;
    private RunArgs args;

    @BeforeEach
    void init() throws Exception {
        Files.writeString(workTree.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.createDirectories(workTree.resolve(SOURCE).getParent());
        Files.writeString(workTree.resolve(SOURCE), "class A {}", StandardCharsets.UTF_8);
        git = Git.init().setInitialBranch("main").setDirectory(workTree.toFile()).call();
        git.add().addFilepattern(".").call();
        RevCommit commit = git.commit().setMessage("add A").setAuthor("Author", "author@example.com").setSign(false).call();

        args = new RunArgs();
        args.setGit(git.getRepository());
        args.setCommitId(commit.getName());
        args.setTimeMachineEnabled(false);
    }
    @AfterEach
    void close() {
        git.close();
    }
    /** a job that keeps codiqo's deploys resolves every injected jar with the plugin, and one that fails stops none */
    @Test
    void resolvesEveryInjectedJarForTheJob() {
        List<String> asked = Lists.newArrayList();
        MavenFork.Extensions.resolveForTheJob(artifact -> {
            asked.add(artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + artifact.getVersion());
            if (asked.size() == 1) {
                throw new IllegalStateException("could not transfer");
            }
            return List.of();
        }, "9.9-SNAPSHOT", new SystemStreamLog());

        assertEquals(List.of("io.codiqo:codiqo-maven-time-machine:9.9-SNAPSHOT", "io.codiqo:codiqo-maven-build-eventspy:9.9-SNAPSHOT",
                "io.codiqo:codiqo-maven-coverage-injector:9.9-SNAPSHOT", "io.codiqo:codiqo-maven-surefire-injector:9.9-SNAPSHOT"), asked);
    }
    @Test
    void aModuleWhoseTestsRanWithoutTheAgentHaltsTheRun() throws Exception {
        MavenFork fork = fork(withCoverage(), null, new ScriptedMaven(request -> {
            Files.writeString(Path.of(request.getProperties().getProperty(CoverageInjectorConfig.PROP_UNINSTRUMENTED_REPORT)),
                    "demo:app:1 ran its tests without the JaCoCo agent", StandardCharsets.UTF_8);
            out(request, "[ERROR] Failed to execute goal on project app");
            return 1;
        }));

        MojoExecutionException err = assertThrows(MojoExecutionException.class, () -> fork.test(args, false, Duration.ZERO, TIMEOUT, List.of()));
        assertTrue(Strings.CS.contains(err.getMessage(), "demo:app:1 ran its tests without the JaCoCo agent"), err.getMessage());
    }
    /** the fork's JDK, the one running this test, refuses the option on its own, so the commit cannot be blamed */
    @Test
    void aJvmThatRefusesTheForkOptionsHaltsTheRun() throws Exception {
        MavenFork fork = fork(withoutCoverage(), "-XX:+CodiqoNoSuchOption", new ScriptedMaven(request -> {
            err(request, "Unrecognized VM option 'CodiqoNoSuchOption'", "Error: Could not create the Java Virtual Machine.");
            return 1;
        }));

        MojoExecutionException err = assertThrows(MojoExecutionException.class, () -> fork.compile(args, false, Duration.ZERO, TIMEOUT));
        assertTrue(Strings.CS.contains(err.getMessage(), "could not start"), err.getMessage());
    }
    /** a JVM that starts on codiqo's options alone failed on the commit's own .mvn/jvm.config: its author's build */
    @Test
    void aJvmThatStartsOnTheForkOptionsFailedOnTheCommitsOwn() throws Exception {
        MavenFork fork = fork(withoutCoverage(), "-Xmx64m", new ScriptedMaven(request -> {
            err(request, "Unrecognized VM option 'CommitsOwnOption'", "Error: Could not create the Java Virtual Machine.");
            return 1;
        }));

        BuildVerdict.Failed failed = (BuildVerdict.Failed) fork.compile(args, false, Duration.ZERO, TIMEOUT);
        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failed.getCategory());
        assertTrue(failed.isAuthors());
    }
    @Test
    void aCompilerCrashHaltsTheRun() throws Exception {
        MavenFork fork = fork(withoutCoverage(), null, new ScriptedMaven(request -> {
            out(request, "[ERROR] An exception has occurred in the compiler (25.0.1). Please file a bug against the Java compiler");
            return 1;
        }));

        MojoExecutionException err = assertThrows(MojoExecutionException.class, () -> fork.compile(args, false, Duration.ZERO, TIMEOUT));
        assertTrue(Strings.CS.contains(err.getMessage(), "the compiler crashed"), err.getMessage());
    }
    @Test
    void aBuildThatRanOutOfTimeIsTheEnvironmentsFailure() throws Exception {
        MavenFork fork = fork(withoutCoverage(), null, new ScriptedMaven(request -> {
            out(request, "[INFO] Building app 1");
            Thread.sleep(PAST_THE_TIMEOUT_MILLIS);
            return 0;
        }));

        BuildVerdict.Failed failed = (BuildVerdict.Failed) fork.compile(args, false, Duration.ZERO, SHORT_TIMEOUT);
        assertTrue(failed.isTimedOut());
        assertFalse(failed.isAuthors(), "a build that ran out of time is the environment's");
    }
    /** the compile report the build's event spy writes places each javac error in the work tree */
    @Test
    void theAuthorsCompileErrorsAreTheFailedBuildsOwn() throws Exception {
        Path source = workTree.toRealPath().resolve(SOURCE);
        String messages = source + ":[1,10] cannot find symbol" + StringUtils.LF;
        MavenFork fork = fork(withEventSpy(), null, new ScriptedMaven(request -> {
            CompileReport.write(List.of(new CompileReport.ModuleBuild("demo:app:1", workTree.toRealPath().toString(), workTree.toRealPath().resolve("pom.xml").toString(), "jar",
                    List.of(workTree.toRealPath().resolve("src/main/java").toString()), List.of(), CompileReport.Result.FAILED, messages)),
                    Path.of(request.getProperties().getProperty(CompileReport.PROP_REPORT_FILE)));
            out(request, "[ERROR] COMPILATION ERROR : ", "[ERROR] " + source + ":[1,10] cannot find symbol");
            return 1;
        }));

        BuildVerdict.Failed failed = (BuildVerdict.Failed) fork.compile(args, false, Duration.ZERO, TIMEOUT);
        assertTrue(failed.isAuthors());
        assertEquals(List.of(new CompileErrorModel().path(SOURCE).line(1).column(10).message("cannot find symbol")), failed.getCompileFailure().getErrors());
    }
    /**
     * A failed compile run's report lists every module of the reactor, so the failed build still knows which modules a
     * run excludes, and a later time-machine rung that wrote no report keeps that list; a fork that has not run has none.
     */
    @Test
    void aFailedCompileRunReportsEveryModuleOfTheReactor() throws Exception {
        Path app = Files.createDirectories(workTree.toRealPath().resolve("app"));
        MavenFork fork = fork(withEventSpy(), null, new ScriptedMaven(request -> {
            CompileReport.write(List.of(
                    new CompileReport.ModuleBuild("demo:parent:1", workTree.toRealPath().toString(), workTree.toRealPath().resolve("pom.xml").toString(), "pom", List.of(), List.of(), CompileReport.Result.SUCCEEDED, StringUtils.EMPTY),
                    new CompileReport.ModuleBuild("demo:app:1", app.toString(), app.resolve("pom.xml").toString(), "jar", List.of(), List.of(), CompileReport.Result.FAILED, StringUtils.EMPTY)),
                    Path.of(request.getProperties().getProperty(CompileReport.PROP_REPORT_FILE)));
            out(request, "[ERROR] COMPILATION ERROR : ");
            return 1;
        }, request -> {
            out(request, "[ERROR] Failed to execute goal on project app: Could not build the project's model");
            return 1;
        }));
        assertEquals(List.of(), fork.reactorModules());

        fork.compile(args, false, Duration.ZERO, TIMEOUT);
        fork.compile(args, false, Duration.ZERO, TIMEOUT);

        assertEquals(List.of("demo:parent:1", "demo:app:1"), fork.reactorModules().stream().map(ReactorBuild.Module::getId).toList());
    }
    /**
     * A commit whose compile passed and whose test run failed is degraded too, so the passed compile run's report is
     * kept, and the test run, which writes none, does not erase it.
     */
    @Test
    void aTestRunThatFailsKeepsTheModulesItsCompileRunReported() throws Exception {
        MavenFork fork = fork(withEventSpy(), null, new ScriptedMaven(request -> {
            CompileReport.write(List.of(new CompileReport.ModuleBuild("demo:app:1", workTree.toRealPath().toString(), workTree.toRealPath().resolve("pom.xml").toString(), "jar",
                    List.of(), List.of(), CompileReport.Result.SUCCEEDED, StringUtils.EMPTY)), Path.of(request.getProperties().getProperty(CompileReport.PROP_REPORT_FILE)));
            out(request, "[INFO] BUILD SUCCESS");
            return 0;
        }, request -> {
            out(request, "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-checkstyle-plugin:3.6.0:check (validate) on project app");
            return 1;
        }));

        assertTrue(fork.compile(args, false, Duration.ZERO, TIMEOUT) instanceof BuildVerdict.Passed);
        assertTrue(fork.test(args, false, Duration.ZERO, TIMEOUT, List.of()) instanceof BuildVerdict.Failed);

        assertEquals(List.of("demo:app:1"), fork.reactorModules().stream().map(ReactorBuild.Module::getId).toList());
    }
    /**
     * A report this plugin cannot read, from an event spy of another codiqo build, fails no compile run that passed, and
     * leaves the failed build's source-only index no modules to leave out.
     */
    @Test
    void aReportThisPluginCannotReadFailsNoCommit() throws Exception {
        MavenFork fork = fork(withEventSpy(), null, new ScriptedMaven(request -> {
            Files.writeString(Path.of(request.getProperties().getProperty(CompileReport.PROP_REPORT_FILE)), "modules=1\nmodule.0.id=demo:app:1\nmodule.0.result=REWRITTEN\n", StandardCharsets.UTF_8);
            out(request, "[INFO] BUILD SUCCESS");
            return 0;
        }));

        assertTrue(fork.compile(args, false, Duration.ZERO, TIMEOUT) instanceof BuildVerdict.Passed);
        assertEquals(List.of(), fork.reactorModules());
    }
    @Test
    void aTestRunTheDeadlineCutShortIsScoredFromWhatItsTestsWrote() throws Exception {
        MavenFork fork = fork(withoutCoverage(), null, new ScriptedMaven(request -> {
            out(request, "[INFO] -------------------------------------------------------", "[INFO]  T E S T S");
            Files.writeString(reports.resolve("TEST-demo.ATest.xml"), """
                    <testsuite name="demo.ATest" tests="3" failures="0" errors="0" skipped="0" time="0.5"/>
                    """, StandardCharsets.UTF_8);
            Thread.sleep(PAST_THE_TIMEOUT_MILLIS);
            return 0;
        }));

        BuildVerdict.Passed passed = (BuildVerdict.Passed) fork.test(args, false, Duration.ZERO, SHORT_TIMEOUT, List.of(reports.toFile()));
        TestRun run = passed.getTestRun().orElseThrow();
        assertEquals(3, run.getTests());
        assertTrue(run.getCutOff().filter(reason -> Strings.CS.startsWith(reason, "the test run reached the build's deadline")).isPresent(), run.getCutOff().toString());
    }
    /** a passed run's verdict carries the Error Prone warnings that run printed, each once */
    @Test
    void aPassedRunCarriesTheErrorProneWarningsItPrinted() throws Exception {
        String warning = "[WARNING] " + workTree.toRealPath().resolve(SOURCE) + ":[1,10] [FormatString] extra format arguments: used 0, provided 2";
        MavenFork fork = fork(withoutCoverage(), null, new ScriptedMaven(request -> {
            out(request, warning, warning, "[INFO] BUILD SUCCESS");
            return 0;
        }));

        BuildVerdict.Passed passed = (BuildVerdict.Passed) fork.compile(args, false, Duration.ZERO, TIMEOUT);
        assertEquals(List.of(new CompilerFinding("errorprone", "FormatString", SOURCE, 1, "extra format arguments: used 0, provided 2")), passed.getCompilerFindings());
    }
    /**
     * A time-machine run resolves the commit's snapshots into the project's private repository, which the language
     * server's settings name, and records what it picked; closing the fork deletes that record.
     */
    @Test
    void aTimeMachineRunPinsTheCommitsSnapshots() throws Exception {
        ScriptedMaven maven = new ScriptedMaven(request -> 0);
        MavenFork fork = new MavenFork(session(), withTimeMachine(), null, maven.invoker, new SystemStreamLog());

        assertTrue(fork.compile(args, true, Duration.ZERO, TIMEOUT) instanceof BuildVerdict.Passed);
        MavenFork.SnapshotPin pin = fork.snapshotPin().orElseThrow();
        try {
            InvocationRequest request = maven.requests.iterator().next();
            assertEquals(pin.getLocalRepository(), request.getLocalRepositoryDirectory(null), "the build resolved into the pinned repository");
            assertEquals(pin.getLocalRepository(), fork.buildRepository(), "the source jars are purged from the pinned repository");
            assertEquals(pin.getMetadataDirectory().getAbsolutePath(), request.getProperties().getProperty(TimeMachineConfig.PROP_META_DIR));
            assertTrue(Strings.CS.contains(Files.readString(fork.languageServerSettings().toPath()), pin.getLocalRepository().getAbsolutePath()),
                    "the language server's settings name the pinned repository");

            fork.close();
            assertFalse(pin.getMetadataDirectory().exists(), "closing the fork deletes the snapshot metadata");
        } finally {
            FileUtils.deleteQuietly(pin.getLocalRepository());
        }
    }
    /**
     * The latest-snapshots fallback pins nothing, and drops the pin and the metadata of the rung that failed before it.
     * It builds into the session's repository, which the language server's settings then name and the source jars are
     * purged from: left to its defaults, the server read ~/.m2's repository while the purge cleaned the session's.
     */
    @Test
    void theLatestSnapshotsFallbackPinsNothing() throws Exception {
        ScriptedMaven maven = new ScriptedMaven(request -> 1, request -> 0);
        MavenFork fork = new MavenFork(session(), withTimeMachine(), null, maven.invoker, new SystemStreamLog());

        assertTrue(fork.compile(args, true, Duration.ZERO, TIMEOUT) instanceof BuildVerdict.Failed);
        MavenFork.SnapshotPin failedRung = fork.snapshotPin().orElseThrow();
        File failedRungSettings = fork.languageServerSettings();
        try {
            assertTrue(fork.compile(args, false, Duration.ZERO, TIMEOUT) instanceof BuildVerdict.Passed);
            assertTrue(fork.snapshotPin().isEmpty(), "a build that pins no snapshot leaves no pin");
            assertFalse(failedRung.getMetadataDirectory().exists(), "the failed rung's metadata is not attached to this build");
            assertFalse(failedRungSettings.exists(), "the failed rung's settings, naming the private repository, are gone");
            assertBuiltIntoTheSessionsRepository(fork, Iterables.getLast(maven.requests));
        } finally {
            FileUtils.deleteQuietly(failedRung.getLocalRepository());
        }
    }
    /**
     * A run with the time machine off builds into the session's repository too, and the test run keeps the compile run's
     * settings file, which the language server was started with between the two runs.
     */
    @Test
    void aRunWithoutTheTimeMachineBuildsIntoTheSessionsRepository() throws Exception {
        ScriptedMaven maven = new ScriptedMaven(request -> 0, request -> 0);
        MavenFork fork = new MavenFork(session(), withoutCoverage(), null, maven.invoker, new SystemStreamLog());

        assertTrue(fork.compile(args, false, Duration.ZERO, TIMEOUT) instanceof BuildVerdict.Passed);
        assertBuiltIntoTheSessionsRepository(fork, Iterables.getLast(maven.requests));
        File compileRunSettings = fork.languageServerSettings();

        assertTrue(fork.test(args, false, Duration.ZERO, TIMEOUT, List.of()) instanceof BuildVerdict.Passed);
        assertBuiltIntoTheSessionsRepository(fork, Iterables.getLast(maven.requests));
        assertEquals(compileRunSettings, fork.languageServerSettings(), "the test run keeps the settings file the language server reads");

        fork.close();
        assertFalse(compileRunSettings.exists(), "closing the fork deletes the settings, which carry the session's credentials");
    }
    private void assertBuiltIntoTheSessionsRepository(MavenFork fork, InvocationRequest request) throws IOException {
        assertEquals(hostRepository.toFile(), request.getLocalRepositoryDirectory(null), "the fork builds into the session's repository");
        assertEquals(hostRepository.toFile(), fork.buildRepository(), "the source jars are purged from the session's repository");
        assertTrue(Strings.CS.contains(Files.readString(fork.languageServerSettings().toPath()), hostRepository.toFile().getAbsolutePath()),
                "the language server's settings name the session's repository");
    }
    private MavenFork fork(MavenFork.Extensions extensions, String forkMavenOpts, ScriptedMaven maven) {
        return new MavenFork(session(), extensions, forkMavenOpts, maven.invoker, new SystemStreamLog());
    }
    private MavenFork.Extensions withCoverage() {
        return new MavenFork.Extensions(List.of(), List.of(jar("injector")), null, null, jar("agent"));
    }
    /**
     * the session a fork reads: the project its private repository is named after, the settings the language server's
     * are copied from, and the session's own repository
     */
    @SuppressWarnings("deprecation")
    private MavenSession session() {
        MavenProject top = new MavenProject();
        top.setFile(workTree.resolve("pom.xml").toFile());

        MavenSession toReturn = mock(MavenSession.class, RETURNS_DEEP_STUBS);
        when(toReturn.getTopLevelProject()).thenReturn(top);
        when(toReturn.getSettings()).thenReturn(new Settings());
        when(toReturn.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir()).thenReturn(hostRepository.toFile());
        return toReturn;
    }
    private MavenFork.Extensions withTimeMachine() {
        return new MavenFork.Extensions(List.of(jar("time-machine")), null, null, null, null);
    }
    private MavenFork.Extensions withEventSpy() {
        return new MavenFork.Extensions(List.of(), null, null, List.of(jar("eventspy")), null);
    }
    private static MavenFork.Extensions withoutCoverage() {
        return new MavenFork.Extensions(List.of(), null, null, null, null);
    }
    private File jar(String name) {
        return jars.resolve(name + ".jar").toFile();
    }
}
