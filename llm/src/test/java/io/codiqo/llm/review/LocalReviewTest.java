package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.util.concurrent.Futures;

import io.codiqo.api.RunArgs;
import io.codiqo.api.testing.FailedTest;
import io.codiqo.llm.NoopLog;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Whole local reviews of one commit, run by scripted agents ({@link ScriptedAgents}) through the review's real answers
 * and relay: the coordinator's turn and its reviewers, the labelling and triage forks once the build hands over its units
 * and findings, the verdict each way a review ends makes, and the trace every review leaves.
 */
class LocalReviewTest {
    private static final ReviewUnit UNIT = new ReviewUnit("U1", "a/Service.java", "handle(Request)", "MODIFY", "12-30");
    private static final StaticFinding FINDING = new StaticFinding("pmd", "GodClass", "warning", "a/Service.java", 3, "possible God Class");
    private static final String REVIEW = "{\"blocking\":[],\"major\":[],\"minor\":[],\"unitLabels\":[{\"file\":\"a/Service.java\",\"signature\":\"handle(Request)\",\"category\":\"ROUTINE\",\"reason\":\"glue\"}],"
            + "\"observations\":[\"the handler validates its request\"],\"notChecked\":[]}";
    /** a review that reports a bug, which only the coordinator's answer carries on */
    private static final String BUGGY_REVIEW = "{\"blocking\":[],\"major\":[{\"type\":\"LOGIC\",\"title\":\"null request\",\"description\":\"the handler "
            + "dereferences a null request\",\"file\":\"a/Service.java\",\"line\":2,\"confidence\":\"HIGH\"}],\"minor\":[],"
            + "\"unitLabels\":[],\"observations\":[],\"notChecked\":[]}";
    /**
     * a review OpenCode lets through, its line an integer as the schema asks, that Codiqo still refuses: the line is past
     * what a line number can be, which only the read can tell
     */
    private static final String REFUSED_REVIEW = "{\"blocking\":[{\"type\":\"LOGIC\",\"title\":\"null request\",\"description\":\"the handler "
            + "dereferences a null request\",\"file\":\"a/Service.java\",\"line\":99999999999,\"confidence\":\"HIGH\"}],\"major\":[],\"minor\":[],"
            + "\"unitLabels\":[],\"observations\":[],\"notChecked\":[]}";
    private static final String ASSESSMENT = "{\"tasks\":[{\"paths\":[\"a/Service.java\"],\"findings\":0}],\"blocking\":[],\"major\":[],\"minor\":[],"
            + "\"summary\":\"Adds a request handler.\",\"tags\":{\"technical\":[],\"functional\":[]},\"taskTypes\":[\"feature\"],\"taskComplexity\":2,"
            + "\"taskComplexityRationale\":\"one handler\",\"qualityDimensions\":{},"
            + "\"qualityMultiplier\":{\"architectureAnalysis\":{\"solidViolations\":[],\"architectureIssues\":[]}},"
            + "\"blastRadiusAnalysis\":{\"moduleType\":\"LEAF_APPLICATION\",\"explanation\":\"nothing depends on the handler\"},"
            + "\"requiresSeniorReview\":0,\"seniorReviewReasons\":[]}";
    private static final String LABELS = "{\"labels\":[{\"id\":\"U1\",\"category\":\"ROUTINE\",\"reason\":\"glue\"}]}";
    private static final String TRIAGE = "{\"verdicts\":[{\"tool\":\"pmd\",\"rule\":\"GodClass\",\"file\":\"a/Service.java\",\"line\":3,\"verdict\":\"harmless\",\"reason\":\"one small class\"}]}";
    private static final TurnEnd RATE_LIMITED = new TurnEnd.Failed("provider.rate-limit", "stream cut", false);
    /** how long a background reviewer takes to submit, long enough for the coordinator's answer to be waiting by then */
    private static final Duration LATE_REVIEW = Duration.ofMillis(500);

    private final JsonMapper mapper = JsonMapper.builder().build();

    @TempDir
    Path repository;

    @TempDir
    Path traces;

    private UnavailableProvider provider;

