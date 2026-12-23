package io.codiqo.llm.review;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Throwables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.ReviewLanguage;
import io.codiqo.api.testing.FailedTest;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.util.JGit;
import io.codiqo.util.ProgressStage;
import lombok.Value;

/**
 * Reviews one commit with OpenCode: a coordinator agent is given only the repository root and the commit id, works out
 * what changed with read-only git, splits the work across parallel reviewer sub-agents and merges their findings.
 *
 * <p>
 * No diff is prepared up front. Letting each reviewer fetch only its own paths with {@code git show <sha> -- <paths>}
 * used 43% fewer tokens on a 270-file commit than handing the agents prepared per-module patch files.
 */
public class LocalReviewer {
    private static final int SHORT_SHA = 8;
    private final RunArgs args;
    private final ReviewEndpoint endpoint;
    private final List<PreviousFinding> previousFindings;
    private final List<ReviewLanguage> languages;
    private final Log log;
    private final ReviewAgents agents;
    /** the language's answers about the code, which the agents get as {@link NavigationTool}s when the review has them */
    private final Optional<CodeNavigation> navigation;
    /**
     * The relay of the review, set once its agents are prompted and read by a caller that stopped waiting for the review
     * ({@link #timedOut}). Until then no agent can have lost an answer, so a review that ran out of time before it was
     * failed on Codiqo's side, never on the commit.
     */
    private final AtomicReference<LlmRelay> promptedRelay = new AtomicReference<>();

