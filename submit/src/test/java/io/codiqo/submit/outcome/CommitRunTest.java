package io.codiqo.submit.outcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import com.google.common.collect.Lists;

import io.codiqo.api.ClassGraphSpec;
import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.testing.TestRun;
import io.codiqo.api.testing.TestRuns;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.AnalysisExcludeModel;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.client.model.DiagnosticModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.client.model.TestRunModel;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.llm.review.LocalReview;
import io.codiqo.llm.review.LocalReviewModels;
import io.codiqo.llm.review.LocalReviewer;
import io.codiqo.llm.review.ReviewVerdict;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.CommitBuildFailedException;
import io.codiqo.submit.InMemoryCodiqoServer;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.ProjectHaltedException;
import io.codiqo.submit.ScriptedLanguages;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.review.BackgroundReview;
import io.codiqo.submit.review.LocalReviewRun;
import io.codiqo.util.DownloadFailedException;

/**
 * A commit's run through its interface, against Codiqo kept in memory, a build scripted per test and language
 * processors that start no language server: the outcome each kind of commit and failure ends in, and what the run sent
 * for it.
 */
class CommitRunTest {
    private static final PersonIdent AUTHOR = new PersonIdent("Author", "author@example.com");
    private static final LogFactory LOGS = _ -> new NoopLog();
    private static final String BUILD_DETAIL = "[ERROR] A.java:[1,10] cannot find symbol";
    private static final String PROVIDER_SUMMARY = "the LLM provider answered 429 40 times during the review";
    /** the halt request's limit on its reason (ProjectHalts) */
    private static final int HALT_REASON_LIMIT = 2000;
    /** the coordinator's answer as the review keeps it: one reviewer's area of the commit */
    private static final String COORDINATOR_ANSWER = "{\"tasks\":[{\"paths\":[\"src/main/java/a/A.java\"]}]}";

    @TempDir
    Path tempDir;

    private final InMemoryCodiqoServer server = new InMemoryCodiqoServer();
    /** what the build, the language processors and the review were asked to do, in the order the run asked */
    private final List<String> steps = Lists.newArrayList();
    private final ScriptedBuild build = new ScriptedBuild(steps);
    private final AtomicInteger reviewsStarted = new AtomicInteger();
    private ScriptedLanguages languages = new ScriptedLanguages(steps, DefaultLanguageProcessors.supportedExtensions(new RunArgs()));
    private Git git;

    @BeforeEach
    void initRepo() throws Exception {
        git = Git.init().setInitialBranch("main").setDirectory(tempDir.resolve("repo").toFile()).call();
        commit("src/main/java/a/A.java", "class A {}");
    }
    @AfterEach
    void closeRepo() {
        git.close();
    }
    @Test
    void aCommitTheRulesExcludeIsSettledBeforeItIsBuilt() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        args.setExcludeAuthorEmails(AUTHOR.getEmailAddress());

        CommitOutcome.Excluded excluded = assertInstanceOf(CommitOutcome.Excluded.class, run(args, ReviewStarter.LOCAL).admit().orElseThrow());