    @BeforeEach
    void start() throws Exception {
        try (Git git = Git.init().setDirectory(repository.toFile()).call()) {
            Path service = repository.resolve(UNIT.getPath());
            Files.createDirectories(service.getParent());
            Files.writeString(service, "class Service {\n    void handle(Request request) {\n    }\n}\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("add the service").setSign(false).call();
        }

        provider = UnavailableProvider.start();
    }
    @AfterEach
    void stop() {
        provider.close();
    }
    @Test
    void aReviewLabelsAndTriagesOnceTheBuildHandsOverItsUnitsAndFindings() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(
                coordinator(1),
                turn -> answered(turn, AnswerTool.LABELS, LABELS),
                turn -> answered(turn, AnswerTool.TRIAGE, TRIAGE));

        ReviewVerdict.Succeeded succeeded = assertInstanceOf(ReviewVerdict.Succeeded.class, review(agents));

        LocalReviewer.ReviewOutcome outcome = succeeded.getOutcome();
        assertEquals(1, outcome.getReview().getReviewers());
        assertEquals(List.of("the handler validates its request"), outcome.getReview().getObservations());
        assertEquals(List.of("U1"), outcome.getLabels().orElseThrow().getLabels().stream().map(UnitLabels.UnitLabel::getId).toList());
        assertEquals(List.of(FindingVerdict.Verdict.HARMLESS), outcome.getTriage().orElseThrow().getVerdicts().stream().map(FindingVerdict::getVerdict).toList());
        assertEquals(3, agents.prompts.size(), "the review, the labelling and the triage");
        assertEquals(4, sessionsTraced().size(), "the coordinator, its reviewer and both forks");
        assertTrue(agents.isClosed());
        agents.assertEveryStepRan();
    }
    /**
     * From OpenCode 2.3 a reviewer runs in the background and reports after the coordinator's response ended: an answer
     * given while it still reviews waits inside its call until the reviewer submitted its review, though the reviewer
     * still runs, is then turned away for the review it has not read, without counting against the answer's attempts,
     * and taken once the coordinator read it. Without the wait the early answer would be taken and the review lost.
     */
    @Test
    void anAnswerWaitsForEveryReviewerStillAtWork() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(
                turn -> {
                    String reviewer = turn.startBackgroundReviewer();
                    turn.call(turn.sessionId, ReviewAnswers.REVIEWS_TOOL, "{}");
                    try (ExecutorService reviewing = Executors.newVirtualThreadPerTaskExecutor()) {
                        Future<ReviewAnswers.Reply> late = reviewing.submit(() -> {
                            Thread.sleep(LATE_REVIEW);
                            return turn.call(reviewer, AnswerTool.REVIEW.getToolName(), REVIEW);
                        });
                        ReviewAnswers.Reply waited = turn.call(turn.sessionId, AnswerTool.ANSWER.getToolName(), ASSESSMENT);
                        assertTrue(waited.getText().contains("submitted reviews you have not read"), waited.getText());
                        ReviewAnswers.Reply review = Futures.getUnchecked(late);
                        assertFalse(review.isError(), review.getText());
                    }

                    turn.answer(AnswerTool.ANSWER, ASSESSMENT);
                    turn.reports(reviewer);
                    return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
                },
                turn -> answered(turn, AnswerTool.LABELS, LABELS),
                turn -> answered(turn, AnswerTool.TRIAGE, TRIAGE));

        ReviewVerdict.Succeeded succeeded = assertInstanceOf(ReviewVerdict.Succeeded.class, review(agents));

