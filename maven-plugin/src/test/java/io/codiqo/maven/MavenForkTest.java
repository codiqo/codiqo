package io.codiqo.maven;

import static io.codiqo.maven.ScriptedMaven.err;
import static io.codiqo.maven.ScriptedMaven.out;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.shared.invoker.InvocationRequest;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;
import io.codiqo.api.testing.TestRun;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.maven.coverage.CoverageInjectorConfig;
import io.codiqo.maven.eventspy.CompileReport;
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
            CompileReport.write(List.of(new CompileReport.ModuleBuild("demo:app:1", workTree.toRealPath().toString(), "jar",
                    List.of(workTree.toRealPath().resolve("src/main/java").toString()), List.of(), CompileReport.Result.FAILED, messages)),
                    Path.of(request.getProperties().getProperty(CompileReport.PROP_REPORT_FILE)));
            out(request, "[ERROR] COMPILATION ERROR : ", "[ERROR] " + source + ":[1,10] cannot find symbol");
            return 1;
        }));

        BuildVerdict.Failed failed = (BuildVerdict.Failed) fork.compile(args, false, Duration.ZERO, TIMEOUT);
        assertTrue(failed.isAuthors());
        assertEquals(List.of(new CompileErrorModel().path(SOURCE).line(1).column(10).message("cannot find symbol")), failed.getCompileFailure().getErrors());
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
    private MavenFork fork(MavenFork.Extensions extensions, String forkMavenOpts, ScriptedMaven maven) {
        return new MavenFork(mock(MavenSession.class, RETURNS_DEEP_STUBS), extensions, forkMavenOpts, maven.invoker, new SystemStreamLog());
    }
    private MavenFork.Extensions withCoverage() {
        return new MavenFork.Extensions(List.of(), List.of(jar("injector")), null, null, jar("agent"));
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
