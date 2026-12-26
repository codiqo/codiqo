package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.gradle.api.DefaultTask;
import org.gradle.api.Task;
import org.gradle.api.artifacts.ResolveException;
import org.gradle.api.internal.tasks.TaskStateInternal;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.TestReport;
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification;
import org.gradle.testing.jacoco.tasks.JacocoReport;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableMap;

import io.codiqo.client.model.AnalysisExcludeCategory;

/** failures shaped as Gradle 9.9's failed tasks threw them: the task's own message, then the causes beneath it */
class BuildFailuresTest {
    private static final String COMPILE_ERROR = "Compilation failed; see the compiler output below.\n/work/src/main/java/app/App.java:5: error: cannot find symbol\n1 error";
    private static final String ERROR_PRONE_CRASH = "/work/src/main/java/app/App.java:4: error: An unhandled exception was thrown by the Error Prone static analysis plugin.";
    /** as Gradle 9.9 reports a dependency without a version: it searches no Maven repository for one, so it names none */
    private static final String MANAGED_A_WITHOUT_VERSION = "Could not find com.example:managed-a:.\nRequired by:\n    project ':app'";

    @Test
    void everyDependencyGradleCouldNotResolveReachesTheDetail() {
        ResolveException unresolved = new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new IllegalStateException("Could not find com.example:missing-a:1.0.\nSearched in the following locations:\n  - https://repo.example/com/example/missing-a/1.0/missing-a-1.0.pom"),
                new IllegalStateException("Could not find com.example:missing-b:1.0.\nSearched in the following locations:\n  - https://repo.example/com/example/missing-b/1.0/missing-b-1.0.pom")));

        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(unresolved)), Map.of()).orElseThrow();

        assertTrue(Strings.CS.contains(failure.getDetail(), "missing-a"), failure.getDetail());
        assertTrue(Strings.CS.contains(failure.getDetail(), "missing-b"), "getCause() names only the first: " + failure.getDetail());
        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory());
        assertEquals(Optional.empty(), failure.getCompilerCrash());
    }
    @Test
    void anAuthorsErrorBesideADownloadThatFailedStaysTheAuthors() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(ImmutableMap.of(
                ":app:compileJava", task(new IllegalStateException(COMPILE_ERROR)),
                ":docs:fetchTheme", task(new IllegalStateException("Could not GET 'https://repo.example/theme-1.0.zip'.", new IllegalStateException("Received status code 503 from server")))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "under --continue an unrelated download failure must not hide the author's error");
    }
    @Test
    void downloadsThatFailedAloneAreTheEnvironments() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(ImmutableMap.of(
                ":app:compileJava", task(new IllegalStateException("Could not GET 'https://repo.example/lib-1.0.pom'.", new IllegalStateException("Received status code 503 from server"))),
                ":docs:fetchTheme", task(new IllegalStateException("Could not GET 'https://repo.example/theme-1.0.zip'.", new IllegalStateException("Received status code 503 from server")))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory());
    }
    @Test
    void aModuleGradleReportsFromItsCacheOfMissingOnesIsTheEnvironments() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(
                Map.of(":compileTestJava", task(new Unresolved("Could not resolve all files for configuration ':testCompileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:missing-test:1.0.\nRequired by:\n    root project 'app'"))))),
                Map.of(":testRuntimeClasspath", new Unresolved("Could not resolve all files for configuration ':testRuntimeClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:missing-test:1.0.\nSearched in the following locations:\n  - https://repo.example/com/example/missing-test/1.0/missing-test-1.0.pom")))))
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "the task's report repeats a module the build searched remotely, naming no repository");
        assertTrue(failure.getDetail().startsWith(":compileTestJava:"), "the failed task comes before what the collector reported: " + failure.getDetail());
    }
    @Test
    void aModuleAPlatformThatWasNotFoundLeftWithoutAVersionIsTheEnvironments() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new ModuleVersionNotFoundException("Could not find com.example:example-bom:2.0-INTERNAL-SNAPSHOT.\nSearched in the following locations:\n  - https://repo.example/com/example/example-bom/2.0-INTERNAL-SNAPSHOT/maven-metadata.xml\nRequired by:\n    project ':app'"),
                new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION),
                new ModuleVersionNotFoundException("Could not find com.example:managed-b:.\nRequired by:\n    project ':app'"))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "the platform that would have given the modules their versions was not found remotely");
    }
    @Test
    void aModuleAPlatformThatCouldNotBeDownloadedLeftWithoutAVersionIsTheEnvironments() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION),
                new IllegalStateException("Could not resolve com.example:example-bom:2.0.",
                        new IllegalStateException("Could not get resource 'https://repo.example/com/example/example-bom/2.0/example-bom-2.0.pom'.",
                                new IllegalStateException("Could not GET 'https://repo.example/com/example/example-bom/2.0/example-bom-2.0.pom'. Received status code 401 from server: Unauthorized"))))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "a private repository refusing the platform is no not-found report, and still the environment's");
    }
    @Test
    void aModuleWithoutAVersionIsReadFromWindowsLineEndingsToo() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new ModuleVersionNotFoundException("Could not find com.example:example-bom:2.0.\r\nSearched in the following locations:\r\n  - https://repo.example/com/example/example-bom/2.0/example-bom-2.0.pom\r\nRequired by:\r\n    project ':app'"),
                new ModuleVersionNotFoundException("Could not find com.example:managed-a:.\r\nRequired by:\r\n    project ':app'"))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "Gradle separates the lines with the platform's separator");
    }
    @Test
    void aModuleDeclaredWithoutAVersionIsTheAuthors() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "Gradle reports a dependency its author wrote without a version in the same words");
    }
    @Test
    void aJarMissingFromTheAuthorsFlatDirIsTheAuthorsBesideAMissingPlatformToo() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new ModuleVersionNotFoundException("Could not find com.example:example-bom:2.0.\nSearched in the following locations:\n  - https://repo.example/com/example/example-bom/2.0/example-bom-2.0.pom"),
                new ModuleVersionNotFoundException("Could not find :vendored:.\nSearched in the following locations:\n  - file:/work/libs/vendored.jar\nRequired by:\n    project ':app'"))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "a jar declared by name alone has no group a platform could manage");
    }
    @Test
    void aModuleWithoutAVersionSearchedRemotelyIsJudgedOnItsOwn() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new ModuleVersionNotFoundException("Could not find org.example:module:.\nSearched in the following locations:\n  - https://ivy.example/org.example/module/ivy.xml\nRequired by:\n    project ':app'"))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "an Ivy repository searched for it remotely and did not find it");
    }
    @Test
    void aModuleWithoutAVersionDoesNotHideAVariantTheAuthorGotWrong() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(), Map.of(":app:compileClasspath",
                new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:example-bom:2.0.\nSearched in the following locations:\n  - https://repo.example/com/example/example-bom/2.0/example-bom-2.0.pom"),
                        new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION),
                        new IllegalStateException("Could not resolve project :lib.\nNo matching variant of project :lib was found.")))))
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "every other cause of the failure is still judged on its own");
    }
    @Test
    void aModuleWithoutAVersionFollowsAnyDownloadThatFailedBesideIt() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION),
                new IllegalStateException("Could not resolve com.example:lib:1.0.",
                        new IllegalStateException("Could not GET 'https://repo.example/com/example/lib/1.0/lib-1.0.pom'. Received status code 503 from server: Service Unavailable")))))),
                Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "the failure does not say which cause was the platform, and the build could not have passed here");
    }
    @Test
    void aModuleWithoutAVersionFollowsAPlatformReportedFromTheCache() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(
                Map.of(":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:example-bom:2.0-INTERNAL-SNAPSHOT.\nRequired by:\n    project ':app'"),
                        new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION))))),
                Map.of(":app:compileClasspath", new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:example-bom:2.0-INTERNAL-SNAPSHOT.\nSearched in the following locations:\n  - https://repo.example/com/example/example-bom/2.0-INTERNAL-SNAPSHOT/maven-metadata.xml\nRequired by:\n    project ':app'"),
                        new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION)))))
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "the task's report of the platform repeats one the build searched remotely");
    }
    @Test
    void aModuleWithoutAVersionDoesNotFollowAModuleMissingFromAnotherTask() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(ImmutableMap.of(
                ":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException(MANAGED_A_WITHOUT_VERSION)))),
                ":docs:compileJava", task(new Unresolved("Could not resolve all files for configuration ':docs:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:missing:1.0.\nSearched in the following locations:\n  - https://repo.example/com/example/missing/1.0/missing-1.0.pom"))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "a platform :app needed would have been missing from :app's own classpath");
    }
    @Test
    void anAuthorsResolutionErrorBesideADownloadThatFailedStaysTheAuthors() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(ImmutableMap.of(
                ":app:compileJava", task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new IllegalStateException("Dependency verification failed for configuration ':app:compileClasspath'")))),
                ":docs:fetchTheme", task(new IllegalStateException("Could not GET 'https://repo.example/theme-1.0.zip'.", new IllegalStateException("Received status code 503 from server")))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "a verification metadata the author did not update is the author's");
    }
    @Test
    void aLocalProjectGradleCouldNotMatchStaysTheAuthors() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava",
                task(new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(new IllegalStateException(
                        "Could not resolve project :lib.\nNo matching variant of project :lib was found."))))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory());
    }
    @Test
    void aMissingModuleDoesNotHideAVariantTheAuthorGotWrongInTheSameConfiguration() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(), Map.of(":app:compileClasspath",
                new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:missing:1.0.\nSearched in the following locations:\n  - https://repo.example/com/example/missing/1.0/missing-1.0.pom"),
                        new IllegalStateException("Could not resolve project :lib.\nNo matching variant of project :lib was found.")))))
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "each cause of a resolve failure is classified on its own");
    }
    @Test
    void aJarMissingFromTheAuthorsOwnRepositoryIsTheAuthors() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(), Map.of(":compileClasspath",
                new Unresolved("Could not resolve all files for configuration ':compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find :vendored:1.0.\nRequired by:\n    root project 'app'")))))
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "a flatDir repository names no URL: nothing was searched remotely");
    }
    @Test
    void aBundleInsideABundleIsSplitToo() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(), Map.of(":app:compileClasspath",
                new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Could not find com.example:missing:1.0.\nSearched in the following locations:\n  - https://repo.example/com/example/missing/1.0/missing-1.0.pom"),
                        new Unresolved("Could not resolve com.example:transformed:1.0.", List.of(
                                new IllegalStateException("Could not GET 'https://repo.example/x.pom'. Received status code 503 from server"),
                                new IllegalStateException("Could not resolve project :lib.\nNo matching variant of project :lib was found.")))))))
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "a failed fetch in a nested bundle must not hide the author's variant beside it");
    }
    @Test
    void aProjectThatDefinesNoRepositoryIsTheAuthors() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(), Map.of(":app:compileClasspath",
                new Unresolved("Could not resolve all files for configuration ':app:compileClasspath'.", List.of(
                        new ModuleVersionNotFoundException("Cannot resolve external dependency com.example:lib:1.0 because no repositories are defined.")))))
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "Gradle throws its not-found exception for a build that declares no repository too");
    }
    @Test
    void aClassOfTheAuthorsNamedLikeGradlesIsNoDownloadThatFailed() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new IllegalStateException(
                "Compilation failed; see the compiler output below.\n/work/src/main/java/app/App.java:5: error: cannot find symbol\n  symbol:   class ArtifactNotFoundException"))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory(), "the not-found rule reads the failure's own class, never its text");
    }
    @Test
    void aHostThatCouldNotBeFoundIsReadFromItsExceptionsClass() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:spotlessApply",
                task(new IllegalStateException("Failed to load the formatter from https://download.example/updates/p2.index", new UnknownHostException("download.example")))), Map.of())
                .orElseThrow();

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, failure.getCategory(), "the message is the host alone, its class says what failed");
        assertTrue(Strings.CS.contains(failure.getDetail(), "download.example"), failure.getDetail());
        assertFalse(Strings.CS.contains(failure.getDetail(), "java.net.UnknownHostException"), "the detail stays the messages: " + failure.getDetail());
    }
    @Test
    void aCrashBeyondTheDetailsLimitIsStillFound() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(ImmutableMap.of(
                ":app:compileJava", task(new IllegalStateException(COMPILE_ERROR + StringUtils.repeat('x', 10_000))),
                ":lib:compileJava", task(new IllegalStateException("Compilation failed; see the compiler output below.\n" + ERROR_PRONE_CRASH))), Map.of())
                .orElseThrow();

        assertEquals(Optional.of(ERROR_PRONE_CRASH), failure.getCompilerCrash());
        assertTrue(failure.getDetail().length() <= 4096, "the detail is still cut: " + failure.getDetail().length());
    }
    @Test
    void aCompileErrorIsTheAuthors() {
        BuildFailures.BuildFailure failure = BuildFailures.classify(Map.of(":app:compileJava", task(new IllegalStateException(COMPILE_ERROR))), Map.of()).orElseThrow();

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory());
        assertEquals(Optional.empty(), failure.getCompilerCrash());
        assertTrue(failure.getDetail().startsWith(":app:compileJava: Execution failed for task ':app:compileJava'."), failure.getDetail());
    }
    /**
     * A test run codiqo's timeout cut short fails its Test task, the JaCoCo report that cannot read the coverage file the
     * killed JVM left cut, and the aggregated test report: none of them says anything of the classes, so the build did
     * not fail. A compile task, or any other task, that failed still fails it.
     */
    @Test
    void theReportsOfATestRunCutShortFailNoBuild() {
        Task test = failed(org.gradle.api.tasks.testing.Test.class, ":app:test", "There were failing tests.");
        Task coverage = failed(JacocoReport.class, ":app:jacocoTestReport", "Unable to read execution data file app/build/jacoco/test.exec");
        Task verification = failed(JacocoCoverageVerification.class, ":app:jacocoTestCoverageVerification", "Rule violated for bundle app");
        Task aggregated = failed(TestReport.class, ":testReport", "Could not read test results");
        assertEquals(Optional.empty(), BuildFailures.of(List.of(test, coverage, verification, aggregated), Map.of()));

        Task compile = failed(JavaCompile.class, ":app:compileJava", COMPILE_ERROR);
        Task custom = failed(DefaultTask.class, ":app:checkCoverageBadge", "coverage below 80%");
        BuildFailures.BuildFailure failure = BuildFailures.of(List.of(test, coverage, compile, custom, aggregated), Map.of()).orElseThrow();
        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, failure.getCategory());
        assertTrue(failure.getDetail().startsWith(":app:compileJava: "), failure.getDetail());
        assertTrue(failure.getDetail().contains(":app:checkCoverageBadge: coverage below 80%"), failure.getDetail());
        assertFalse(failure.getDetail().contains("jacocoTestReport"), failure.getDetail());
    }
    @Test
    void aModuleIsMissingOnlyWhenNoPartOfTheFailureIsADownload() {
        Throwable notFound = new ModuleVersionNotFoundException("Could not find com.example:agent:1.0.");
        Throwable download = new IllegalStateException("Could not GET 'https://repo.example/agent-1.0.pom'.", new IllegalStateException("Received status code 503 from server"));

        assertTrue(BuildFailures.isMissing(new Unresolved("Could not resolve all files for configuration 'agent'.", List.of(notFound))));
        assertFalse(BuildFailures.isMissing(new Unresolved("Could not resolve all files for configuration 'agent'.", List.of(download))));
        assertFalse(BuildFailures.isMissing(new Unresolved("Could not resolve all files for configuration 'agent'.", List.of(notFound, download))));
    }
    @Test
    void noTaskFailedNoFailure() {
        assertEquals(Optional.empty(), BuildFailures.classify(Map.of(), Map.of()));
    }
    /** a task of the type that failed with the message, its state as Gradle's concrete tasks return it */
    private static Task failed(Class<? extends Task> type, String path, String message) {
        TaskStateInternal state = mock(TaskStateInternal.class);
        when(state.getFailure()).thenReturn(new IllegalStateException(message));
        Task toReturn = mock(type);
        when(toReturn.getPath()).thenReturn(path);
        when(toReturn.getState()).thenReturn(state);
        return toReturn;
    }
    /** the task's own failure, whose cause is what went wrong */
    private static Throwable task(Throwable cause) {
        return new IllegalStateException("Execution failed for task ':app:compileJava'.", cause);
    }

    /**
     * Stands for Gradle's own resolve failures, which build a {@link ResolveException} through the constructor kept for
     * its subclasses. The public ones are deprecated, log a deprecation warning when called and are gone or protected
     * from Gradle 9, so a test that called them would break on the next Gradle API it compiles against.
     */
    private static final class Unresolved extends ResolveException {
        private static final long serialVersionUID = 1L;

        private Unresolved(String message, List<? extends Throwable> causes) {
            super(message, causes, false);
        }
    }
    /** stands for Gradle's internal exception of that name: the not-found rule reads a failure's class by its name */
    private static final class ModuleVersionNotFoundException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private ModuleVersionNotFoundException(String message) {
            super(message);
        }
    }
}
