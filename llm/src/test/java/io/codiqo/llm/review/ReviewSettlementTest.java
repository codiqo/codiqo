package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Every rule that turns what a review session left behind into a review verdict, case by case on plain values: the
 * answer the session gave, how its turn ended and what the relay counted. How OpenCode records a turn's end is read by
 * its adapter ({@code TurnTest}), and whole reviews run through scripted agents ({@code LocalReviewTest}).
 */
class ReviewSettlementTest {
    private static final String SESSION = "ses_fork";
    /** the labelling turn's tool and the reviewers' tool, named as the agents call them */
    private static final String LABELS = "codiqo_submit_labels";
    private static final String REVIEW = "codiqo_submit_review";
    private static final String TURN_ERROR = "provider.invalid-output";
    private static final String PROVIDER_ERRORS = "the LLM provider answered 503 once during the review";
    private static final LlmRelay.ProviderCount NONE = LlmRelay.ProviderCount.NONE;
    private static final LlmRelay.ProviderCount ONE_FAILURE = new LlmRelay.ProviderCount(1, Optional.of(PROVIDER_ERRORS));
    private static final ReviewAnswers.AnswerState ANSWERED = new ReviewAnswers.AnswerState(true, Optional.empty(), Optional.empty(), Optional.empty());
    private static final ReviewAnswers.AnswerState SILENT = new ReviewAnswers.AnswerState(false, Optional.empty(), Optional.empty(), Optional.empty());
    private static final ReviewAnswers.AnswerState REFUSED = new ReviewAnswers.AnswerState(false, Optional.empty(), Optional.of("labels: U1 has no label"), Optional.empty());
    private static final ReviewAnswers.AnswerState UNREADABLE = new ReviewAnswers.AnswerState(
            false, Optional.of(new IllegalStateException("reading the codiqo_submit_labels answer failed")), Optional.empty(), Optional.empty());
    private static final ReviewAnswers.AnswerState UNCOUNTED = new ReviewAnswers.AnswerState(
            false, Optional.empty(), Optional.empty(), Optional.of(new IOException("GET /api/session/active answered 500")));

    /** the agent's closing sentence is one more call to the model, and a provider error on that call loses nothing */
    @Test
    void anAcceptedAnswerStandsWhateverTheTurnDidAfterIt() throws Exception {
        assertEquals(Optional.empty(), turn(ANSWERED, providerError(), ONE_FAILURE));
        assertEquals(Optional.empty(), ReviewSettlement.turn(new ReviewSettlement.Session(SESSION, ANSWERED, () -> {
            throw new IOException("the turn is not read once the session answered");
        }), LABELS, NONE, NONE));
    }
    /**
     * An answer Codiqo could not read fails the same way on every later run, so it is the commit's failure whatever the
     * provider did: a retried 429 during the review once turned it into a halt that came back on every resume.
     */
    @Test
    void anAnswerCodiqoCouldNotReadIsTheCommitsFailureWhateverTheProviderDid() throws Exception {
        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, turn(UNREADABLE, providerError(), ONE_FAILURE).orElseThrow());