    /**
     * A review whose agents read the code through files and git alone. codiqo-backend's test of a review through its
     * LLM proxy builds one, against the engine snapshot that was published last: a change to this signature fails that
     * test's compilation on every backend branch the moment the snapshot is published, before a backend change could
     * follow it.
     */
    public LocalReviewer(RunArgs args, ReviewEndpoint endpoint, String conventionGuidance, ReviewTags tags, List<PreviousFinding> previousFindings, List<ReviewLanguage> languages, Log log) {
        this(args, endpoint, conventionGuidance, tags, previousFindings, languages, Optional.empty(), log);
    }
    public LocalReviewer(
            RunArgs args,
            ReviewEndpoint endpoint,
            String conventionGuidance,
            ReviewTags tags,
            List<PreviousFinding> previousFindings,
            List<ReviewLanguage> languages,
            Optional<CodeNavigation> navigation,
            Log log) {
        this(args, endpoint, previousFindings, languages, navigation, log, new OpenCodeAgents(args, conventionGuidance, tags, navigation.isPresent(), log));
    }
    /**
     * A reviewer whose agents are the given ones, a script that stands in for OpenCode in a test of a whole review. The
     * convention guidance and the project's tags are not taken: only OpenCode's agents are configured with them.
     */
    @VisibleForTesting
    public LocalReviewer(RunArgs args, ReviewEndpoint endpoint, List<PreviousFinding> previousFindings, List<ReviewLanguage> languages, Optional<CodeNavigation> navigation, Log log,
            ReviewAgents agents) {
        this.args = Objects.requireNonNull(args);
        this.navigation = Objects.requireNonNull(navigation);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.previousFindings = List.copyOf(previousFindings);
        this.languages = List.copyOf(languages);
        this.log = Objects.requireNonNull(log);
        this.agents = Objects.requireNonNull(agents);
    }
    public LocalReview review(Path directory, String commit) throws IOException {
        return switch (reviewThenFollowUp(directory, commit, Optional.empty(), Optional.empty(), Optional.empty())) {
            case ReviewVerdict.Succeeded succeeded -> succeeded.getOutcome().getReview();
            case ReviewVerdict.Failed failed -> throw new IOException(ReviewVerdict.REVIEW_FAILED + failed.getReason(), failed.getError());
        };
    }
    /**
     * Reviews the commit, then labels the build's units, triages its findings and finds the cause of its failed tests once
     * the build hands them over. Every
     * failure is settled into the verdict where it happens, so nothing a review can fail with is thrown.
     */
    public ReviewVerdict reviewThenFollowUp(Path directory, String commit, Optional<BuildSource<ReviewUnit>> units, Optional<BuildSource<StaticFinding>> findings,
            Optional<BuildSource<FailedTest>> failedTests) {
        try {
            ReviewTarget target = target(directory, commit);
            try (LlmRelay relay = LlmRelay.start(args, endpoint, log)) {
                try {
                    return runReview(target.getWorkTree(), target.getSha(), target.getNamingRules(), relay, new ReviewAnswers(args, navigation, agents::calledName, log), units, findings, failedTests);
                } catch (IOException | RuntimeException err) {
                    return ReviewVerdict.unexpected(err, relay.providerErrors());
                }
            }
        } catch (IOException | RuntimeException err) {
            return ReviewVerdict.unexpected(err, Optional.empty());
        }
    }
    /** the verdict on this reviewer's review when its caller stopped waiting for it ({@link ReviewSettlement#abandoned}) */
    public ReviewVerdict timedOut(Exception err) {
        return ReviewSettlement.abandoned(err, Optional.ofNullable(promptedRelay.get()).map(LlmRelay::providerCount));
    }
    /**
     * Prompts the session once and settles its turn ({@link ReviewSettlement#turn}): empty when it answered through its
     * tool. The relay's count is taken before the prompt and after the turn, so the turn is settled by the provider's
     * failures during it alone.
     */
    private Optional<ReviewVerdict> ask(ReviewSessions sessions, ReviewAnswers answers, LlmRelay relay, String sessionId, String prompt, AnswerTool tool) throws IOException {
        LlmRelay.ProviderCount before = relay.providerCount();
        sessions.prompt(sessionId, prompt);
        promptedRelay.compareAndSet(null, relay);
        if (sessions.awaitTurn(sessionId, () -> answers.state(sessionId).isFinal())) {
            return ReviewSettlement.turn(session(sessions, answers, sessionId), agents.calledName(tool.getToolName()), before, relay.providerCount());
        }
        return Optional.of(ReviewSettlement.outOfTime(sessionId, args.getReviewTimeout(), before, relay.providerCount()));
    }
    private ReviewTarget target(Path directory, String commit) throws IOException {
        try (Repository repository = new FileRepositoryBuilder().findGitDir(directory.toFile()).setMustExist(true).build()) {
            ObjectId resolved = repository.resolve(commit);
            if (Objects.nonNull(resolved)) {
                return new ReviewTarget(repository.getWorkTree().toPath(), resolved.name(), ReviewLanguages.namingRules(JGit.changedFileNames(repository, resolved.name()), languages));
            }
            throw new IOException("unknown commit " + commit + " in " + repository.getWorkTree());
        }
    }
    private ReviewVerdict runReview(
            Path workTree,
            String sha,
            List<String> namingRules,
            LlmRelay relay,
            ReviewAnswers answers,
            Optional<BuildSource<ReviewUnit>> units,
            Optional<BuildSource<StaticFinding>> findings,
            Optional<BuildSource<FailedTest>> failedTests) throws IOException {
        StopWatch watch = StopWatch.createStarted();
        /** a reviewer's session exists only once the coordinator started it, so a review is taken from any session */
        answers.expectFromAnySession(new ReviewerAnswerKind());
        try (ReviewSessions sessions = agents.start(workTree, new ReviewEndpoint(relay.getUrl(), relay.getSecret(), null), answers, namingRules)) {
            String sessionId = sessions.createSession(OpenCodeReviewConfig.COORDINATOR, "codiqo review " + StringUtils.left(sha, SHORT_SHA));
            answers.expect(sessionId, new CoordinatorAnswerKind());
            answers.watchReviewers(sessions::runningSubagents);
            List<String> forkIds = Lists.newArrayList();
            ReviewVerdict toReturn;
            try {
                toReturn = review(sessions, answers, relay, sessionId, forkIds, sha, units, findings, failedTests, watch);
            } catch (Throwable err) {
                /**
                 * A failed review still leaves its trace, the record of what the agents did before it failed, an Error
                 * such as an OutOfMemoryError included: skipping it would also leave an earlier run's trace of the
                 * commit to pass for this one's.
                 */
                writeTrace(sessions, sha, sessionId, forkIds, err);
                throw err;
            }

            /**
             * Every submitted review is sent with its trace (AnalysisSubmitter.putReviewTrace), so a trace that cannot be
             * written fails a review that succeeded: it is thrown, and settled as Codiqo's failure.
             */
            if (toReturn instanceof ReviewVerdict.Failed failed) {
                writeTrace(sessions, sha, sessionId, forkIds, failed.getError());
            } else {
                ReviewTrace.write(args, sessions, sha, sessionId, forkIds, log);
            }
            return toReturn;
        }
    }
    /**
     * The trace of a review that failed. One that cannot be written is attached to the review's error rather than thrown
     * in its place, which would lose the cause the halt or the exclusion reports.
     */
    private void writeTrace(ReviewSessions sessions, String sha, String sessionId, List<String> forkIds, Throwable failure) {
        try {
            ReviewTrace.write(args, sessions, sha, sessionId, forkIds, log);
        } catch (IOException | RuntimeException traceErr) {
            failure.addSuppressed(traceErr);
        }
    }
    private ReviewVerdict review(
            ReviewSessions sessions,
            ReviewAnswers answers,
            LlmRelay relay,
            String sessionId,
            List<String> forkIds,
            String sha,
            Optional<BuildSource<ReviewUnit>> units,
            Optional<BuildSource<StaticFinding>> findings,
            Optional<BuildSource<FailedTest>> failedTests,
            StopWatch watch) throws IOException {
        ReviewVerdict toReturn = coordinate(sessions, answers, relay, sessionId, sha, watch);
        if (toReturn instanceof ReviewVerdict.Succeeded reviewed && units.isPresent()) {
            toReturn = label(sessions, answers, relay, sessionId, forkIds, sha, reviewed.getOutcome(), awaitBuild(units.get(), "code units"));
        }
        if (toReturn instanceof ReviewVerdict.Succeeded labelled) {
            List<StaticFinding> found = List.of();
            if (findings.isPresent()) {
                found = awaitBuild(findings.get(), "static-analysis findings");
            }
            List<FailedTest> failed = List.of();
            if (failedTests.isPresent()) {
                failed = awaitBuild(failedTests.get(), "failed tests");
            }
            toReturn = triage(sessions, answers, relay, sessionId, forkIds, labelled.getOutcome(), found, failed);
        }
        if (toReturn instanceof ReviewVerdict.Succeeded) {
            toReturn = lateReviews(answers, relay, sessionId).orElse(toReturn);
        }
        return toReturn;
    }
    private ReviewVerdict coordinate(ReviewSessions sessions, ReviewAnswers answers, LlmRelay relay, String sessionId, String sha, StopWatch watch) throws IOException {
        LocalReview review;
        try (ProgressStage stage = ProgressStage.start(args, "review")) {
            log.info("reviewing %s with %s (coordinator session %s) and %s (reviewers)", sha, args.getReviewCoordinatorModel(), sessionId, args.getReviewReviewerModel());
            Optional<ReviewVerdict> failed = ask(sessions, answers, relay, sessionId, OpenCodeReviewConfig.reviewPrompt(sha), AnswerTool.ANSWER);
            if (failed.isPresent()) {
                return failed.get();
            }
            ReviewAnswers.Accepted<CoordinatorAnswerKind.CoordinatorReport> answer = answers.accepted(sessionId, CoordinatorAnswerKind.CoordinatorReport.class).orElseThrow();

            List<SessionUsage> usages = Lists.newArrayList();
            usages.add(withConfiguredModel(sessions.usage(sessionId)));
            for (SessionUsage child : sessions.children(sessionId)) {
                usages.add(withConfiguredModel(child));
            }

            List<String> reviewerIds = usages.stream()
                    .filter(session -> OpenCodeReviewConfig.REVIEWER.equals(session.getAgent()))
                    .map(SessionUsage::getSessionId)
                    .toList();
            failed = ReviewSettlement.reviewers(reviewerIds.stream().map(reviewerId -> session(sessions, answers, reviewerId)).toList(), agents.calledName(AnswerTool.REVIEW.getToolName()),
                    relay.providerCount());
            if (failed.isPresent()) {
                return failed.get();
            }
            failed = lateReviews(answers, relay, sessionId);
            if (failed.isPresent()) {
                return failed.get();
            }
            ReviewerAnswers reviewers = reviewerAnswers(answers, reviewerIds);

            LlmScoringResponse assessment = answer.getParsed().getAssessment();
            assessment.setBlockCategories(reviewers.getBlockCategories());
            log.info("the coordinator split the review of %s into %d areas", sha, answer.getParsed().getTasks().size());
            review = new LocalReview(
                    sha,
                    answer.getParsed().getBugs(),
                    usages,
                    watch.getDuration(),
                    answer.getArguments(),
                    assessment,
                    reviewers.getTotal(),
                    reviewers.getObservations(),
                    reviewers.getNotChecked(),
                    answer.getParsed().getTasks());
            stage.detail(progressDetail(review));
            stage.succeeded();
        }
        return new ReviewVerdict.Succeeded(new ReviewOutcome(review, Optional.empty(), Optional.empty(), Optional.empty()));
    }
    private ReviewVerdict label(
            ReviewSessions sessions,
            ReviewAnswers answers,
            LlmRelay relay,
            String sessionId,
            List<String> forkIds,
            String sha,
            ReviewOutcome reviewed,
            List<ReviewUnit> units) throws IOException {
        if (CollectionUtils.isEmpty(units)) {
            log.info("the analysis found no added or changed code units; nothing to label");
            return new ReviewVerdict.Succeeded(reviewed);
        }

        UnitLabels labels;
        try (ProgressStage stage = ProgressStage.start(args, "labels")) {
            String forkId = sessions.fork(sessionId);
            forkIds.add(forkId);
            log.info("labelling %d code units in session %s, a fork of %s", units.size(), forkId, sessionId);
            answers.expect(forkId, new LabelsAnswerKind(units));
            Optional<ReviewVerdict> failed = ask(sessions, answers, relay, forkId, OpenCodeReviewConfig.labelPrompt(args, sha, units), AnswerTool.LABELS);
            if (failed.isPresent()) {
                return failed.get();
            }
            ForkAnswer<UnitLabels> answer = forkAnswer(sessions, answers, forkId, UnitLabels.class);

            labels = answer.getParsed();
            labels.setAnswer(answer.getAnswer());
            labels.setUsage(answer.getUsage());
            stage.detail(String.format("%d labels for %d units", labels.getLabels().size(), units.size()));
            stage.succeeded();
        }
        return new ReviewVerdict.Succeeded(new ReviewOutcome(reviewed.getReview(), Optional.of(labels), reviewed.getTriage(), reviewed.getTestFailures()));
    }
    /**
     * Triages the findings {@link RunArgs#getReviewTriageBatch()} at a time, each batch in a fork of its own: a session
     * gives one answer, and a fork starts from the coordinator's context without the other batches' verdicts. The
     * batches run {@link RunArgs#getReviewTriageParallel()} at a time, so the provider's failures counted during one
     * batch's turn can be another's: a batch that lost its answer then counts as the provider's failure, which halts the
     * project instead of excluding the commit for good. A batch that fails fails the review.
     *
     * <p>
     * The first round also asks why the build's tests failed, in one fork: the tests a commit breaks often share a cause,
     * which a turn that sees them together finds once. The answer explains the test run on the commit page and is no bug
     * of the commit, since a test left behind by an intended change fails as well as one that caught a defect. It runs
     * beside the batches, not after them: the caller's deadline for the whole commit (the GitHub Action's) leaves the
     * follow-ups a fixed margin after the review, and a run killed there halts the project.
     */
    private ReviewVerdict triage(
            ReviewSessions sessions,
            ReviewAnswers answers,
            LlmRelay relay,
            String sessionId,
            List<String> forkIds,
            ReviewOutcome reviewed,
            List<StaticFinding> findings,
            List<FailedTest> failedTests) throws IOException {
        if (findings.isEmpty()) {
            log.info("no static-analysis findings on the commit's added lines; nothing to triage");
        }
        if (failedTests.isEmpty()) {
            log.info("the build reported no failed test; nothing to explain");
        }
        if (BooleanUtils.and(new boolean[] { findings.isEmpty(), failedTests.isEmpty() })) {
            return new ReviewVerdict.Succeeded(reviewed);
        }

        FindingTriage triage = new FindingTriage();
        triage.setVerdicts(Lists.newArrayList());
        triage.setFindings(findings);
        Optional<TestFailures> testFailures = Optional.empty();
        List<List<List<StaticFinding>>> rounds = Lists.newArrayList(Lists.partition(Lists.partition(findings, args.getReviewTriageBatch()), args.getReviewTriageParallel()));
        if (rounds.isEmpty()) {
            rounds.add(List.of());
        }
        try (ProgressStage stage = ProgressStage.start(args, "triage")) {
            for (List<List<StaticFinding>> round : rounds) {
                List<Callable<Optional<ReviewVerdict>>> turns = Lists.newArrayList();
                Optional<String> testsId = Optional.empty();
                if (BooleanUtils.and(new boolean[] { testFailures.isEmpty(), CollectionUtils.isNotEmpty(failedTests) })) {
                    String forkId = sessions.fork(sessionId);
                    forkIds.add(forkId);
                    testsId = Optional.of(forkId);
                    log.info("finding the cause of %d failed tests in session %s, a fork of %s", failedTests.size(), forkId, sessionId);
                    answers.expect(forkId, new TestFailuresAnswerKind(failedTests));
                    turns.add(() -> ask(sessions, answers, relay, forkId, OpenCodeReviewConfig.testFailuresPrompt(args, failedTests), AnswerTool.TESTS));
                }
                List<String> roundIds = Lists.newArrayList();
                for (List<StaticFinding> batch : round) {
                    String forkId = sessions.fork(sessionId);
                    forkIds.add(forkId);
                    roundIds.add(forkId);
                    log.info("triaging %d of %d static-analysis findings in session %s, a fork of %s", batch.size(), findings.size(), forkId, sessionId);
                    answers.expect(forkId, new TriageAnswerKind(batch));
                    turns.add(() -> ask(sessions, answers, relay, forkId, OpenCodeReviewConfig.triagePrompt(args, batch, previousFindings), AnswerTool.TRIAGE));
                }

                Optional<ReviewVerdict> failed = together(turns);
                if (failed.isPresent()) {
                    return failed.get();
                }
                for (String forkId : roundIds) {
                    ForkAnswer<FindingTriage> answer = forkAnswer(sessions, answers, forkId, FindingTriage.class);
                    triage.getVerdicts().addAll(answer.getParsed().getVerdicts());
                    triage.getAnswers().add(answer.getAnswer());
                    triage.getUsages().add(answer.getUsage());
                }
                if (testsId.isPresent()) {
                    ForkAnswer<TestFailures> answer = forkAnswer(sessions, answers, testsId.get(), TestFailures.class);
                    answer.getParsed().setUsage(answer.getUsage());
                    testFailures = Optional.of(answer.getParsed());
                }
            }
            stage.detail(String.format("%d verdicts on %d findings, %d failed tests", triage.getVerdicts().size(), findings.size(), failedTests.size()));
            stage.succeeded();
        }
        return new ReviewVerdict.Succeeded(new ReviewOutcome(
                reviewed.getReview(), reviewed.getLabels(), Optional.of(triage).filter(done -> CollectionUtils.isNotEmpty(findings)), testFailures));
    }
    /**
     * Runs the turns at the same time, waits for all of them and settles them together ({@link ReviewSettlement#together}).
     * A turn that threw failed on Codiqo's side, which halts the project and so outranks another turn's exclusion of the
     * commit: its error is thrown, with the other turns' errors attached. An interrupt cancels every turn.
     */
    private static Optional<ReviewVerdict> together(List<Callable<Optional<ReviewVerdict>>> turns) throws IOException {
        List<ReviewVerdict> failures = Lists.newArrayList();
        List<Throwable> thrown = Lists.newArrayList();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Optional<ReviewVerdict>> turn : executor.invokeAll(turns)) {
                try {
                    turn.get().ifPresent(failures::add);
                } catch (ExecutionException err) {
                    thrown.add(err.getCause());
                }
            }
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            InterruptedIOException toThrow = new InterruptedIOException("interrupted while the findings were triaged and the failed tests explained");
            toThrow.initCause(err);
            throw toThrow;
        }

        if (CollectionUtils.isNotEmpty(thrown)) {
            Throwable first = thrown.iterator().next();
            thrown.stream().skip(1).forEach(first::addSuppressed);
            failures.stream()
                    .filter(ReviewVerdict.Failed.class::isInstance)
                    .map(ReviewVerdict.Failed.class::cast)
                    .forEach(failed -> first.addSuppressed(failed.getError()));
            Throwables.throwIfInstanceOf(first, IOException.class);
            Throwables.throwIfUnchecked(first);
            throw new IOException("a triage or test-failures turn failed", first);
        }
        return ReviewSettlement.together(failures);
    }
    private <T> ForkAnswer<T> forkAnswer(ReviewSessions sessions, ReviewAnswers answers, String forkId, Class<T> type) throws IOException {
        ReviewAnswers.Accepted<T> answer = answers.accepted(forkId, type).orElseThrow();
        return new ForkAnswer<>(answer.getParsed(), answer.getArguments(), withConfiguredModel(sessions.usage(forkId)));
    }
    @VisibleForTesting
    public static String progressDetail(LocalReview review) {
        LlmScoringResponse.Bugs bugs = review.getBugs();
        return String.format("%d bugs, %d sessions, %d reviewers, %d input / %d output tokens",
                bugs.getBlocking().size() + bugs.getMajor().size() + bugs.getMinor().size(),
                review.getSessions().size(),
                review.getReviewers(),
                review.totalInputTokens(),
                review.totalOutputTokens());
    }
    private static <T> List<T> awaitBuild(BuildSource<T> source, String what) throws IOException {
        try {
            return source.await();
        } catch (IOException err) {
            throw err;
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            InterruptedIOException toThrow = new InterruptedIOException("interrupted while waiting for the build's " + what);
            toThrow.initCause(err);
            throw toThrow;
        } catch (Exception err) {
            throw new IOException("the build's " + what + " never arrived", err);
        }
    }
    /** the reviewers' answers, every one of them accepted ({@link ReviewSettlement#reviewers}) */
    private ReviewerAnswers reviewerAnswers(ReviewAnswers answers, List<String> reviewerIds) {
        Map<Pair<String, String>, LlmScoringResponse.CodeBlockCategoryView> labels = Maps.newLinkedHashMap();
        /** the coordinator is told not to repeat them, so the reviewers' own answers are the only place they exist */
        Set<String> observations = Sets.newLinkedHashSet();
        Set<String> notChecked = Sets.newLinkedHashSet();
        for (String reviewerId : reviewerIds) {
            ReviewerAnswerKind.ReviewerAnswer answer = answers.accepted(reviewerId, ReviewerAnswerKind.ReviewerAnswer.class).orElseThrow().getParsed();
            if (answer.getLabels().isEmpty()) {
                log.warn("reviewer session %s labelled none of its code units", reviewerId);
            }
            answer.getLabels().forEach(block -> labels.putIfAbsent(Pair.of(block.getFile(), block.getSignature()), block));

            for (String observation : answer.getObservations()) {
                if (StringUtils.isNotBlank(observation)) {
                    observations.add(observation.strip());
                }
            }
            for (String note : answer.getNotChecked()) {
                if (StringUtils.isNotBlank(note)) {
                    notChecked.add(note.strip());
                }
            }
        }
        return new ReviewerAnswers(reviewerIds.size(), Lists.newArrayList(labels.values()),
                observations.stream().limit(args.getReviewMaxObservations()).toList(),
                notChecked.stream().limit(args.getReviewMaxNotChecked()).toList());
    }
    private SessionUsage withConfiguredModel(SessionUsage usage) {
        String model = usage.getModel();
        if (StringUtils.isBlank(model)) {
            model = OpenCodeReviewConfig.COORDINATOR.equals(usage.getAgent()) ? args.getReviewCoordinatorModel() : args.getReviewReviewerModel();
        }
        return usage.withModel(model);
    }
    /**
     * The longest a review can legitimately take, for a caller that waits for it: the startup, then the coordinator's
     * review, the labelling, one triage turn per round of batches, the first beside the failed tests' turn, every one a {@link ReviewSessions#awaitTurn}
     * bounded on its own by {@link RunArgs#getReviewTimeout()}. A caller that allowed only one review timeout failed the build while every turn
     * was still inside its own limit, for example a 28-minute review followed by a 6-minute triage.
     *
     * @param findings how many static-analysis findings the review is asked to triage
     * @param failedTests how many failed tests the review is asked to explain
     */
    public static Duration longestReview(RunArgs args, int findings, int failedTests) {
        int triageRounds = Math.ceilDiv(Math.ceilDiv(findings, args.getReviewTriageBatch()), args.getReviewTriageParallel());
        return args.getReviewStartupTimeout().plus(args.getReviewTimeout().multipliedBy(2L + Math.max(triageRounds, Math.min(failedTests, 1))));
    }
    /**
     * The reviews with bugs submitted after the coordinator's answer, which the answer, the one carrier of the review's
     * bugs, left out ({@link ReviewSettlement#lateReviews}).
     */
    private static Optional<ReviewVerdict> lateReviews(ReviewAnswers answers, LlmRelay relay, String sessionId) {
        long withBugs = answers.reviewersAfterAnswer(sessionId).stream()
                .map(reviewerId -> answers.accepted(reviewerId, ReviewerAnswerKind.ReviewerAnswer.class).orElseThrow().getParsed())
                .filter(ReviewerAnswerKind.ReviewerAnswer::hasBugs)
                .count();
        return ReviewSettlement.lateReviews(withBugs, relay.providerCount());
    }
    private static ReviewSettlement.Session session(ReviewSessions sessions, ReviewAnswers answers, String sessionId) {
        return new ReviewSettlement.Session(sessionId, answers.state(sessionId), () -> sessions.lastTurn(sessionId));
    }
    @Value
    public static class ReviewerAnswers {
        int total;
        List<LlmScoringResponse.CodeBlockCategoryView> blockCategories;
        List<String> observations;
        List<String> notChecked;
    }

    @FunctionalInterface
    public interface BuildSource<T> {
        List<T> await() throws Exception;
    }

    private static final class ReviewTarget extends ImmutableTriple<Path, String, List<String>> {
        private ReviewTarget(Path workTree, String sha, List<String> namingRules) {
            super(workTree, sha, namingRules);
        }
        public Path getWorkTree() {
            return getLeft();
        }
        public String getSha() {
            return getMiddle();
        }
        public List<String> getNamingRules() {
            return getRight();
        }
    }
    private static final class ForkAnswer<T> extends ImmutableTriple<T, String, SessionUsage> {
        private ForkAnswer(T parsed, String answer, SessionUsage usage) {
            super(parsed, answer, usage);
        }
        public T getParsed() {
            return getLeft();
        }
        public String getAnswer() {
            return getMiddle();
        }
        public SessionUsage getUsage() {
            return getRight();
        }
    }

    @Value
    public static class ReviewOutcome {
        LocalReview review;
        Optional<UnitLabels> labels;
        Optional<FindingTriage> triage;
        Optional<TestFailures> testFailures;
    }
}