        assertEquals(AnalysisExcludeCategory.FILTERED_BY_RULES, excluded.getExclusion().getCategory());
        assertEquals(List.of(args.getCommitId()), List.copyOf(server.exclusions.keySet()));
        assertEquals(0, build.compiled);
    }
    /** a halted project is already halted: the run fails before anything is paid for, and halts nothing again */
    @Test
    void aHaltedProjectAdmitsNoCommit() throws Exception {
        server.halted = true;

        assertThrows(ProjectHaltedException.class, () -> run(args(commit("src/main/java/a/A.java", "class A { int a; }")), ReviewStarter.LOCAL).admit());
        assertEquals(List.of(), server.halts);
    }
    @Test
    void aCommitWithNothingAnalysableIsExcludedWithItsDiffAndNeverBuilt() throws Exception {
        RunArgs args = args(commit("README.md", "# A"));

        CommitOutcome.Excluded excluded = assertInstanceOf(CommitOutcome.Excluded.class, run(args, ReviewStarter.LOCAL).run());

        assertEquals(AnalysisExcludeCategory.NO_ANALYZABLE_DIFF, excluded.getExclusion().getCategory());
        assertEquals(List.of("README.md"), paths(excluded.getExclusion()));
        assertEquals(0, build.compiled);
    }
    /** a pipeline told not to tolerate a broken build fails on it, before any review, and halts nothing */
    @Test
    void aBrokenBuildTheRunMayNotTolerateIsDeferred() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { void broken( }"));
        args.setSkipOnBuildFailure(false);
        build.compile = () -> authorsFailure();

        CommitOutcome.Deferred deferred = assertInstanceOf(CommitOutcome.Deferred.class, run(args, this::noReview).run());

        assertInstanceOf(CommitBuildFailedException.class, deferred.getCause());
        assertEquals(0, reviewsStarted.get());
        assertEquals(List.of(), server.halts);
        assertTrue(server.exclusions.isEmpty());
    }
    @Test
    void aBrokenBuildNobodyReviewedIsExcludedForItWithItsFiles() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { void broken( }"));
        args.setReviewEnabled(false);
        build.compile = () -> authorsFailure();

        CommitOutcome.Excluded excluded = assertInstanceOf(CommitOutcome.Excluded.class, run(args, ReviewStarter.LOCAL).run());

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, excluded.getExclusion().getCategory());
        assertEquals(BUILD_DETAIL, excluded.getExclusion().getDetail());
        assertEquals(List.of(compileError()), excluded.getExclusion().getCompileErrors(), "a later commit's build is compared with these");
        assertTrue(excluded.getExclusion().getChangesCompiled());
        assertEquals(List.of("src/main/java/a/A.java"), paths(excluded.getExclusion()));
    }
    /** a build that cannot run on the environment costs no review, and is analysed again once the environment is fixed */
    @Test
    void anEnvironmentsFailureStartsNoReview() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        build.compile = () -> new BuildVerdict.Failed("dependency resolution failed", AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, "could not resolve a:b:1", false, CompileFailure.none());

        CommitOutcome.Excluded excluded = assertInstanceOf(CommitOutcome.Excluded.class, run(args, this::noReview).run());

        assertEquals(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE, excluded.getExclusion().getCategory());
        assertEquals(0, reviewsStarted.get());
    }
    /** an operator's re-inclusion of a build failure survives a re-analysis only under that category */
    @Test
    void aReviewThatFailedOnTheBrokenCommitExcludesItForItsBuild() throws Exception {
        CommitOutcome outcome = brokenCommitReviewed(new ReviewVerdict.CommitFailure(new IOException("the coordinator started no reviewer")));

        CommitOutcome.Excluded excluded = assertInstanceOf(CommitOutcome.Excluded.class, outcome);
        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, excluded.getExclusion().getCategory());
        assertEquals(List.of(), server.halts);
    }
    /** the halt banner shows the review's own failure, with the provider's failed answers whole */
    @Test
    void aReviewTheProviderFailedHaltsTheProjectWithItsAnswers() throws Exception {
        CommitOutcome outcome = brokenCommitReviewed(
                new ReviewVerdict.ProviderFailure(new IOException("session ses_1 was cut off before it called codiqo_submit_answer, so it gave no answer"), PROVIDER_SUMMARY));

        assertInstanceOf(CommitOutcome.Halted.class, outcome);
        assertEquals("local review failed: session ses_1 was cut off before it called codiqo_submit_answer, so it gave no answer; " + PROVIDER_SUMMARY, haltReason());
        assertTrue(server.exclusions.isEmpty(), "a review the provider broke is no judgement of the commit");
    }
    /**
     * A review that failed on Codiqo's side halts with its own reason, the provider's failed answers in it when there
     * were some: halted for the exception it was thrown as, the banner named only its root cause.
     */
    @Test
    void aReviewThatFailedOnCodiqosSideHaltsTheProjectWithTheReviewsReason() throws Exception {
        CommitOutcome outcome = brokenCommitReviewed(ReviewVerdict.unexpected(new IOException("GET /api/session/ses_1/message failed with 500"), Optional.of(PROVIDER_SUMMARY)));

        assertInstanceOf(CommitOutcome.Halted.class, outcome);
        assertEquals("local review failed: GET /api/session/ses_1/message failed with 500; " + PROVIDER_SUMMARY, haltReason());
    }
    /** a broken commit its review judged is submitted as a degraded commit, with the review's trace beside it */
    @Test
    void aBrokenCommitItsReviewJudgedIsSubmittedAsDegraded() throws Exception {
        CommitOutcome outcome = brokenCommitReviewed(succeeded());

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        assertEquals(1, server.submissions.size());
        AnalysisSubmissionModel submitted = server.submissions.iterator().next();
        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, submitted.getBuildFailure().getCategory());
        assertEquals(List.of(compileError()), submitted.getBuildFailure().getCompileErrors(), "the server compares them with an earlier commit's");
        assertTrue(submitted.getBuildFailure().getChangesCompiled(), "and may hold the commit, whose changes compiled");
        assertTrue(Objects.nonNull(submitted.getLocalReview()), "scored from the review's judgment");
        assertTrue(server.traces.iterator().next().isPresent(), "with the review's trace");
        assertTrue(server.exclusions.isEmpty());
    }
    /** a failure whose message fills the halt's reason on its own still leaves room for the provider's answers */
    @Test
    void aLongFailureOnCodiqosSideKeepsTheProvidersAnswersInTheHalt() throws Exception {
        String wordy = "opencode answered 500: " + "x".repeat(2100);

        brokenCommitReviewed(ReviewVerdict.unexpected(new IOException(wordy), Optional.of(PROVIDER_SUMMARY)));

        assertTrue(haltReason().length() <= HALT_REASON_LIMIT, "the server refuses a longer reason, and ProjectHalts would cut its end off");
        assertTrue(haltReason().endsWith("; " + PROVIDER_SUMMARY), haltReason());
    }
    /** a review that failed while the run was being stopped halts nothing: someone stopped the run */
    @Test
    void aReviewThatFailedAsTheRunWasStoppedHaltsNothing() throws Exception {
        CommitOutcome outcome = brokenCommitReviewed(new ReviewVerdict.ProviderFailure(new IOException("stream cut", new InterruptedException()), PROVIDER_SUMMARY));

        assertInstanceOf(CommitOutcome.Deferred.class, outcome);
        assertEquals(List.of(), server.halts);
    }
    /** a build that ran out of time is the environment's, never the author's broken build a review would score */
    @Test
    void aBuildThatTimedOutStartsNoReview() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        build.compile = () -> new BuildVerdict.Failed("build failed", AnalysisExcludeCategory.BUILD_FAILURE, "build timed out", true, CompileFailure.none());

        CommitOutcome.Excluded excluded = assertInstanceOf(CommitOutcome.Excluded.class, run(args, this::noReview).run());

        assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, excluded.getExclusion().getCategory());
        assertEquals(0, reviewsStarted.get());
    }
    /** a revert is never scored, and the work it reverted stops counting */
    @Test
    void aRevertIsExcludedWithTheCommitItReverts() throws Exception {
        RevCommit reverted = commit("src/main/java/a/A.java", "class A { int a; }");
        RevCommit revert = revertOf(reverted);

        assertInstanceOf(CommitOutcome.Excluded.class, revertReviewed(args(revert)));

        assertEquals(AnalysisExcludeCategory.REVERT_COMMIT, server.exclusions.get(revert.getName()).getCategory());
        assertEquals(List.of("src/main/java/a/A.java"), paths(server.exclusions.get(revert.getName())), "the revert's own files go with it");
        assertEquals(AnalysisExcludeCategory.REVERTED, server.exclusions.get(reverted.getName()).getCategory());
        assertTrue(server.submissions.isEmpty());
    }
    @Test
    void aRevertLeavesTheCommitItRevertsCountingWhenTheRunKeepsReverted() throws Exception {
        RevCommit reverted = commit("src/main/java/a/A.java", "class A { int a; }");
        RunArgs args = args(revertOf(reverted));
        args.setExcludeRevertedCommits(false);

        revertReviewed(args);

        assertEquals(List.of(args.getCommitId()), List.copyOf(server.exclusions.keySet()));
    }
    /** a reverted commit older than the project's index is unknown to the server, which fails no run */
    @Test
    void aRevertOfACommitTheServerNeverIndexedIsExcludedAllTheSame() throws Exception {
        RevCommit reverted = commit("src/main/java/a/A.java", "class A { int a; }");
        RevCommit revert = revertOf(reverted);
        server.unknown.add(reverted.getName());

        assertInstanceOf(CommitOutcome.Excluded.class, revertReviewed(args(revert)));
        assertEquals(List.of(revert.getName()), List.copyOf(server.exclusions.keySet()));
    }
    @Test
    void aStoppedReviewHaltsNothing() throws Exception {
        CommitOutcome outcome = brokenCommitReviewed(new ReviewVerdict.Stopped(new InterruptedException()));

        assertInstanceOf(CommitOutcome.Deferred.class, outcome);
        assertEquals(List.of(), server.halts);
        assertTrue(server.exclusions.isEmpty());
    }
    /** a failure on Codiqo's side, such as a compiler that crashed, halts the project rather than excluding the commit */
    @Test
    void aFailureOnCodiqosSideHaltsTheProject() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        build.compile = () -> {
            throw new IOException("An exception has occurred in the compiler");
        };

        CommitOutcome.Halted halted = assertInstanceOf(CommitOutcome.Halted.class, run(args, this::noReview).run());

        assertTrue(halted.isRecorded());
        assertEquals("IOException: An exception has occurred in the compiler", haltReason());
    }
    /** the download host heals on its own: halting on it would hold the project until an administrator resumed it */
    @Test
    void aToolThatCouldNotBeDownloadedHaltsNothing() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        build.compile = () -> {
            throw new DownloadFailedException("download.eclipse.org answered 503");
        };

        assertInstanceOf(CommitOutcome.Deferred.class, run(args, this::noReview).run());
        assertEquals(List.of(), server.halts);
    }
    /**
     * The language server is downloaded before the review is paid for, imports the work tree beside the review while
     * the tests run, and is loaded again for the full analysis once they passed; it is closed after the commit's
     * outcome.
     */
    @Test
    void aCommitWhoseBuildAndTestsPassedIsAnalysedInFullAndSubmitted() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));

        CommitOutcome outcome = run(args, reviewed(succeeded())).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        assertEquals(List.of("compile", "download", "review", "modules", "ready", "import", "give back", "test", "projects", "ready", "load", "give back",
                "index", "identify", "capture", "close class graph", "close languages", "close downloads"), steps);
        AnalysisSubmissionModel submitted = submission();
        assertEquals(List.of("src/main/java/a/A.java"), submitted.getFiles().stream().map(FileChangeModel::getPath).toList());
        assertTrue(StringUtils.isNotBlank(submitted.getFiles().iterator().next().getDiff()), "the file's diff goes with it");
        assertTrue(Objects.nonNull(submitted.getScoringConfig()), "assembled in full");
        assertTrue(Objects.nonNull(submitted.getLocalReview()), "with the review's judgment");
        assertTrue(Objects.isNull(submitted.getBuildFailure()), "a commit that built is no degraded commit");
    }
    /**
     * Modules that could not be read are reported only once the tests ran: a test run that failed scored the commit as
     * its author's broken build before the modules were read ahead of it, and still does.
     */
    @Test
    void modulesThatCouldNotBeReadScoreTheCommitAsDegradedOnceItsTestsRan() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        build.modules = () -> new BuildVerdict.Failed("module models could not be built", AnalysisExcludeCategory.BUILD_FAILURE, "unresolvable parent POM", false, CompileFailure.none());

        CommitOutcome outcome = run(args, reviewed(succeeded())).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        assertEquals("module models could not be built", submission().getBuildFailure().getReason());
        assertTrue(steps.contains("test"), "the tests ran first");
        assertFalse(steps.contains("import"), "the language server imports nothing whose modules could not be read");
        assertFalse(steps.contains("load"), "and the commit is not analysed in full");
    }
    /** a failed import costs the review its navigation, and fails the run as that import would have once the tests pass */
    @Test
    void anImportThatFailedFailsTheRunOnceTheTestsPassed() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        IllegalStateException failure = new IllegalStateException("m2e could not import module app");
        languages.failImport(failure);

        CommitOutcome.Halted halted = assertInstanceOf(CommitOutcome.Halted.class, run(args, reviewed(succeeded())).run());

        assertSame(failure, halted.getCause());
        assertEquals("IllegalStateException: m2e could not import module app", haltReason());
        assertTrue(steps.indexOf("test") > steps.indexOf("import"), "held until the tests passed");
        assertFalse(steps.contains("load"));
        assertTrue(server.submissions.isEmpty());
    }
    /** a commit whose tests then fail is scored as degraded, as it was when the analysis imported only after the tests */
    @Test
    void anImportThatFailedLeavesACommitWhoseTestsFailedDegraded() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        languages.failImport(new IllegalStateException("m2e could not import module app"));
        build.test = () -> new BuildVerdict.Failed("tests failed", AnalysisExcludeCategory.BUILD_FAILURE, "ATest.a:12 expected 1", false, CompileFailure.none());

        CommitOutcome outcome = run(args, reviewed(succeeded())).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        assertEquals("tests failed", submission().getBuildFailure().getReason());
        assertEquals(List.of(), server.halts);
    }
    /** the revert gate comes before the review's verdict, which is never joined */
    @Test
    void aRevertAnalysedInFullIsExcludedAsARevert() throws Exception {
        RevCommit reverted = commit("src/main/java/a/A.java", "class A { int a; }");
        RevCommit revert = revertOf(reverted);

        CommitOutcome outcome = run(args(revert), reviewed(new ReviewVerdict.CodiqoFailure(new IOException("the review was not to be joined")))).run();

        assertInstanceOf(CommitOutcome.Excluded.class, outcome, server.halts.toString());
        assertTrue(steps.contains("capture"), "analysed in full");
        assertEquals(AnalysisExcludeCategory.REVERT_COMMIT, server.exclusions.get(revert.getName()).getCategory());
        assertEquals(List.of("src/main/java/a/A.java"), paths(server.exclusions.get(revert.getName())));
        assertEquals(AnalysisExcludeCategory.REVERTED, server.exclusions.get(reverted.getName()).getCategory());
        assertTrue(server.submissions.isEmpty());
    }
    /** a run where most tests failed is scored all the same, and the server holds the score until someone accepts it */
    @Test
    void aTestRunThatReachedTheHoldThresholdIsHeldInTheSubmission() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        args.setReviewEnabled(false);
        TestRun tests = TestRun.builder().tests(20).failures(15).errors(0).skipped(0).testTime(Duration.ofSeconds(3)).build();
        build.test = () -> BuildVerdict.tested(tests, Optional.of(Duration.ofMinutes(2)));

        CommitOutcome outcome = run(args, this::noReview).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        TestRunModel testRun = submission().getTestRun();
        assertEquals(TestRuns.heldReason(tests, args.getTestFailureHoldShare(), args.getTestFailureHoldMinTests()).orElseThrow(), testRun.getHeldReason());
        assertEquals(List.of(20, 15), List.of(testRun.getTests(), testRun.getFailures()));
        assertEquals(Duration.ofMinutes(2).toMillis(), testRun.getTestPhaseMs());
        assertFalse(steps.contains("import"), "a run without a review imports only when the analysis loads");
    }
    /** the review is joined with the build's test run, so its digest says how the tests of a scored commit ended */
    @Test
    void theTestRunReachesTheReviewsDigest() throws Exception {
        TestRun tests = TestRun.builder().tests(20).failures(1).errors(0).failedCases(1).skipped(2).testTime(Duration.ofSeconds(3)).build();
        build.test = () -> BuildVerdict.tested(tests, Optional.of(Duration.ofMinutes(2)));

        CommitOutcome outcome = run(args(commit("src/main/java/a/A.java", "class A { int a; }")), reviewed(succeeded())).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        String reasoning = submission().getLocalReview().getReasoning();
        assertTrue(reasoning.endsWith("**Tests run by the build**: 18 run, 1 failed, 2 skipped"), reasoning);
    }
    /** the digest never leaves a project that hides its source, so nothing about its tests is asked of the review */
    @Test
    void aHiddenSourceProjectsTestRunStaysOutOfTheReview() throws Exception {
        server.hidesSource = true;
        TestRun tests = TestRun.builder().tests(20).failures(1).errors(0).skipped(2).testTime(Duration.ofSeconds(3)).build();
        build.test = () -> BuildVerdict.tested(tests, Optional.of(Duration.ofMinutes(2)));

        CommitOutcome outcome = run(args(commit("src/main/java/a/A.java", "class A { int a; }")), reviewed(succeeded())).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        assertFalse(submission().getLocalReview().getReasoning().contains("Tests run by the build"));
        assertEquals(20, submission().getTestRun().getTests(), "the counts are still submitted");
    }
    /**
     * The test run prints Error Prone's warnings again only for the modules it recompiles, so the analysis reads the
     * findings of both runs, the compile run's first and each finding once.
     */
    @Test
    void theCompilerFindingsOfEveryRunThatPassedReachTheFullAnalysis() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        args.setReviewEnabled(false);
        build.compile = () -> BuildVerdict.passed(Optional.of(Duration.ofMinutes(1)), List.of(finding(1), finding(2)));
        build.test = () -> BuildVerdict.passed(Optional.of(Duration.ofMinutes(2)), List.of(finding(2), finding(3)));

        CommitOutcome outcome = run(args, this::noReview).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        assertTrue(steps.contains("capture"), "analysed in full");
        assertEquals(List.of(List.of(finding(1), finding(2), finding(3))), build.compilerFindings);
    }
    /** a commit whose tests failed is scored as degraded, with the findings of the compile run that passed on its units */
    @Test
    void aCommitWhoseTestsFailedKeepsTheCompileRunsFindings() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "package a;\n\nclass A {\n    int a() {\n        return 1;\n    }\n}\n"));
        build.compile = () -> BuildVerdict.passed(Optional.of(Duration.ofMinutes(1)), List.of(finding(5)));
        build.test = () -> new BuildVerdict.Failed("tests failed", AnalysisExcludeCategory.BUILD_FAILURE, "ATest.a:12 expected 1", false, CompileFailure.none());
        build.sourceOnlyModules = () -> ModuleSet.ofWorkTree(wholeWorkTree(), List.of());

        CommitOutcome outcome = run(args, reviewed(succeeded())).run();

        assertInstanceOf(CommitOutcome.Submitted.class, outcome, server.halts.toString());
        assertEquals("tests failed", submission().getBuildFailure().getReason());
        List<DiagnosticModel> sent = submission().getFiles().iterator().next().getCodeUnits().stream()
                .flatMap(unit -> unit.getDiagnostics().stream())
                .filter(diagnostic -> diagnostic.getTool() == DiagnosticModel.ToolEnum.ERRORPRONE)
                .toList();
        assertEquals(List.of(finding(5).getMessage()), sent.stream().map(DiagnosticModel::getMessage).toList());
    }
    /** the gate after the delta reads the languages the run loaded, and the excluded commit keeps its diff */
    @Test
    void anExclusionFoundAfterTheDeltaIsRecordedWithItsDiff() throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { int a; }"));
        args.setReviewEnabled(false);
        languages = new ScriptedLanguages(steps, List.of());

        CommitOutcome.Excluded excluded = assertInstanceOf(CommitOutcome.Excluded.class, run(args, this::noReview).run());

        assertEquals(AnalysisExcludeCategory.NO_ANALYZABLE_DIFF, excluded.getExclusion().getCategory());
        assertEquals(List.of("src/main/java/a/A.java"), paths(excluded.getExclusion()));
        assertTrue(StringUtils.isNotBlank(excluded.getExclusion().getFiles().iterator().next().getDiff()));
        assertEquals(List.of(args.getCommitId()), List.copyOf(server.exclusions.keySet()));
        assertFalse(steps.contains("index"));
        assertTrue(server.submissions.isEmpty());
    }
    /** a build the author broke, reviewed, and scored from the review's assessment: what the review's verdict does to it */
    private CommitOutcome brokenCommitReviewed(ReviewVerdict verdict) throws Exception {
        RunArgs args = args(commit("src/main/java/a/A.java", "class A { void broken( }"));
        build.compile = () -> authorsFailure();

        return run(args, reviewed(verdict)).run();
    }
    /** a revert whose build broke, as a review would score it: the revert gate comes before the review's verdict */
    private CommitOutcome revertReviewed(RunArgs args) {
        build.compile = () -> authorsFailure();
        return run(args, reviewed(new ReviewVerdict.CodiqoFailure(new IOException("the review was not to be joined")))).run();
    }
    /** a review that ends with the verdict, counted when it starts */
    private ReviewStarter reviewed(ReviewVerdict verdict) {
        return (_, _, _, logFactory) -> {
            reviewsStarted.incrementAndGet();
            steps.add("review");
            return LocalReviewRun.of(BackgroundReview.start(() -> verdict), List.of(), logFactory);
        };
    }
    private RevCommit revertOf(RevCommit reverted) throws Exception {
        Path file = git.getRepository().getWorkTree().toPath().resolve("src/main/java/a/A.java");
        Files.writeString(file, "class A {}", StandardCharsets.UTF_8);
        git.add().addFilepattern("src/main/java/a/A.java").call();
        return git.commit()
                .setMessage("Revert \"change\"\n\nThis reverts commit " + reverted.getName() + ".")
                .setAuthor(AUTHOR)
                .setCommitter(AUTHOR)
                .setSign(false)
                .call();
    }
    private LocalReviewRun noReview(RunArgs args, CodiqoServer codiqo, Optional<CodeNavigation> navigation, LogFactory logFactory) {
        reviewsStarted.incrementAndGet();
        throw new IllegalStateException("no review was to start");
    }
    private CommitRun run(RunArgs args, ReviewStarter reviews) {
        return new CommitRun(args, server, build, new AnalysedProject("com.example:app", "app", new ClientInfoModel()),
                new OutputSerializer(true, LOGS.getLogger(OutputSerializer.class)), reviews, this::languages, LOGS);
    }
    /** the scripted language processors, with a download that never reaches the network */
    private LanguageStarter.Languages languages(RunArgs args, LogFactory logFactory) {
        return new LanguageStarter.Languages() {
            @Override
            public LanguageProcessors processors() {
                return languages;
            }
            @Override
            public void download() {
                steps.add("download");
            }
            @Override
            public void close() {
                steps.add("close downloads");
            }
        };
    }
    private AnalysisSubmissionModel submission() {
        assertEquals(1, server.submissions.size());
        return server.submissions.iterator().next();
    }
    private RunArgs args(RevCommit commit) {
        RunArgs toReturn = new RunArgs();
        toReturn.setGit(git.getRepository());
        toReturn.setCommitId(commit.getName());
        toReturn.setOutputDirectory(tempDir.resolve("output").toFile());
        toReturn.setReviewTraceDirectory(tempDir.resolve("output").toFile());
        return toReturn;
    }
    private String haltReason() {
        assertEquals(1, server.halts.size());
        Pair<String, String> halt = server.halts.iterator().next();
        return halt.getRight();
    }
    private RevCommit commit(String path, String content) throws Exception {
        Path file = git.getRepository().getWorkTree().toPath().resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        git.add().addFilepattern(path).call();
        return git.commit().setMessage("change " + path).setAuthor(AUTHOR).setCommitter(AUTHOR).setSign(false).call();
    }
    private static BuildVerdict authorsFailure() {
        return new BuildVerdict.Failed("build failed", AnalysisExcludeCategory.BUILD_FAILURE, BUILD_DETAIL, false, new CompileFailure(List.of(compileError()), true));
    }
    private static CompilerFinding finding(int line) {
        return new CompilerFinding("errorprone", "FormatString", "src/main/java/a/A.java", line, "extra format arguments: used 0, provided 2");
    }
    /** one module that owns every file of the work tree, as both build tools' source-only index has */
    private JvmProjectSpec wholeWorkTree() {
        JvmProjectSpec toReturn = mock(JvmProjectSpec.class);
        when(toReturn.getId()).thenReturn("com.example:app");
        when(toReturn.getName()).thenReturn("app");
        when(toReturn.getBaseDirectory()).thenReturn(git.getRepository().getWorkTree());
        when(toReturn.contains(any())).thenReturn(true);
        return toReturn;
    }
    private static CompileErrorModel compileError() {
        return new CompileErrorModel().path("src/main/java/a/A.java").line(1).column(10).message("cannot find symbol");
    }
    private static ReviewVerdict succeeded() {
        LocalReviewModels.Task area = new LocalReviewModels.Task();
        area.setPaths(List.of("src/main/java/a/A.java"));
        LocalReview review = new LocalReview("1a2b3c4d", new LlmScoringResponse.Bugs(), List.of(), Duration.ofSeconds(1), COORDINATOR_ANSWER, new LlmScoringResponse(), 1, List.of(), List.of(),
                List.of(area));
        return new ReviewVerdict.Succeeded(new LocalReviewer.ReviewOutcome(review, Optional.empty(), Optional.empty(), Optional.empty()));
    }
    private static List<String> paths(AnalysisExcludeModel exclusion) {
        return exclusion.getFiles().stream().map(FileChangeModel::getPath).toList();
    }

    /**
     * Answers each step with what the test scripted, and records it. Unless a test scripts one, it gives no source-only
     * project, as a build that cannot set one up would not, so a build-failed commit is scored from its diff.
     */
    private static final class ScriptedBuild implements CommitBuild {
        private final List<String> steps;
        private Callable<BuildVerdict> compile = () -> BuildVerdict.passed(Optional.empty());
        private Callable<BuildVerdict> modules = () -> BuildVerdict.passed(Optional.empty());
        private Callable<BuildVerdict> test = () -> BuildVerdict.passed(Optional.empty());
        private Callable<ModuleSet> sourceOnlyModules = () -> {
            throw new IOException("this build sets up no source-only project");
        };
        private int compiled;
        /** the compiler findings of each fully analysed commit's submission context */
        private final List<List<CompilerFinding>> compilerFindings = Lists.newArrayList();

        private ScriptedBuild(List<String> steps) {
            this.steps = steps;
        }
        @Override
        public AutoCloseable checkout() {
            return () -> { };
        }
        @Override
        public BuildVerdict compile() throws Exception {
            compiled++;
            steps.add("compile");
            return compile.call();
        }
        @Override
        public BuildVerdict modules() throws Exception {
            steps.add("modules");
            return modules.call();
        }
        @Override
        public AutoCloseable importable() {
            steps.add("ready");
            return () -> steps.add("give back");
        }
        @Override
        public BuildVerdict test() throws Exception {
            steps.add("test");
            return test.call();
        }
        /** the commit's modules: none of its files has one, and nothing reads the class graph but its close */
        @Override
        public ModuleSet projects() throws Exception {
            steps.add("projects");
            ClassGraphSpec classGraph = mock(ClassGraphSpec.class);
            doAnswer(_ -> steps.add("close class graph")).when(classGraph).close();
            return new ModuleSet(List.of(), List.of(), classGraph);
        }
        @Override
        public ModuleSet sourceOnlyModules() throws Exception {
            return sourceOnlyModules.call();
        }
        @Override
        public ModuleDependencies dependencies() {
            return _ -> List.of();
        }
        @Override
        public void printSummary(SubmissionContext ctx) {
            compilerFindings.add(ctx.getCompilerFindings());
        }
    }

    private static final class NoopLog implements Log {
        @Override
        public boolean isLoggable(Level level) {
            return false;
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
        }
        @Override
        public void log(Level level, String message, Object... formatArgs) {
        }
        @Override
        public int numErrors() {
            return 0;
        }
    }
}