        assertEquals("reading the codiqo_submit_labels answer failed", failed.getFailure());
        assertSame(UNREADABLE.getUnreadable().orElseThrow(), failed.getError().getCause());
        assertEquals(Optional.of(PROVIDER_ERRORS), failed.getProviderErrors());
        assertInstanceOf(ReviewVerdict.CommitFailure.class, turn(
                new ReviewAnswers.AnswerState(true, UNREADABLE.getUnreadable(), Optional.empty(), Optional.empty()), TurnEnd.Ending.STOPPED_ON_ITS_OWN, NONE).orElseThrow(),
                "calls that cannot be matched to their sessions leave no accepted answer standing");
    }
    @Test
    void aTurnThatEndedWithAnErrorFailsWithItAsTheProviders() throws Exception {
        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, turn(SILENT, providerError(), NONE).orElseThrow());

        assertEquals("session ses_fork ended its turn with provider.invalid-output: stream cut", failed.getFailure());
        assertEquals(ReviewVerdict.RELAY_COUNTED_NONE, failed.getProviderSummary());
    }
    /** a request too large for the model, or content its filter refuses, fails again on every resume */
    @Test
    void aTurnThatFailedOnWhatTheCommitAsksIsTheCommitsFailureWhateverTheProviderDid() throws Exception {
        TurnEnd.Failed commitsError = new TurnEnd.Failed("provider.invalid-request", "prompt is too long", true);

        assertInstanceOf(ReviewVerdict.CommitFailure.class, turn(SILENT, commitsError, ONE_FAILURE).orElseThrow());
    }
    /** the agent never got to correct a refused call when the turn ended with an error */
    @Test
    void aTurnErrorSettlesARefusedAnswerBeforeIt() throws Exception {
        assertInstanceOf(ReviewVerdict.ProviderFailure.class, turn(REFUSED, providerError(), NONE).orElseThrow());
        assertInstanceOf(ReviewVerdict.ProviderFailure.class, turn(UNCOUNTED, providerError(), NONE).orElseThrow(),
                "a turn error names a failing provider, whatever turned its answer away");
    }
    @Test
    void aRefusedAnswerIsTheCommitsFailure() throws Exception {
        for (TurnEnd.Ending ending : TurnEnd.Ending.values()) {
            ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, turn(REFUSED, ending, ONE_FAILURE).orElseThrow());

            assertEquals("session ses_fork's codiqo_submit_labels answer was refused: labels: U1 has no label", failed.getFailure());
        }
    }
    /** the answer it gave was never read, so neither the commit nor the provider failed */
    @Test
    void anAnswerTurnedAwayWhileTheReviewersCouldNotBeCountedIsCodiqosFailure() throws Exception {
        for (TurnEnd.Ending ending : TurnEnd.Ending.values()) {
            ReviewVerdict.CodiqoFailure failed = assertInstanceOf(ReviewVerdict.CodiqoFailure.class, turn(UNCOUNTED, ending, ONE_FAILURE).orElseThrow());

            assertEquals("session ses_fork's answer was turned away because OpenCode could not say whether its subagents were still reviewing", failed.getFailure());
            assertSame(UNCOUNTED.getReviewerCountFailure().orElseThrow(), failed.getError().getCause());
        }
    }
    /** the prose-only answers that failed reviews before: a turn the model ended on its own without the call */
    @Test
    void aTurnThatStoppedWithoutTheCallIsTheCommitsFailure() throws Exception {
        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, turn(SILENT, TurnEnd.Ending.STOPPED_ON_ITS_OWN, ONE_FAILURE).orElseThrow());

        assertEquals("session ses_fork ended its turn without calling codiqo_submit_labels, so it gave no answer", failed.getFailure());
    }
    /** a session cut off at its step cap says nothing of why: the relay's count during its own turn decides */
    @Test
    void aSessionCutOffIsTheProvidersFailureOnlyWhenTheProviderFailedDuringItsTurn() throws Exception {
        ReviewVerdict.CommitFailure unanswered = assertInstanceOf(ReviewVerdict.CommitFailure.class, cutOff(NONE, NONE));
        assertEquals("session ses_fork was cut off before it called codiqo_submit_labels, so it gave no answer", unanswered.getFailure());

        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, cutOff(NONE, ONE_FAILURE));
        assertEquals(PROVIDER_ERRORS, failed.getProviderSummary());

        assertInstanceOf(ReviewVerdict.CommitFailure.class, cutOff(ONE_FAILURE, ONE_FAILURE), "a failure during an earlier step is not this turn's");
    }
    /** a turn that outlives the review timeout is settled like a session cut off, never as Codiqo's failure */
    @Test
    void aTurnThatDidNotEndInTimeIsUnanswered() {
        ReviewVerdict failed = ReviewSettlement.outOfTime(SESSION, Duration.ofMillis(300), NONE, ONE_FAILURE);

        assertEquals("session ses_fork did not end its turn within PT0.3S", assertInstanceOf(ReviewVerdict.ProviderFailure.class, failed).getFailure());
        assertInstanceOf(ReviewVerdict.CommitFailure.class, ReviewSettlement.outOfTime(SESSION, Duration.ofMillis(300), ONE_FAILURE, ONE_FAILURE));
    }
    @Test
    void aCoordinatorThatStartedNoReviewerReviewedNothing() throws Exception {
        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, ReviewSettlement.reviewers(List.of(), REVIEW, ONE_FAILURE).orElseThrow());

        assertEquals("the coordinator started no reviewer, so nothing of the commit was reviewed", failed.getFailure());
    }
    @Test
    void reviewersThatAllAnsweredSettleNothing() throws Exception {
        assertEquals(Optional.empty(), ReviewSettlement.reviewers(List.of(reviewer("ses_r1", ANSWERED, providerError()), reviewer("ses_r2", ANSWERED, TurnEnd.Ending.CUT_OFF)), REVIEW, ONE_FAILURE));
    }
    /** the parallel reviewers share the relay, so a reviewer cut off is decided by the provider's failures over the whole review */
    @Test
    void reviewersCutOffLeaveTheirAreasUnreviewed() throws Exception {
        List<ReviewSettlement.Session> reviewers = List.of(reviewer("ses_r1", ANSWERED, TurnEnd.Ending.STOPPED_ON_ITS_OWN), reviewer("ses_r2", SILENT, TurnEnd.Ending.CUT_OFF));

        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, ReviewSettlement.reviewers(reviewers, REVIEW, ONE_FAILURE).orElseThrow());
        assertEquals("1 of 2 reviewer sessions ended without an answer, so their areas went unreviewed: [ses_r2]", failed.getFailure());

        assertInstanceOf(ReviewVerdict.CommitFailure.class, ReviewSettlement.reviewers(reviewers, REVIEW, NONE).orElseThrow());
    }
    /** the halt is reported and the commit reviewed again on resume, whatever order OpenCode lists the reviewers in */
    @Test
    void aReviewerThatFailedOnTheProviderSettlesTheReviewersAsTheProviders() throws Exception {
        ReviewSettlement.Session refused = reviewer("ses_r1", REFUSED, TurnEnd.Ending.STOPPED_ON_ITS_OWN);
        ReviewSettlement.Session providers = reviewer("ses_r2", SILENT, providerError());

        assertInstanceOf(ReviewVerdict.ProviderFailure.class, ReviewSettlement.reviewers(List.of(refused, providers), REVIEW, NONE).orElseThrow());
        assertInstanceOf(ReviewVerdict.ProviderFailure.class, ReviewSettlement.reviewers(List.of(providers, refused), REVIEW, NONE).orElseThrow());
        assertInstanceOf(ReviewVerdict.CommitFailure.class, ReviewSettlement.reviewers(List.of(refused, reviewer("ses_r3", UNREADABLE, providerError())), REVIEW, ONE_FAILURE).orElseThrow());
    }
    /** only the coordinator's answer carries bugs, so a review with bugs submitted after it would lose them without a word */
    @Test
    void lateReviewsWithBugsAreTheCommitsFailure() {
        assertEquals(Optional.empty(), ReviewSettlement.lateReviews(0, ONE_FAILURE));

        ReviewVerdict.CommitFailure failed = assertInstanceOf(ReviewVerdict.CommitFailure.class, ReviewSettlement.lateReviews(2, ONE_FAILURE).orElseThrow());
        assertEquals("2 reviewer reviews with bugs were submitted after the coordinator's answer, so their bugs were not merged", failed.getFailure());
        assertEquals(Optional.of(PROVIDER_ERRORS), failed.getProviderErrors());
    }
    /** a review whose caller stopped waiting for it before any agent was prompted can have lost no answer */
    @Test
    void aReviewAbandonedBeforeItsAgentsWerePromptedIsCodiqosFailure() {
        assertInstanceOf(ReviewVerdict.CodiqoFailure.class, ReviewSettlement.abandoned(new IOException("local review did not finish within PT7H31M"), Optional.empty()));
    }
    /** once the agents were prompted, a review its caller stopped waiting for is unanswered, by the whole review's count */
    @Test
    void aReviewAbandonedAfterItsAgentsWerePromptedIsUnanswered() {
        IOException timedOut = new IOException("local review did not finish within PT7H31M");

        ReviewVerdict.ProviderFailure failed = assertInstanceOf(ReviewVerdict.ProviderFailure.class, ReviewSettlement.abandoned(timedOut, Optional.of(ONE_FAILURE)));
        assertSame(timedOut, failed.getError());
        assertEquals(PROVIDER_ERRORS, failed.getProviderSummary());

        assertInstanceOf(ReviewVerdict.CommitFailure.class, ReviewSettlement.abandoned(timedOut, Optional.of(NONE)));
    }
    /** a labelling turn that ended as given, with the relay counting the given failures from before the turn to after it */
    private static Optional<ReviewVerdict> turn(ReviewAnswers.AnswerState answer, TurnEnd end, LlmRelay.ProviderCount after) throws IOException {
        return ReviewSettlement.turn(new ReviewSettlement.Session(SESSION, answer, () -> end), LABELS, NONE, after);
    }
    private static ReviewVerdict cutOff(LlmRelay.ProviderCount before, LlmRelay.ProviderCount after) throws IOException {
        return ReviewSettlement.turn(new ReviewSettlement.Session(SESSION, SILENT, () -> TurnEnd.Ending.CUT_OFF), LABELS, before, after).orElseThrow();
    }
    private static ReviewSettlement.Session reviewer(String id, ReviewAnswers.AnswerState answer, TurnEnd end) {
        return new ReviewSettlement.Session(id, answer, () -> end);
    }
    private static TurnEnd.Failed providerError() {
        return new TurnEnd.Failed(TURN_ERROR, "stream cut", false);
    }
}