        assertEquals(List.of("the handler validates its request"), succeeded.getOutcome().getReview().getObservations(), "the late review is merged");
        agents.assertEveryStepRan();
    }
    /** an answer given when OpenCode could not say whether reviewers are at work is turned away, not taken blind */
    @Test
    void anAnswerIsTurnedAwayWhenTheRunningReviewersCannotBeCounted() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(
                turn -> {
                    turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
                    turn.call(turn.sessionId, ReviewAnswers.REVIEWS_TOOL, "{}");
                    turn.reviewersCannotBeCounted();
                    ReviewAnswers.Reply blind = turn.call(turn.sessionId, AnswerTool.ANSWER.getToolName(), ASSESSMENT);
                    assertTrue(blind.getText().contains("could not be checked"), blind.getText());

                    turn.answer(AnswerTool.ANSWER, ASSESSMENT);
                    return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
                },
                turn -> answered(turn, AnswerTool.LABELS, LABELS),
                turn -> answered(turn, AnswerTool.TRIAGE, TRIAGE));

        assertInstanceOf(ReviewVerdict.Succeeded.class, review(agents));
    }
    /**
     * A coordinator turned away only because the reviewers could not be counted, and never taken after, failed on
     * Codiqo's side whether its turn then stopped on its own or was cut off at its step cap.
     */
    @ParameterizedTest
    @EnumSource(TurnEnd.Ending.class)
    void anAnswerNeverTakenForWantOfACountIsCodiqosFailure(TurnEnd.Ending ending) throws Exception {
        ScriptedAgents agents = new ScriptedAgents(turn -> {
            turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
            turn.call(turn.sessionId, ReviewAnswers.REVIEWS_TOOL, "{}");
            turn.reviewersCannotBeCounted();
            turn.call(turn.sessionId, AnswerTool.ANSWER.getToolName(), ASSESSMENT);
            return ending;
        });

        ReviewVerdict.CodiqoFailure failed = assertInstanceOf(ReviewVerdict.CodiqoFailure.class, review(agents));

        assertTrue(failed.getError().getMessage().contains("could not say whether its subagents were still reviewing"), failed.getError().getMessage());
    }
    /** a turn that ran out of time after a failed count is unanswered as any other: the refusal did not end it */
    @Test
    void aTurnOutOfTimeAfterAFailedCountIsUnanswered() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(turn -> {
            turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
            turn.call(turn.sessionId, ReviewAnswers.REVIEWS_TOOL, "{}");
            turn.reviewersCannotBeCounted();
            turn.call(turn.sessionId, AnswerTool.ANSWER.getToolName(), ASSESSMENT);
            turn.runsOutOfTime();
            return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
        });

        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(agents));

        assertTrue(failed.getError().getMessage().contains("did not end its turn within"), failed.getError().getMessage());
    }
    /** a turn that then ended with a provider error is settled by that error, which names the failing provider */
    @Test
    void aProviderErrorAfterAFailedCountIsTheProvidersFailure() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(turn -> {
            turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
            turn.call(turn.sessionId, ReviewAnswers.REVIEWS_TOOL, "{}");
            turn.reviewersCannotBeCounted();
            turn.call(turn.sessionId, AnswerTool.ANSWER.getToolName(), ASSESSMENT);
            return RATE_LIMITED;
        });

        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, review(agents));

        assertTrue(failed.getError().getMessage().contains("provider.rate-limit"), failed.getError().getMessage());
    }
    /**
     * Only the coordinator's answer carries bugs: a review with bugs submitted after it, by a subagent started in the same
     * response as the answer, would have them left out without a word, so the review fails on the commit instead.
     */
    @Test
    void aReviewSubmittedAfterTheAnswerFailsTheReview() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(turn -> {
            turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
            turn.answer(AnswerTool.ANSWER, ASSESSMENT);
            turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), BUGGY_REVIEW);
            return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
        });

        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(agents));

        assertEquals("1 reviewer reviews with bugs were submitted after the coordinator's answer, so their bugs were not merged", failed.getError().getMessage());
    }
    /** a late review without bugs loses nothing: its labels and observations are collected with the other reviewers' */
    @Test
    void aLateReviewWithoutBugsLosesNothing() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(
                turn -> {
                    turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
                    turn.answer(AnswerTool.ANSWER, ASSESSMENT);
                    turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
                    return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
                },
                turn -> answered(turn, AnswerTool.LABELS, LABELS),
                turn -> answered(turn, AnswerTool.TRIAGE, TRIAGE));

        ReviewVerdict.Succeeded succeeded = assertInstanceOf(ReviewVerdict.Succeeded.class, review(agents));

        assertEquals(2, succeeded.getOutcome().getReview().getReviewers());
        agents.assertEveryStepRan();
    }
    /** a labelling fork runs with the coordinator's permissions, so a review a reviewer it started submitted is left out as well */
    @Test
    void aReviewSubmittedDuringAFollowUpFailsTheReview() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(
                coordinator(1),
                turn -> {
                    turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), BUGGY_REVIEW);
                    return answered(turn, AnswerTool.LABELS, LABELS);
                },
                turn -> answered(turn, AnswerTool.TRIAGE, TRIAGE));

        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(agents));

        assertEquals("1 reviewer reviews with bugs were submitted after the coordinator's answer, so their bugs were not merged", failed.getError().getMessage());
        agents.assertEveryStepRan();
    }
    /** a coordinator that reviewed the commit itself reviewed none of it the way the review asks */
    @Test
    void aCoordinatorThatStartedNoReviewerFailsOnTheCommitAndLeavesItsTrace() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(coordinator(0));

        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(agents));

        assertEquals("the coordinator started no reviewer, so nothing of the commit was reviewed", failed.getError().getMessage());
        assertEquals(1, sessionsTraced().size());
        assertTrue(agents.isClosed());
    }
    /** a reviewer cut off at its step cap left its area unreviewed: the relay's count decides whose failure that is */
    @Test
    void aReviewerCutOffIsTheProvidersFailureOnlyWhenTheProviderFailed() throws Exception {
        ReviewVerdict.CommitFailure unanswered = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(new ScriptedAgents(reviewerCutOff(false))));
        assertTrue(unanswered.getError().getMessage().startsWith("1 of 2 reviewer sessions ended without an answer, so their areas went unreviewed"),
                unanswered.getError().getMessage());

        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, review(new ScriptedAgents(reviewerCutOff(true))));
        assertEquals("the LLM provider answered 503 once during the review", failed.getProviderSummary());
    }
    /**
     * A reviewer the provider failed halts the review, so the commit is reviewed again rather than silently excluded, even
     * when a reviewer listed before it failed on its answer.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aReviewerTheProviderFailedSettlesTheReviewersWhicheverOrderTheyAreListedIn(boolean refusedFirst) throws Exception {
        ScriptedAgents agents = new ScriptedAgents(turn -> {
            String first = turn.startReviewer();
            String second = turn.startReviewer();
            String refused = refusedFirst ? first : second;
            turn.call(refused, AnswerTool.REVIEW.getToolName(), REFUSED_REVIEW);
            turn.ends(refusedFirst ? second : first, RATE_LIMITED);
            turn.answer(AnswerTool.ANSWER, ASSESSMENT);
            return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
        });

        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, review(agents));

        assertTrue(failed.getError().getMessage().endsWith("ended its turn with provider.rate-limit: stream cut"), failed.getError().getMessage());
    }
    @Test
    void aRefusedLabellingAnswerFailsOnTheCommitAndNothingIsTriaged() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(coordinator(1), turn -> {
            turn.call(turn.sessionId, AnswerTool.LABELS.getToolName(), "{\"labels\":[]}");
            return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
        });

        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(agents));

        assertTrue(failed.getError().getMessage().contains("scripted_submit_labels answer was refused: labels: U1 has no label"), failed.getError().getMessage());
        assertEquals(2, agents.prompts.size(), "the triage is never asked for");
        assertEquals(3, sessionsTraced().size());
    }
    /**
     * A fork that did not end its turn within the review timeout gave no answer: the review is unanswered, nothing after it
     * is asked for, and the review still leaves its trace and stops its agents.
     */
    @Test
    void aForkThatRanOutOfTimeIsUnansweredAndNothingIsTriaged() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(coordinator(1), turn -> {
            turn.runsOutOfTime();
            return TurnEnd.Ending.CUT_OFF;
        });

        ReviewVerdict.CommitFailure unanswered = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(agents));

        assertTrue(unanswered.getError().getMessage().endsWith("did not end its turn within " + new RunArgs().getReviewTimeout()), unanswered.getError().getMessage());
        assertEquals(2, agents.prompts.size(), "the triage is never asked for");
        assertEquals(3, sessionsTraced().size());
        assertTrue(agents.isClosed());
    }
    /** the closing sentence after an accepted answer is one more call to the model, and its failure loses nothing */
    @Test
    void anAnswerGivenBeforeTheTurnFailedStands() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(coordinator(1), turn -> {
            answered(turn, AnswerTool.LABELS, LABELS);
            return RATE_LIMITED;
        }, turn -> answered(turn, AnswerTool.TRIAGE, TRIAGE));

        assertInstanceOf(ReviewVerdict.Succeeded.class, review(agents));
    }
    /** an agent that never got to correct a refused answer failed on the provider, not on its answer */
    @Test
    void aProviderErrorAfterARefusedCallIsTheTurnsError() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(coordinator(1), turn -> {
            turn.call(turn.sessionId, AnswerTool.LABELS.getToolName(), "{\"labels\":[]}");
            return RATE_LIMITED;
        });

        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, review(agents));

        assertTrue(failed.getError().getMessage().endsWith("ended its turn with provider.rate-limit: stream cut"), failed.getError().getMessage());
    }
    /**
     * A labelling or triage turn runs after the coordinator's: a provider failure during an earlier turn, which OpenCode
     * retried, does not make this turn's lost answer the provider's, though the error still names it.
     */
    @Test
    void aForkCutOffAfterAnEarlierTurnsProviderFailureIsTheCommits() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(turn -> {
            turn.callTheModel();
            return coordinator(1).act(turn);
        }, _ -> TurnEnd.Ending.CUT_OFF);

        ReviewVerdict.CommitFailure unanswered = assertInstanceOf(ReviewVerdict.CommitFailure.class, review(agents));

        assertTrue(unanswered.getReason().endsWith("was cut off before it called scripted_submit_labels, so it gave no answer; the LLM provider answered 503 once during the review"),
                unanswered.getReason());
    }
    /**
     * More findings than one triage turn takes are judged in several, each in a fork of its own that is asked about its
     * batch alone, and the review ends with every verdict and every fork's usage, in the order of the batches.
     */
    @Test
    void manyFindingsAreTriagedInBatches() throws Exception {
        List<StaticFinding> findings = List.of(finding(1), finding(2), finding(3));
        ScriptedAgents agents = new ScriptedAgents(
                coordinator(1),
                turn -> answered(turn, AnswerTool.TRIAGE, verdicts(1, 2)),
                turn -> answered(turn, AnswerTool.TRIAGE, verdicts(3)));

        ReviewVerdict.Succeeded succeeded = assertInstanceOf(ReviewVerdict.Succeeded.class, triageInPairs(agents, findings));

        FindingTriage triage = succeeded.getOutcome().getTriage().orElseThrow();
        assertEquals(List.of(1, 2, 3), triage.getVerdicts().stream().map(FindingVerdict::getLine).toList());
        assertEquals(findings, triage.getFindings());
        assertEquals(2, triage.getUsages().stream().map(SessionUsage::getSessionId).distinct().count(), "each batch has a session of its own");
        assertEquals(2, triage.getAnswers().size());
        assertTrue(agents.prompts.get(1).contains(finding(2).getMessage()), agents.prompts.get(1));
        assertFalse(agents.prompts.get(1).contains(finding(3).getMessage()), agents.prompts.get(1));
        assertEquals(4, sessionsTraced().size(), "the coordinator, its reviewer and both triage forks");
        agents.assertEveryStepRan();
    }
    /** a batch without its verdicts leaves findings unjudged, so the review fails and asks for no further batch */
    @Test
    void aBatchThatFailsFailsTheReview() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(
                coordinator(1),
                turn -> answered(turn, AnswerTool.TRIAGE, verdicts(1, 2)),
                _ -> TurnEnd.Ending.STOPPED_ON_ITS_OWN);

        assertInstanceOf(ReviewVerdict.CommitFailure.class, triageInPairs(agents, List.of(finding(1), finding(2), finding(3), finding(4), finding(5))));

        assertEquals(3, agents.prompts.size(), "the review and two of the three batches");
    }
    /** the batches of a round are at the model together: each turn here answers only once the other has started */
    @Test
    void batchesOfARoundRunAtTheSameTime() throws Exception {
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        ScriptedAgents.Step batch = turn -> {
            try {
                bothRunning.await(10, TimeUnit.SECONDS);
            } catch (Exception err) {
                throw new IOException("the other batch never started", err);
            }
            int line = turn.prompt.contains(finding(1).getMessage()) ? 1 : 2;
            return answered(turn, AnswerTool.TRIAGE, verdicts(line));
        };
        RunArgs args = args();
        args.setReviewTriageBatch(1);
        args.setReviewTriageParallel(2);

        ReviewVerdict verdict = reviewer(args, new ScriptedAgents(coordinator(1), batch, batch))
                .reviewThenFollowUp(repository, "HEAD", Optional.empty(), Optional.of(() -> List.of(finding(1), finding(2))), Optional.empty());

        FindingTriage triage = assertInstanceOf(ReviewVerdict.Succeeded.class, verdict).getOutcome().getTriage().orElseThrow();
        assertEquals(List.of(1, 2), triage.getVerdicts().stream().map(FindingVerdict::getLine).toList(), "the order of the batches, whichever turn ended first");
    }
    /** an exclusion would leave the commit unscored over a round the provider broke, whichever batch comes first */
    @Test
    void aRoundTheProviderBrokeIsTheProvidersFailure() {
        ReviewVerdict verdict = triageTogether(
                _ -> TurnEnd.Ending.STOPPED_ON_ITS_OWN,
                _ -> new TurnEnd.Failed("provider.transport", "connection reset", false));

        assertInstanceOf(ReviewVerdict.ProviderFailure.class, verdict);
    }
    /** a turn that broke on Codiqo's side halts the project, where the other batch's verdict would exclude the commit */
    @Test
    void aBatchThatThrowsOutranksOneTheCommitFailed() {
        ReviewVerdict verdict = triageTogether(
                _ -> TurnEnd.Ending.STOPPED_ON_ITS_OWN,
                _ -> {
                    throw new IOException("opencode is gone");
                });

        Throwable error = assertInstanceOf(ReviewVerdict.CodiqoFailure.class, verdict).getError();
        assertEquals("opencode is gone", error.getMessage());
        assertEquals(1, error.getSuppressed().length, "the other batch's failure is kept with it");
    }
    /** every failed test is asked about in one fork, which names each by its id, and the outcome gives the test's own name */
    @Test
    void theFailedTestsAreExplainedOnceTheBuildHandsThemOver() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(
                coordinator(1),
                turn -> answered(turn, AnswerTool.TESTS, """
                        {"failures":[{"id":"T2","cause":"other","reason":"no database"},{"id":"T1","cause":"commit","reason":"handle() rejects null"}]}"""));

        ReviewVerdict verdict = reviewer(args(), agents).reviewThenFollowUp(repository, "HEAD", Optional.empty(), Optional.empty(),
                Optional.of(() -> List.of(new FailedTest("a.ServiceTest#handles", "NullPointerException"), new FailedTest("a.StoreTest", "Connection refused"))));

        TestFailures failures = assertInstanceOf(ReviewVerdict.Succeeded.class, verdict).getOutcome().getTestFailures().orElseThrow();
        assertEquals(List.of("a.StoreTest", "a.ServiceTest#handles"), failures.getFailures().stream().map(TestFailures.TestFailure::getTest).toList());
        assertTrue(agents.prompts.get(1).contains("T2 a.StoreTest\nConnection refused"), agents.prompts.get(1));
        assertEquals(3, sessionsTraced().size(), "the coordinator, its reviewer and the fork");
        agents.assertEveryStepRan();
    }
    /** the turns that follow the review share its caller's deadline, so the failed tests' turn waits for no triage batch */
    @Test
    void theFailedTestsAreExplainedBesideTheTriage() throws Exception {
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        ScriptedAgents.Step followUp = turn -> {
            try {
                bothRunning.await(10, TimeUnit.SECONDS);
            } catch (Exception err) {
                throw new IOException("the other turn never started", err);
            }
            if (turn.prompt.contains("a.StoreTest")) {
                return answered(turn, AnswerTool.TESTS, "{\"failures\":[{\"id\":\"T1\",\"cause\":\"other\",\"reason\":\"no database\"}]}");
            }
            return answered(turn, AnswerTool.TRIAGE, verdicts(1));
        };

        ReviewVerdict verdict = reviewer(args(), new ScriptedAgents(coordinator(1), followUp, followUp)).reviewThenFollowUp(repository, "HEAD", Optional.empty(),
                Optional.of(() -> List.of(finding(1))), Optional.of(() -> List.of(new FailedTest("a.StoreTest", "Connection refused"))));

        LocalReviewer.ReviewOutcome outcome = assertInstanceOf(ReviewVerdict.Succeeded.class, verdict).getOutcome();
        assertEquals(1, outcome.getTriage().orElseThrow().getVerdicts().size());
        assertEquals(1, outcome.getTestFailures().orElseThrow().getFailures().size());
        assertEquals(4, sessionsTraced().size(), "the coordinator, its reviewer and both forks");
    }
    @Test
    void aRunWithoutFailedTestsAsksNothing() throws Exception {
        ScriptedAgents agents = new ScriptedAgents(coordinator(1));

        ReviewVerdict verdict = reviewer(args(), agents).reviewThenFollowUp(repository, "HEAD", Optional.empty(), Optional.empty(), Optional.of(List::of));

        assertEquals(Optional.empty(), assertInstanceOf(ReviewVerdict.Succeeded.class, verdict).getOutcome().getTestFailures());
        assertEquals(1, agents.prompts.size());
    }
    private ReviewVerdict triageTogether(ScriptedAgents.Step first, ScriptedAgents.Step second) {
        RunArgs args = args();
        args.setReviewTriageBatch(1);
        args.setReviewTriageParallel(2);
        return reviewer(args, new ScriptedAgents(coordinator(1), first, second))
                .reviewThenFollowUp(repository, "HEAD", Optional.empty(), Optional.of(() -> List.of(finding(1), finding(2))), Optional.empty());
    }
    private ReviewVerdict triageInPairs(ScriptedAgents agents, List<StaticFinding> findings) {
        RunArgs args = args();
        args.setReviewTriageBatch(2);
        args.setReviewTriageParallel(1);
        return reviewer(args, agents).reviewThenFollowUp(repository, "HEAD", Optional.empty(), Optional.of(() -> findings), Optional.empty());
    }
    private ReviewVerdict review(ScriptedAgents agents) {
        return reviewer(args(), agents).reviewThenFollowUp(repository, "HEAD", Optional.of(() -> List.of(UNIT)), Optional.of(() -> List.of(FINDING)), Optional.empty());
    }
    private LocalReviewer reviewer(RunArgs args, ScriptedAgents agents) {
        return new LocalReviewer(args, provider.endpoint(), List.of(), List.of(), Optional.empty(), new NoopLog(), agents);
    }
    private RunArgs args() {
        RunArgs toReturn = new RunArgs();
        toReturn.setReviewTraceDirectory(traces.toFile());
        return toReturn;
    }
    /** the sessions the review's one trace holds */
    private List<JsonNode> sessionsTraced() {
        File[] written = traces.toFile().listFiles();
        assertEquals(1, written.length);
        return mapper.readTree(written[0]).path("sessions").valueStream().toList();
    }
    private static StaticFinding finding(int line) {
        return new StaticFinding("pmd", "GodClass", "warning", "a/Service.java", line, "possible God Class number " + line);
    }
    private static String verdicts(Integer... lines) {
        return Stream.of(lines)
                .map(line -> "{\"tool\":\"pmd\",\"rule\":\"GodClass\",\"file\":\"a/Service.java\",\"line\":" + line + ",\"verdict\":\"harmless\",\"reason\":\"one small class\"}")
                .collect(Collectors.joining(",", "{\"verdicts\":[", "]}"));
    }
    /** a coordinator that starts the given number of reviewers, each of which reviews its area, and then answers */
    private static ScriptedAgents.Step coordinator(int reviewers) {
        return turn -> {
            for (int i = 0; i < reviewers; i++) {
                turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
            }
            turn.answer(AnswerTool.ANSWER, ASSESSMENT);
            return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
        };
    }
    /** two reviewers, the second cut off at its step cap without an answer, after the provider failed a call or not */
    private static ScriptedAgents.Step reviewerCutOff(boolean providerFailed) {
        return turn -> {
            turn.call(turn.startReviewer(), AnswerTool.REVIEW.getToolName(), REVIEW);
            turn.ends(turn.startReviewer(), TurnEnd.Ending.CUT_OFF);
            if (providerFailed) {
                turn.callTheModel();
            }
            turn.answer(AnswerTool.ANSWER, ASSESSMENT);
            return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
        };
    }
    private static TurnEnd answered(ScriptedAgents.Turn turn, AnswerTool tool, String arguments) throws IOException {
        turn.answer(tool, arguments);
        return TurnEnd.Ending.STOPPED_ON_ITS_OWN;
    }
}
