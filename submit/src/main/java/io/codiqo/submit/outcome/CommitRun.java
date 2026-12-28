package io.codiqo.submit.outcome;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.time.StopWatch;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.testing.TestRun;
import io.codiqo.api.testing.TestRuns;
import io.codiqo.client.ApiException;
import io.codiqo.client.model.AnalysisAcceptedModel;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.AnalysisExcludeModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.client.model.HotspotSnapshotModel;
import io.codiqo.client.model.TestRunModel;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.core.JGitDeltaAnalyzer;
import io.codiqo.llm.review.ReviewTrace;
import io.codiqo.llm.review.ReviewVerdict;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.CommitBuildFailedException;
import io.codiqo.submit.CommitExclusions;
import io.codiqo.submit.CommitExclusions.Exclusion;
import io.codiqo.submit.FullAnalysis;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.ProjectHaltedException;
import io.codiqo.submit.ProjectHalts;
import io.codiqo.submit.SubmissionAssembly;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.hotspots.HotspotSnapshots;
import io.codiqo.submit.review.LocalReviewRun;
import io.codiqo.submit.review.PendingNavigation;
import io.codiqo.util.Interrupts;
import io.codiqo.util.JGit;
import io.codiqo.util.MemoryReport;
import io.codiqo.util.ProgressStage;
import io.netty.handler.codec.http.HttpResponseStatus;

/**
 * One commit's run, from the commit as its build tool hands it over to its commit outcome. Maven and Gradle analyse a
 * commit by these rules, so a commit cannot end one way on one build tool and another way on the other: what differs
 * between them, how the commit is checked out and built and what its projects are, sits behind {@link CommitBuild}, and
 * every call to Codiqo behind {@link CodiqoServer}.
 *
 * <p>{@link #admit} decides from git alone, before the commit is checked out or built. {@link #run} checks the commit out
 * ({@link CommitBuild#checkout}) and takes it to its outcome, and halts the project on a failure on Codiqo's or the model
 * provider's side: such a run submits nothing, so the next scheduled run would analyse the same commit and pay for its
 * review again, every hour.
 */
public final class CommitRun {
    private static final Map<FullAnalysis.Step, String> MEMORY_CHECKPOINTS = Map.of(
            FullAnalysis.Step.INDEXED, "after index",
            FullAnalysis.Step.CAPTURED, "after coverage capture");

    private final RunArgs args;
    private final CodiqoServer server;
    private final CommitBuild build;
    private final AnalysedProject project;
    private final OutputSerializer output;
    private final ReviewStarter reviews;
    private final LanguageStarter languages;
    private final LogFactory logFactory;
    private final Log log;
    /**
     * The server accepted the commit's submission. A failure after it has scored the commit, so it halts nothing: a halt
     * resumed with "skip" would otherwise exclude a commit that was already scored.
     */
    private boolean submitted;
    /**
     * The halt this run recorded, which stays the commit's outcome: a failure closing the language servers or the review
     * after it is attached to the halt's cause rather than halting the project a second time over that failure.
     */
    private Optional<CommitOutcome.Halted> halted = Optional.empty();
    /** started once the commit is checked out, for the test-run record's time of the whole analysis */
    private final StopWatch analysisClock = new StopWatch();
    /**
     * The compiler findings of every run of the commit's build that passed, compile run first. A test run prints Error
     * Prone's warnings again only for the modules it recompiles, so its findings add to the compile run's rather than
     * replace them. Every submission built after a run passed carries them, a degraded one after a failed test run too.
     */
    private final Set<CompilerFinding> compilerFindings = Sets.newLinkedHashSet();

