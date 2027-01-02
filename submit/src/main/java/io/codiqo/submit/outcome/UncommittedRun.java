package io.codiqo.submit.outcome;

import static java.util.function.Predicate.not;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.function.FailableSupplier;

import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.client.model.AnalysisAcceptedModel;
import io.codiqo.client.model.AnalysisResultModel;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.llm.review.ReviewVerdict;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.CommitExclusions;
import io.codiqo.submit.CommitExclusions.Exclusion;
import io.codiqo.submit.FullAnalysis;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.WorkingTreeCommit;
import io.codiqo.submit.review.LocalReviewRun;
import io.codiqo.util.JGit;
import io.codiqo.util.MemoryReport;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;

/**
 * One run over a developer's uncommitted changes, from the working tree to its score. The changes are analysed and
 * reviewed as a commit object of the working tree ({@link WorkingTreeCommit}), by the steps a commit's run takes, but no
 * rule of {@link CommitRun} on what becomes of a commit applies: nothing is excluded, no project is halted and nothing is
 * scored as degraded, since the developer is there to read the failure and run it again.
 *
 * <p>Whatever can fail cheaply comes before the review, which is paid for as soon as it starts: the developer's
 * identity, a change with nothing to analyse, the modules, the login and the language server's download.
 */
@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public final class UncommittedRun {
    /** short enough that an interactive run feels responsive, long enough not to hammer the API while scoring runs */
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(3);
    private static final Map<FullAnalysis.Step, String> MEMORY_CHECKPOINTS = Map.of(
            FullAnalysis.Step.LOADED, "after language server load",
            FullAnalysis.Step.INDEXED, "after index",
            FullAnalysis.Step.IDENTIFIED, "after identify symbols",
            FullAnalysis.Step.CAPTURED, "after collect capture");

    private final RunArgs args;
    /** empty keeps the run local: no login, no review, and the analysis is only written out */
    private final Optional<CodiqoServer> server;
    private final Duration scoringTimeout;
    /** the modules the build tool built, read only once there is something to analyse, and closed by the run */
    private final FailableSupplier<ModuleSet, Exception> modules;
    private final AnalysedProject project;
    private final ReviewStarter reviews;
    private final LanguageStarter languages;
    private final ModuleDependencies dependencies;
    private final Consumer<SubmissionContext> summary;
    private final OutputSerializer output;
    private final LogFactory logFactory;

    public UncommittedOutcome run() throws Exception {
        requireIdentity();
        /**
         * One commit object of the working tree, which the analysis reads as it reads any commit and the review reads
         * with git, so both judge the same snapshot. Diffed against HEAD by the commit path, a rename is a rename, a
         * re-indent is cosmetic and an untracked file counts only when the run includes untracked files.
         */
        args.setCommitId(WorkingTreeCommit.create(args.getGit(), args.isIncludeUntracked()));

        Optional<String> nothingToAnalyse = nothingToAnalyse();
        if (nothingToAnalyse.isPresent()) {
            return new UncommittedOutcome.NothingToSubmit(nothingToAnalyse.get());
        }
        try (ModuleSet built = modules.get()) {
            if (server.isPresent()) {
                /**
                 * While the developer is at the terminal: a browser login opened by the first call that needs one, on
                 * the review's thread or at the submission, would wait unnoticed.
                 */
                server.get().login();
            }
            return analyse(built);
        }
    }
    private UncommittedOutcome analyse(ModuleSet built) throws Exception {
        Optional<LocalReviewRun> review = Optional.empty();
        try {
            FullAnalysis.Result analysed;
            /** closed before the review is waited for and the changes are sent, so the language servers give their memory back */
            try (LanguageStarter.Languages started = languages.start(args, logFactory); LanguageProcessors registry = started.processors()) {
                started.download();
                review = startReview();
                analysed = analyseInFull(built, registry);
            }
            return settle(analysed, review);
        } finally {
            if (review.isPresent()) {
                review.get().close();
            }
        }
    }
    /** a capture failure is a broken measurement on Codiqo's side, never the developer's, so the run fails with it */
    private FullAnalysis.Result analyseInFull(ModuleSet built, LanguageProcessors registry) throws Exception {
        Log log = logFactory.getLogger(UncommittedRun.class);
        log.info(MemoryReport.snapshot("before language server load"));
        return FullAnalysis.builder()
                .args(args)
                .modules(built)
                .languages(registry)
                .logFactory(logFactory)
                .project(project)
                /**
                 * No branch contains the working tree's commit, which nothing references: the changes are on the branch
                 * checked out, and on none at a detached HEAD, where git names the commit in place of a branch.
                 */
                .checkedOutBranch(Optional.ofNullable(args.getGit().getBranch()).filter(not(JGit::isDetachedHead)))
                .afterStep(step -> Optional.ofNullable(MEMORY_CHECKPOINTS.get(step)).ifPresent(checkpoint -> log.info(MemoryReport.snapshot(checkpoint))))
                .dependencies(dependencies)
                .summary(summary)
                .output(output)
                .build()
                .run();
    }
    private UncommittedOutcome settle(FullAnalysis.Result analysed, Optional<LocalReviewRun> review) throws Exception {
        return switch (analysed) {
            case FullAnalysis.Excluded excluded -> new UncommittedOutcome.NothingToSubmit(excluded.getExclusion().getReason());
            case FullAnalysis.Analysed submission -> judged(submission.getContext(), review);
        };
    }
    private UncommittedOutcome judged(SubmissionContext ctx, Optional<LocalReviewRun> review) throws Exception {
        if (server.isPresent()) {
            if (review.isPresent() && review.get().attachTo(ctx, Optional.empty()) instanceof ReviewVerdict.Failed failed) {
                return new UncommittedOutcome.ReviewFailed(failed);
            }
            AnalysisAcceptedModel accepted = server.get().submitUncommitted(ctx.getSubmissionModel());
            logFactory.getLogger(UncommittedRun.class).info("accepted uncommitted analysis id: %s status: %s", accepted.getAnalysisId(), accepted.getStatus());

            AnalysisResultModel result = server.get().awaitCompletion(accepted.getAnalysisId(), scoringTimeout, POLL_INTERVAL);
            return switch (result.getStatus()) {
                case COMPLETED -> new UncommittedOutcome.Scored(result);
                case FAILED -> new UncommittedOutcome.ScoringFailed(accepted);
                case PENDING, PROCESSING -> new UncommittedOutcome.StillScoring(accepted);
            };
        }
        return new UncommittedOutcome.KeptLocal();
    }
    /**
     * Only a submitted run is reviewed: the review spends the organization's LLM budget through the proxy, which a local
     * run has no reason to.
     */
    private Optional<LocalReviewRun> startReview() throws Exception {
        if (BooleanUtils.and(new boolean[] { server.isPresent(), args.isReviewEnabled() })) {
            LocalReviewRun toReturn = reviews.start(args, server.get(), Optional.empty(), logFactory);
            logFactory.getLogger(UncommittedRun.class).info("local review of the uncommitted changes started next to the analysis");
            return Optional.of(toReturn);
        }
        return Optional.empty();
    }
    /**
     * Why the changes hold nothing to analyse, by the rule that spares such a commit its build. That rule leaves a commit
     * with no changed file to the delta, which can tell a shallow clone's boundary; here HEAD is always present, so no
     * changed file is a clean working tree.
     */
    private Optional<String> nothingToAnalyse() throws Exception {
        if (JGit.changedFileNames(args.getGit(), args.getCommitId()).isEmpty()) {
            return Optional.of("the working tree has no uncommitted changes");
        }
        return CommitExclusions.beforeBuild(args.getGit(), args.getCommitId(), DefaultLanguageProcessors.supportedExtensions(args)).map(Exclusion::getReason);
    }
    /**
     * The server attributes an uncommitted analysis to the developer by the commit's author address, and refuses one it
     * cannot map. A submitted run whose git has no identity at all therefore fails here, before the review is paid
     * for; an address git has that the organization never mapped is still refused by the server, after the review.
     */
    private void requireIdentity() throws Exception {
        if (BooleanUtils.and(new boolean[] { server.isPresent(), BooleanUtils.negate(WorkingTreeCommit.hasIdentity(args.getGit())) })) {
            throw new IllegalStateException("git has no identity to attribute the uncommitted changes to: set user.email to the address "
                    + "Codiqo knows you by (git config user.email), or run with -Dcodiqo.submit=false to keep the analysis local");
        }
    }
}
