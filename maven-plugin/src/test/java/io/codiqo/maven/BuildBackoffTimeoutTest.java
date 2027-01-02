package io.codiqo.maven;

import static io.codiqo.maven.ScriptedMaven.out;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.apache.maven.settings.Settings;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.maven.eventspy.BuildFailureConfig;
import io.codiqo.maven.eventspy.CompileReport;
import io.codiqo.submit.outcome.BuildVerdict;

/**
 * The time-machine ladder answers a timeout with no further attempt, and says that the build timed out: a build that ran
 * out of time is the environment's failure, never the author's broken build that a review scores as degraded.
 */
class BuildBackoffTimeoutTest {
    private static final String SOURCE = "src/main/java/demo/A.java";
    /** long enough for the first attempt to end on its own on a busy machine, which the second outlasts */
    private static final Duration BUILD_TIMEOUT = Duration.ofMillis(500);
    private static final long PAST_THE_TIMEOUT_MILLIS = 1500L;

    @TempDir
    Path workTree;

    @TempDir
    Path hostRepository;

    @TempDir
    Path jars;

    private Git git;
    private ScriptedMaven maven;

    @AfterEach
    void close() {
        git.close();
        /** the commit-faithful attempt made the project's private local repository, which outlives a real run */
        FileUtils.deleteQuietly(maven.requests.iterator().next().getLocalRepositoryDirectory(null));
    }
    @Test
    void aLastAttemptThatTimedOutSaysSo() throws Exception {
        Path source = workTree.toRealPath().resolve(SOURCE);
        maven = new ScriptedMaven(request -> {
            CompileReport.write(List.of(new CompileReport.ModuleBuild("demo:app:1", workTree.toRealPath().toString(), workTree.toRealPath().resolve("pom.xml").toString(), "jar",
                    List.of(workTree.toRealPath().resolve("src/main/java").toString()), List.of(), CompileReport.Result.FAILED,
                    source + ":[1,10] cannot find symbol" + StringUtils.LF)),
                    Path.of(request.getProperties().getProperty(CompileReport.PROP_REPORT_FILE)));
            out(request,
                    "[ERROR] Failed to execute goal on project app: Could not resolve dependencies for project demo:app:jar:1",
                    "[ERROR] [Help 1] http://cwiki.apache.org/confluence/display/MAVEN/DependencyResolutionException");
            return 1;
        }, request -> {
            out(request, "[INFO] Building app 1");
            Thread.sleep(PAST_THE_TIMEOUT_MILLIS);
            return 0;
        });
        RunArgs args = args();

        BuildVerdict.Failed failed = (BuildVerdict.Failed) MavenCommitBuild.builder()
                .args(args)
                .fork(new MavenFork(session(), extensions(), null, maven.invoker, new SystemStreamLog()))
                .log(new SystemStreamLog())
                .build()
                .buildWithBackoff();

        assertTrue(failed.isTimedOut(), "the latest-snapshots attempt timed out");
        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failed.getCategory(), "the commit-faithful attempt is still the headline");
        assertEquals(List.of(new CompileErrorModel().path(SOURCE).line(1).column(10).message("cannot find symbol")), failed.getCompileFailure().getErrors(),
                "the commit-faithful attempt's errors are the ones compared with a later commit's");
        assertEquals(2, maven.requests.size(), "both attempts ran");
        assertNotNull(maven.requests.iterator().next().getLocalRepositoryDirectory(null), "the first attempt pinned the commit's snapshots");
    }
    /** the URL that shows a failed download can hold, or be, one of the secrets the detail loses */
    @Test
    void aFailedDownloadIsToldByTheTextBeforeItIsScrubbed(@TempDir Path home) throws Exception {
        String registry = "https://registry.example.com/repository/maven";
        Files.createDirectory(home.resolve(".m2"));
        Files.writeString(home.resolve(".m2").resolve("settings.xml"), "<settings><servers><server><password>" + registry + "</password></server></servers></settings>");
        ScriptedMaven.Run download = request -> {
            out(request, "[ERROR] Failed to execute goal com.example:formatter:1:apply on project app: " + registry + "/rules.xml: Connection refused");
            return 1;
        };
        maven = new ScriptedMaven(download, download);
        RunArgs args = args();

        String userHome = System.setProperty("user.home", home.toString());
        try {
            BuildVerdict.Failed failed = (BuildVerdict.Failed) MavenCommitBuild.builder()
                    .args(args)
                    .fork(new MavenFork(session(), extensions(), null, maven.invoker, new SystemStreamLog()))
                    .log(new SystemStreamLog())
                    .build()
                    .buildWithBackoff();

            assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failed.getCategory());
            assertFalse(failed.getDetail().contains(registry), failed.getDetail());
        } finally {
            System.setProperty("user.home", userHome);
        }
    }
    /** cut before it is scrubbed, the detail would end in half a password, which matches no secret */
    @Test
    void aPasswordAtTheEndOfTheDetailIsScrubbedWhole(@TempDir Path home) throws Exception {
        String password = "Reg1stry-Passw0rd";
        Files.createDirectory(home.resolve(".m2"));
        Files.writeString(home.resolve(".m2").resolve("settings.xml"), "<settings><servers><server><password>" + password + "</password></server></servers></settings>");
        RunArgs args = args();
        /** below what one attempt keeps of its detail, or that cut would hide this one */
        args.setBuildErrorCaptureLimit(100);
        ScriptedMaven.Run build = request -> {
            Files.writeString(Path.of(request.getProperties().getProperty(BuildFailureConfig.PROP_REPORT_FILE)),
                    StringUtils.repeat('x', args.getBuildErrorCaptureLimit() - password.length() / 2) + password + StringUtils.repeat('y', password.length()));
            out(request, "[ERROR] Failed to execute goal on project app: Compilation failure");
            return 1;
        };
        maven = new ScriptedMaven(build, build, build, build, build, build, build, build);

        String userHome = System.setProperty("user.home", home.toString());
        try {
            BuildVerdict.Failed failed = (BuildVerdict.Failed) MavenCommitBuild.builder()
                    .args(args)
                    .fork(new MavenFork(session(), extensions(), null, maven.invoker, new SystemStreamLog()))
                    .log(new SystemStreamLog())
                    .build()
                    .buildWithBackoff();

            assertFalse(failed.getDetail().contains(password.substring(0, 4)), StringUtils.right(failed.getDetail(), 200));
        } finally {
            System.setProperty("user.home", userHome);
        }
    }
    /** the failure report holds whole stack traces, whose last cause can lie past the end of the detail */
    @Test
    void aFailedDownloadDeepInTheReportIsTheEnvironments() throws Exception {
        RunArgs args = args();
        ScriptedMaven.Run build = request -> {
            Files.writeString(Path.of(request.getProperties().getProperty(BuildFailureConfig.PROP_REPORT_FILE)),
                    StringUtils.repeat('x', args.getBuildErrorCaptureLimit()) + "\nCaused by: java.net.ConnectException: https://registry.example.com/rules.xml: Connection refused");
            out(request, "[ERROR] Failed to execute goal com.example:formatter:1:apply on project app");
            return 1;
        };
        maven = new ScriptedMaven(build, build, build, build, build, build, build, build);

        BuildVerdict.Failed failed = (BuildVerdict.Failed) MavenCommitBuild.builder()
                .args(args)
                .fork(new MavenFork(session(), extensions(), null, maven.invoker, new SystemStreamLog()))
                .log(new SystemStreamLog())
                .build()
                .buildWithBackoff();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failed.getCategory());
    }
    /** under -T another module can fail on a download after the author's own failure filled the detail */
    @Test
    void aFailedDownloadPastTheDetailDoesNotExcuseTheAuthor() throws Exception {
        ScriptedMaven.Run build = request -> {
            out(request,
                    "[ERROR] Failed to execute goal on project app: Compilation failure",
                    "[ERROR] " + StringUtils.repeat('x', new RunArgs().getBuildErrorCaptureLimit()),
                    "[ERROR] https://registry.example.com/rules.xml: Connection refused");
            return 1;
        };
        /** one for each step of the time machine's ladder, which a build the author broke goes down whole */
        maven = new ScriptedMaven(build, build, build, build, build, build, build, build);
        RunArgs args = args();

        BuildVerdict.Failed failed = (BuildVerdict.Failed) MavenCommitBuild.builder()
                .args(args)
                .fork(new MavenFork(session(), extensions(), null, maven.invoker, new SystemStreamLog()))
                .log(new SystemStreamLog())
                .build()
                .buildWithBackoff();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failed.getCategory());
    }
    private RunArgs args() throws Exception {
        Files.writeString(workTree.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.createDirectories(workTree.resolve(SOURCE).getParent());
        Files.writeString(workTree.resolve(SOURCE), "class A {}", StandardCharsets.UTF_8);
        git = Git.init().setInitialBranch("main").setDirectory(workTree.toFile()).call();
        git.add().addFilepattern(".").call();
        RevCommit commit = git.commit().setMessage("add A").setAuthor("Author", "author@example.com").setSign(false).call();

        RunArgs toReturn = new RunArgs();
        toReturn.setGit(git.getRepository());
        toReturn.setCommitId(commit.getName());
        toReturn.setBuildTimeout(BUILD_TIMEOUT);
        return toReturn;
    }
    /** the session the time machine reads: the project its private repository is named after, and the host's own */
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
    private MavenFork.Extensions extensions() {
        return new MavenFork.Extensions(List.of(jar("time-machine")), null, null, List.of(jar("eventspy")), null);
    }
    private File jar(String name) {
        return jars.resolve(name + ".jar").toFile();
    }
}