    /** @param output where the analysis is written before it is sent, so a submission the server refuses can be read */
    public CommitRun(
            RunArgs args,
            CodiqoServer server,
            CommitBuild build,
            AnalysedProject project,
            OutputSerializer output,
            ReviewStarter reviews,
            LanguageStarter languages,
            LogFactory logFactory) {
        this.args = Objects.requireNonNull(args);
        this.server = Objects.requireNonNull(server);
        this.build = Objects.requireNonNull(build);
        this.project = Objects.requireNonNull(project);
        this.output = Objects.requireNonNull(output);
        this.reviews = Objects.requireNonNull(reviews);
        this.languages = Objects.requireNonNull(languages);
        this.logFactory = Objects.requireNonNull(logFactory);
        this.log = logFactory.getLogger(CommitRun.class);
    }
    /**
     * The gates that need only git and the run's rules (merges, the author and include rules): the commit's outcome
     * when one of them excludes it, before anything is checked out, built or paid for. A project an administrator halted
     * throws {@link ProjectHaltedException} here, before any review starts, and the run fails without halting it again.
     */
    public Optional<CommitOutcome> admit() throws Exception {
        Optional<Exclusion> excluded = CommitExclusions.beforeAnalysis(args, server.indexedCommits());
        if (excluded.isPresent()) {
            return Optional.of(excluded(exclusion(excluded.get(), List.of())));
        }
        server.requireRunning();
        return Optional.empty();
    }
    /** the commit, checked out, to its outcome: a failure is the outcome's, never thrown */
    public CommitOutcome run() {
        try (AutoCloseable _ = build.checkout()) {
            return analyse();
        } catch (Exception err) {
            if (halted.isPresent()) {
                log.warn("commit %s: %s after the project was halted", args.getCommitId(), ExceptionUtils.getRootCauseMessage(err));
                halted.get().getCause().addSuppressed(err);
                return halted.get();
            }
            if (BooleanUtils.or(new boolean[] { ProjectHalts.haltsNothing(err), submitted })) {
                return new CommitOutcome.Deferred(err);
            }
            return halt(ProjectHalts.reasonOf(err), err);
        }
    }
    /**
     * The best-effort source index over the work tree of a commit whose build failed, falling back to the raw diff when
     * it cannot be read. PMD parsing a tree whose build just failed is exactly where an I/O failure is expected: without
     * the fallback the commit is never reported, and it is offered as missing on every later run.
     */
    @VisibleForTesting
    public SubmissionContext degradedSubmission(BuildVerdict.Failed failed) throws Exception {
        try {
            return sourceOnlySubmission(failed, build.sourceOnlyModules());
        } catch (IOException err) {
            log.warn("commit %s: source-only degraded index failed (%s) — falling back to diff-only scoring", args.getCommitId(), ExceptionUtils.getRootCauseMessage(err));
            return diffOnlySubmission(failed, err);
        }
    }
    private CommitOutcome analyse() throws Exception {
        analysisClock.start();

        /**
         * A commit that changes nothing analysable is excluded from git alone, before it is built: on a tree whose build
         * is broken it is NO_ANALYZABLE_DIFF, never BUILD_FAILURE, and it never fails a run told not to tolerate a broken
         * build.
         */
        Optional<Exclusion> nothingToAnalyse = CommitExclusions.beforeBuild(args.getGit(), args.getCommitId(), DefaultLanguageProcessors.supportedExtensions(args));
        if (nothingToAnalyse.isPresent()) {
            ModuleSet unbuilt = ModuleSet.of();
            return excludedWithDiff(unbuilt, new JGitDeltaAnalyzer(logFactory, args, unbuilt).analyze(), nothingToAnalyse.get());
        }

        /**
         * A failed build leaves no trustworthy class output, so the full analysis cannot run: the commit is scored from
         * its source and its review, or excluded for its build. A compile the author broke is reviewed, since that review
         * is what scores it; one that failed on the environment starts none, so a build that cannot run costs no review.
         */
        BuildVerdict compiled = build.compile();
        if (compiled instanceof BuildVerdict.Failed failed) {
            if (args.isSkipOnBuildFailure()) {
                Optional<LocalReviewRun> review = Optional.empty();
                if (failed.isAuthors()) {
                    review = startReview(Optional.empty());
                }
                try {
                    return degraded(failed, review);
                } finally {
                    close(review);
                }
            }
            throw untolerated(failed);
        }

        /**
         * One language server serves the review and the analysis. It imports the work tree between the compile run and
         * the test run, so the review, which starts beside it, can ask it where code is called and declared while the
         * tests run; the analysis later reuses the import. A commit whose tests pass spends no more time on it than when
         * the analysis imported after the tests, but the server now holds its memory through the test run, beside the
         * build's JVMs, and answers the agents' questions while the tests run. The server is downloaded before the
         * review is paid for.
         */
        try (LanguageStarter.Languages started = languages.start(args, logFactory)) {
            LanguageProcessors registry = started.processors();
            try {
                started.download();
                return analyseCompiled((BuildVerdict.Passed) compiled, registry);
            } finally {
                closeLanguages(registry);
            }
        }
    }
    /** a commit that compiled: its review, its tests and its full analysis, with the one language server they share */
    private CommitOutcome analyseCompiled(BuildVerdict.Passed compiled, LanguageProcessors registry) throws Exception {
        compilerFindings.addAll(compiled.getCompilerFindings());
        PendingNavigation navigation = new PendingNavigation(args.navigationImportWait());
        Optional<LocalReviewRun> review = startReview(Optional.of(navigation));
        try {
            /**
             * No skipOnBuildFailure check on the modules or the tests: Maven's test fork raises an untolerated failure
             * itself, as it does for its compile, and a failure of the host building the module models was always
             * degraded or excluded whatever the setting. Refused here, such a commit was deferred and rebuilt, and its
             * review paid for again, on every scheduled run. The navigation is settled before the tests, so the
             * degraded path never waits for a review whose questions wait for an import that never comes. Modules
             * that could not be read are reported only once the tests passed: a test run that failed scored the
             * commit as its author's broken build before the modules were read ahead of it, and still does. A failure
             * on Codiqo's side ahead of the tests, reading the modules or readying the work tree for the import, is held
             * until the tests passed, as a failed import is, for the same reason.
             */
            Optional<Exception> failedAhead = Optional.empty();
            BuildVerdict modules = BuildVerdict.passed(Optional.empty());
            try {
                modules = build.modules();
            } catch (Exception err) {
                failedAhead = Optional.of(held(err));
            }
            if (BooleanUtils.or(new boolean[] { failedAhead.isPresent(), modules instanceof BuildVerdict.Failed })) {
                navigation.notImported("the commit's modules could not be read, so the language server did not import the work tree");
            } else if (review.isPresent()) {
                /** without a review nothing would ask before the analysis, which imports after the tests then */
                failedAhead = importWorkTree(registry, navigation);
            }

            BuildVerdict tested = build.test();
            if (tested instanceof BuildVerdict.Failed failed) {
                return degraded(failed, review);
            }
            if (modules instanceof BuildVerdict.Failed failed) {
                return degraded(failed, review);
            }
            if (failedAhead.isPresent()) {
                throw failedAhead.get();
            }
            BuildVerdict.Passed passed = (BuildVerdict.Passed) tested;
            compilerFindings.addAll(passed.getCompilerFindings());
            return analyseInFull(registry, review, passed.getTestRun(), passed.getTestRun().map(run -> testRun(run, compiled.getTook(), passed.getTook())));
        } finally {
            navigation.notImported("the run ended before the language server imported the work tree");
            close(review);
        }
    }
    /**
     * The import, while the build has the work tree ready for it, and then the review's questions answered from it. A
     * failed import costs the review its navigation and nothing else until the analysis needs the import: a commit whose
     * tests then fail is scored as degraded, as it was when the analysis imported only after a test run that passed,
     * and one whose tests pass fails as that import would have. An interrupt is the run being stopped and goes on at
     * once. Readying the work tree and giving it back are the run's own steps, never the import's: a POM that could not be
     * given back fails the run before the tests build it.
     */
    private Optional<Exception> importWorkTree(LanguageProcessors registry, PendingNavigation navigation) throws Exception {
        log.info(MemoryReport.snapshot("before language server load"));
        AutoCloseable importable;
        try {
            importable = build.importable();
        } catch (Exception err) {
            return notImported(navigation, held(err));
        }

        Optional<Exception> failed = Optional.empty();
        try {
            registry.importWorkTree();
        } catch (Exception err) {
            failed = Optional.of(held(err));
        } finally {
            importable.close();
        }
        if (failed.isPresent()) {
            return notImported(navigation, failed.get());
        }
        log.info(MemoryReport.snapshot("after language server load"));

        Optional<CodeNavigation> imported = registry.navigation();
        if (imported.isPresent()) {
            navigation.imported(imported.get());
        } else {
            navigation.notImported("no language of this commit has a model of its code");
        }
        return Optional.empty();
    }
    /** the review's navigation told why there is none, and the failure that left it without one, held for the run */
    private Optional<Exception> notImported(PendingNavigation navigation, Exception failed) {
        String cause = ExceptionUtils.getRootCauseMessage(failed);
        log.warn("commit %s: the language server could not import the work tree, so the review reads the code without it: %s", args.getCommitId(), cause);
        navigation.notImported("the language server could not import the work tree: " + cause);
        return Optional.of(failed);
    }
    /**
     * The language servers are closed once the commit's outcome is recorded, and a server that cannot shut down, one
     * killed during the test run among them, is logged: it serves nothing more, and its failure would otherwise replace
     * that outcome with a halt.
     */
    private void closeLanguages(LanguageProcessors registry) {
        try {
            registry.close();
        } catch (IOException | RuntimeException err) {
            log.warn("commit %s: the language servers did not shut down: %s", args.getCommitId(), ExceptionUtils.getRootCauseMessage(err));
        }
    }
    private CommitOutcome analyseInFull(LanguageProcessors registry, Optional<LocalReviewRun> review, Optional<TestRun> tests, Optional<TestRunModel> testRun) throws Exception {
        try (ModuleSet modules = build.projects()) {
            /**
             * A capture failure in the full analysis comes after a build that passed: a module whose tests ran produced
             * no coverage data, or the coverage it produced predates the sources. Both are a broken measurement on
             * Codiqo's side, never the author's, so the run halts and is investigated: scored as the author's broken
             * build, a commit whose agent did not attach to eight modules was scored with penalties only.
             */
            FullAnalysis.Result analysed = FullAnalysis.builder()
                    .args(args)
                    .modules(modules)
                    .languages(registry)
                    .logFactory(logFactory)
                    .project(project)
                    /**
                     * The work tree is readied for the language server again while it loads: the import that ran before
                     * the tests saw the relaxed POMs, and m2e configures a module again from its POM when the load
                     * detaches a project, which the POM given back for the tests would break (m2e-core#1790). A run
                     * without a review imports here. The POMs are given back before anything is sent, so the review's
                     * agents, which read the same work tree, see the commit's own POMs while the analysis runs, and a
                     * POM that could not be given back fails the run before an outcome is recorded.
                     */
                    .importable(build::importable)
                    .afterStep(step -> Optional.ofNullable(MEMORY_CHECKPOINTS.get(step)).ifPresent(checkpoint -> log.info(MemoryReport.snapshot(checkpoint))))
                    .dependencies(build.dependencies())
                    .summary(build::printSummary)
                    .testRun(testRun)
                    .compilerFindings(Lists.newArrayList(compilerFindings))
                    .output(output)
                    .build()
                    .run();
            SubmissionContext ctx;
            switch (analysed) {
                case FullAnalysis.Excluded excluded -> {
                    return excludedWithDiff(modules, excluded.getAnalysis(), excluded.getExclusion());
                }
                case FullAnalysis.Analysed submission -> ctx = submission.getContext();
            }

            CommitOutcome toReturn;
            if (ctx.getAnalysis().isRevertCommit()) {
                toReturn = excludedRevert(ctx, CompileFailure.none());
            } else {
                toReturn = judged(review, ctx, tests);
            }
            /** runs once the commit's own outcome is settled, and only a failure of the run's own skips it */
            if (BooleanUtils.or(new boolean[] { toReturn instanceof CommitOutcome.Submitted, toReturn instanceof CommitOutcome.Excluded })) {
                reportHotspots(ctx);
            }
            return toReturn;
        }
    }
    /**
     * Local mode judges a commit with its review, which reads the code through git and needs no build, so a commit whose
     * build the author broke and whose review started is scored by rules, from the review's assessment, as a degraded
     * commit; excluding it would drop a review already paid for. Without a review, or for a failure of the environment,
     * the commit is excluded for its build, with its files and the failure's detail.
     */
    private CommitOutcome degraded(BuildVerdict.Failed failed, Optional<LocalReviewRun> review) throws Exception {
        SubmissionContext ctx = degradedSubmission(failed);

        List<FileChangeModel> files = ctx.getSubmissionModel().getFiles();
        if (BooleanUtils.and(new boolean[] { review.isPresent(), failed.isAuthors(), CollectionUtils.isNotEmpty(files) })) {
            if (ctx.getAnalysis().isRevertCommit()) {
                return excludedRevert(ctx, failed.getCompileFailure());
            }
            log.warn("commit %s: build failed — running degraded analysis", args.getCommitId());
            output.accept(ctx);
            return judged(review, ctx, Optional.empty());
        }

        return excluded(new AnalysisExcludeModel()
                .reason(failed.getReason())
                .category(failed.getCategory())
                .detail(failed.getDetail())
                .files(files)
                .projectMetrics(ctx.getSubmissionModel().getProjectMetrics())
                .compileErrors(failed.getCompileFailure().getErrors())
                .changesCompiled(failed.getCompileFailure().isChangesCompiled()));
    }
    /** the review joined into the submission, and the commit submitted unless the review failed */
    private CommitOutcome judged(Optional<LocalReviewRun> review, SubmissionContext ctx, Optional<TestRun> tests) throws Exception {
        if (review.isEmpty()) {
            return submit(ctx);
        }
        /**
         * What the review says of the tests travels only in its digest, which a project that hides its source does not
         * send, so there the failed tests would cost a model turn, and a failure of it the commit's score, for nothing.
         */
        ReviewVerdict verdict = review.get().attachTo(ctx, tests.filter(run -> BooleanUtils.negate(server.hidesSource())));
        if (verdict instanceof ReviewVerdict.Failed failed) {
            return failedReview(failed, ctx);
        }
        return submit(ctx);
    }
    /**
     * What a failed review does to the commit: only a review that failed on the commit excludes it. One that failed on
     * the model provider or on Codiqo's side halts the project under the verdict's reason, the provider's failed answers
     * kept whole at its end; a review that was stopped, or that ended while the run was being stopped, halts nothing.
     */
    private CommitOutcome failedReview(ReviewVerdict.Failed failed, SubmissionContext ctx) throws Exception {
        if (BooleanUtils.or(new boolean[] { failed instanceof ReviewVerdict.Stopped, Interrupts.stopped(failed.getError()) })) {
            return new CommitOutcome.Deferred(failed.getError());
        }
        if (failed instanceof ReviewVerdict.CommitFailure commit) {
            return excluded(LocalReviewRun.exclusion(commit, ctx, log));
        }
        return halt(ProjectHalts.reason(ReviewVerdict.REVIEW_FAILED + failed.getFailure(), failed.getProviderErrors()),
                new IOException(ReviewVerdict.REVIEW_FAILED + failed.getReason(), failed.getError()));
    }
    /**
     * With the review's trace when the commit was reviewed: the review wrote it before it was joined. The whole
     * analysis's time is stamped right before the submission is sent, since the review, joined after the assembly, is
     * usually the longest part of the analysis.
     */
    private CommitOutcome submit(SubmissionContext ctx) throws Exception {
        Optional.ofNullable(ctx.getSubmissionModel().getTestRun()).ifPresent(run -> run.setAnalysisMs(analysisClock.getDuration().toMillis()));
        try (ProgressStage stage = ProgressStage.start(args, "submit")) {
            Optional<File> trace = Optional.empty();
            if (Objects.nonNull(ctx.getSubmissionModel().getLocalReview())) {
                trace = Optional.of(ReviewTrace.file(args, args.getCommitId()));
            }
            AnalysisAcceptedModel accepted = server.submit(ctx.getSubmissionModel(), trace);
            submitted = true;
            log.info("accepted analysis id: %s status: %s", accepted.getAnalysisId(), accepted.getStatus());
            stage.succeeded();
            return new CommitOutcome.Submitted(accepted);
        }
    }
    /**
     * The revert itself is excluded unconditionally, and with excludeRevertedCommits the original is retroactively
     * excluded too, so reverted work stops counting. A 404 means the original predates the indexing window; it is logged
     * rather than thrown, so an old revert target does not fail the run. A revert whose build failed keeps its compile
     * errors, which the server compares a child's with.
     */
    private CommitOutcome excludedRevert(SubmissionContext ctx, CompileFailure compileFailure) throws Exception {
        CommitOutcome toReturn = excluded(new AnalysisExcludeModel()
                .reason("revert commit (no LLM scoring performed)")
                .category(AnalysisExcludeCategory.REVERT_COMMIT)
                .files(ctx.getSubmissionModel().getFiles())
                .compileErrors(compileFailure.getErrors())
                .changesCompiled(compileFailure.isChangesCompiled()));

        if (args.isExcludeRevertedCommits()) {
            String revertedSha = ctx.getAnalysis().getRevertedCommitId();
            try {
                exclude(revertedSha, new AnalysisExcludeModel()
                        .reason(String.format("reverted by commit %s", JGit.shortSha(args.getCommitId())))
                        .category(AnalysisExcludeCategory.REVERTED)
                        .files(List.of()));
            } catch (ApiException err) {
                if (err.getCode() == HttpResponseStatus.NOT_FOUND.code()) {
                    log.warn("reverted commit %s not known to backend (outside indexing window?) — skipping its exclusion", revertedSha);
                } else {
                    throw err;
                }
            }
        }
        return toReturn;
    }
    /** the excluded commit still carries the raw git diff, so the server records its per-file changes */
    private CommitOutcome excludedWithDiff(ModuleSet modules, CommitAnalysis analysis, Exclusion exclusion) throws Exception {
        SubmissionContext ctx = context(modules, null, analysis);
        SubmissionAssembly.excluded(ctx);
        return excluded(exclusion(exclusion, ctx.getSubmissionModel().getFiles()));
    }
    private CommitOutcome excluded(AnalysisExcludeModel exclusion) throws Exception {
        exclude(args.getCommitId(), exclusion);
        return new CommitOutcome.Excluded(exclusion);
    }
    private void exclude(String commitSha, AnalysisExcludeModel exclusion) throws Exception {
        log.warn("commit %s skipped: %s", commitSha, exclusion.getReason());
        server.exclude(commitSha, exclusion);
    }
    /**
     * Records the halt and tells the run's watcher to stop the whole run (ProgressStage.abort): every further commit of
     * the run would fail the same way.
     */
    private CommitOutcome halt(String reason, Exception cause) {
        boolean recorded = server.halt(args.getCommitId(), reason, ExceptionUtils.getStackTrace(cause));
        ProgressStage.abort(args, reason, ProjectHalts.traceOf(args, args.getCommitId()));
        halted = Optional.of(new CommitOutcome.Halted(cause, recorded));
        return halted.get();
    }
    /**
     * Only a commit that changes a file the analysis reads is reviewed: the review spends the organization's model
     * budget through the proxy, which a commit the analysis then excludes has no use for.
     */
    private Optional<LocalReviewRun> startReview(Optional<CodeNavigation> navigation) throws Exception {
        boolean analyzable = CommitExclusions.hasAnalyzableFile(JGit.changedFileNames(args.getGit(), args.getCommitId()), DefaultLanguageProcessors.supportedExtensions(args));
        Optional<LocalReviewRun> toReturn = Optional.empty();
        if (BooleanUtils.and(new boolean[] { args.isReviewEnabled(), analyzable })) {
            toReturn = Optional.of(reviews.start(args, server, navigation, logFactory));
            log.info("local review of %s started next to the analysis", args.getCommitId());
        }
        return toReturn;
    }
    /**
     * The commit's test-run record, with how long each build step ran when the build tool timed it. A run where most
     * tests failed is reviewed and scored all the same, and the server holds its score until someone accepts it
     * (TestRuns.heldReason): such a run cannot tell a commit that broke what its tests share from an environment the
     * analysis cannot rebuild, and halting stopped the whole project on one commit's own defect. A run a test JVM ended
     * before its tests finished is held the same way (TestRecords.cutOff): its counts and coverage cover only the tests
     * that completed, and the commit's code cannot be changed to finish them, so excluding it would leave it unscored.
     */
    private TestRunModel testRun(TestRun run, Optional<Duration> compileTook, Optional<Duration> testTook) {
        log.info("test run: %d tests, %d failed, %d errors, %d skipped in %s", run.getTests(), run.getFailures(), run.getErrors(), run.getSkipped(), run.getTestTime());
        TestRunModel toReturn = new TestRunModel()
                .tests(run.getTests())
                .failures(run.getFailures())
                .errors(run.getErrors())
                .skipped(run.getSkipped())
                .testTimeMs(run.getTestTime().toMillis())
                .skippedTests(run.getSkippedTests());

        compileTook.map(Duration::toMillis).ifPresent(toReturn::compilePhaseMs);
        testTook.map(Duration::toMillis).ifPresent(toReturn::testPhaseMs);

        /**
         * A share of 1 or more turns holding off for both reasons: a project whose tests need what CI lacks (a database,
         * Docker) sets it so that its failing tests hold nothing, and such tests can just as well hang in a connect no
         * interrupt ends, which would otherwise hold every commit as cut short.
         */
        Optional<String> cutOff = run.getCutOff();
        if (args.getTestFailureHoldShare() >= 1.0) {
            cutOff.ifPresent(reason -> log.warn("%s; not held, since codiqo.testFailureHoldShare is 1 or more", reason));
            cutOff = Optional.empty();
        }
        cutOff.or(() -> TestRuns.heldReason(run, args.getTestFailureHoldShare(), args.getTestFailureHoldMinTests())).ifPresent(reason -> {
            log.warn("%s: the commit is scored and its score held until someone accepts it", reason);
            toReturn.heldReason(reason);
        });
        return toReturn;
    }
    /**
     * codiqo.skipOnBuildFailure=false asks for a hard error instead of an exclusion: a pipeline that opted out of
     * tolerating build failures does not go green on one. A compile that failed raises it before any review starts. It
     * is the author's failure and halts nothing: halting would hold the commit that fixes it.
     */
    private CommitBuildFailedException untolerated(BuildVerdict.Failed failed) {
        return new CommitBuildFailedException(String.format("commit %s: %s, and codiqo.skipOnBuildFailure is false%n%s",
                args.getCommitId(), failed.getReason(), failed.getDetail()));
    }
    /** a failure costs only the snapshot, the previous one stays, never the analysis */
    private void reportHotspots(SubmissionContext ctx) {
        try {
            Optional<HotspotSnapshotModel> snapshot = HotspotSnapshots.build(ctx, server::fixCommits, log);
            if (snapshot.isPresent()) {
                HotspotSnapshots.write(ctx, snapshot.get(), log);
                server.submitHotspots(snapshot.get());
            }
        } catch (Exception err) {
            log.warn("hotspot snapshot for %s not produced, the previous one stays: %s", args.getCommitId(), err);
        }
    }
    private SubmissionContext sourceOnlySubmission(BuildVerdict.Failed failed, ModuleSet workTree) throws Exception {
        CommitAnalysis analysis = new JGitDeltaAnalyzer(logFactory, args, workTree).analyze();

        SubmissionContext toReturn = DefaultLanguageProcessors.sourceOnlyIndex(args, workTree, analysis, logFactory, index -> {
            SubmissionContext ctx = context(workTree, index, analysis);
            SubmissionAssembly.degraded(ctx, build.dependencies());
            return ctx;
        });
        toReturn.getSubmissionModel().setBuildFailure(SubmissionAssembly.buildFailure(failed.getReason(), failed.getCategory(), failed.getDetail(), failed.getCompileFailure()));
        return toReturn;
    }
    /**
     * Git diff and commit metadata only: no code units, no metrics. The build-failure detail records why the source-only
     * index was given up: a diff-only score is a different scoring regime, and a log line alone would not outlive the
     * log's retention.
     */
    private SubmissionContext diffOnlySubmission(BuildVerdict.Failed failed, IOException fallbackCause) throws Exception {
        /**
         * No module: the whole-work-tree project exists only to give the source-only index an owner for every file, and
         * the diff-only submission indexes nothing, so the project would be sent as a module with no source roots.
         */
        ModuleSet none = ModuleSet.of();
        SubmissionContext toReturn = context(none, null, new JGitDeltaAnalyzer(logFactory, args, none).analyze());

        SubmissionAssembly.diffOnly(toReturn);
        toReturn.getSubmissionModel().setBuildFailure(SubmissionAssembly.buildFailure(
                failed.getReason(), failed.getCategory(), SubmissionAssembly.diffOnlyFallbackDetail(failed.getDetail(), fallbackCause), failed.getCompileFailure()));
        return toReturn;
    }
    private SubmissionContext context(ModuleSet modules, IndexingSummary index, CommitAnalysis analysis) {
        Path workTree = args.getGit().getWorkTree().toPath().normalize();
        return SubmissionContext.create(args, modules, index, analysis, workTree, logFactory, project.getCode(), project.getName(), project.getClientInfo(), Lists.newArrayList(compilerFindings));
    }
    /** a failure on Codiqo's side ahead of the tests, held until they passed; an interrupt is the run being stopped */
    private static Exception held(Exception err) throws Exception {
        if (BooleanUtils.or(new boolean[] { Thread.currentThread().isInterrupted(), ExceptionUtils.indexOfType(err, InterruptedException.class) >= 0 })) {
            throw err;
        }
        return err;
    }
    /** cancels a review still running, whose interrupt makes it stop its OpenCode server and delete the server's home */
    private static void close(Optional<LocalReviewRun> review) throws InterruptedException {
        if (review.isPresent()) {
            review.get().close();
        }
    }
    private static AnalysisExcludeModel exclusion(Exclusion exclusion, List<FileChangeModel> files) {
        return new AnalysisExcludeModel().reason(exclusion.getReason()).category(exclusion.getCategory()).files(files);
    }
}
