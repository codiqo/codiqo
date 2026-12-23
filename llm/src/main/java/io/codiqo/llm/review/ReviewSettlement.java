package io.codiqo.llm.review;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.function.FailableSupplier;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import com.google.common.collect.Lists;

import lombok.experimental.UtilityClass;

/**
 * Settles a local review into its {@link ReviewVerdict} from what its sessions left behind: how each turn ended, what the
 * answer server holds for each session ({@link ReviewAnswers.AnswerState}) and the provider failures the relay counted
 * ({@link LlmRelay.ProviderCount}). The verdict decides whether the project halts (the provider's failure or Codiqo's) or
 * the commit is excluded (the commit's failure), so every rule that decides it is here and takes plain values: each rule
 * can then be checked case by case without starting OpenCode, the relay or the answer server, and a change to the order
 * the rules apply in is made in one place.
 */
@UtilityClass
public class ReviewSettlement {
    /**
     * A turn the session ended, settled in this order: empty when the session answered through its tool, else the
     * verdict its failure makes ({@link #failureOf}). A session cut off without an answer, at its step cap for one, ends
     * the review unanswered ({@link ReviewVerdict#unanswered}), decided by the provider's failures during this turn alone:
     * the labelling and triage turns run after the coordinator's, and counted over the whole review a
     * single 503 OpenCode retried during the coordinator's turn would make a labelling turn cut off at its step cap the
     * provider's failure, a halt that comes back on every resume when the commit's units are what ran the turn to its cap.
     * The coordinator's turn, during which the reviewers run, spans the whole review up to it, and triage batches that run
     * at the same time count each other's failures.
     *
     * @param tool the name the agents call the session's answer tool by, which a failure names
     */
    public Optional<ReviewVerdict> turn(Session session, String tool, LlmRelay.ProviderCount before, LlmRelay.ProviderCount after) throws IOException {
        Optional<ReviewVerdict> failed = failureOf(session, tool, after);
        if (BooleanUtils.or(new boolean[] { failed.isPresent(), session.getAnswer().isAccepted() })) {
            return failed;
        }
        return Optional.of(unanswered(
                "session " + session.getId() + " was cut off before it called " + tool + ", so it gave no answer",
                after.failedSince(before),
                after));
    }
    /** a turn that did not end within the review timeout, unanswered as a session cut off is, by this turn's failures */
    public ReviewVerdict outOfTime(String sessionId, Duration timeout, LlmRelay.ProviderCount before, LlmRelay.ProviderCount after) {
        return unanswered("session " + sessionId + " did not end its turn within " + timeout, after.failedSince(before), after);
    }
    /**
     * Settles every reviewer's session: empty when each gave its answer. A coordinator that started no reviewer reviewed
     * nothing of the commit, which is the commit's failure; reviewers cut off without an answer left their areas
     * unreviewed ({@link ReviewVerdict#unanswered}), decided by the provider's failures over the whole review, since the
     * parallel reviewers share the relay. Reviewers that failed differently settle the review as the provider's failure
     * when one of them failed on the provider, whatever order OpenCode lists them in: the halt is reported and the commit
     * reviewed again on resume, where an exclusion would leave it unscored over a review the provider broke.
     *
     * @param tool the name the agents call the reviewers' answer tool by, which a failure names
     */
    public Optional<ReviewVerdict> reviewers(List<Session> reviewers, String tool, LlmRelay.ProviderCount count) throws IOException {
        if (CollectionUtils.isEmpty(reviewers)) {
            return Optional.of(ReviewVerdict.commitFailure(new IOException("the coordinator started no reviewer, so nothing of the commit was reviewed"), count.getErrors()));
        }

        List<ReviewVerdict> failures = Lists.newArrayList();
        List<String> unanswered = Lists.newArrayList();
        for (Session reviewer : reviewers) {
            Optional<ReviewVerdict> failed = failureOf(reviewer, tool, count);
            failed.ifPresent(failures::add);
            if (BooleanUtils.or(new boolean[] { failed.isPresent(), reviewer.getAnswer().isAccepted() })) {
                continue;
            }
            unanswered.add(reviewer.getId());
        }
        if (CollectionUtils.isNotEmpty(unanswered)) {
            failures.add(unanswered(
                    unanswered.size() + " of " + reviewers.size() + " reviewer sessions ended without an answer, so their areas went unreviewed: " + unanswered,
                    count.failedSince(LlmRelay.ProviderCount.NONE),
                    count));
        }
        return together(failures);
    }
    /**
     * The one verdict of sessions that ran at the same time and failed: the provider's failure when one of them failed on
     * the provider, whatever their order, else the first. Empty when none failed.
     */
    public Optional<ReviewVerdict> together(List<ReviewVerdict> failures) {
        return failures.stream()
                .filter(ReviewVerdict.ProviderFailure.class::isInstance)
                .findFirst()
                .or(() -> failures.stream().findFirst());
    }
    /**
     * Only the coordinator's answer carries bugs, so a review with bugs submitted after it would have them left out without
     * a word: the review fails on what the commit's agents did instead. Such a review comes from a subagent started in the
     * same response as the answer, from one a later run of the coordinator started after it was woken once more, or from
     * one a labelling or triage fork started, which runs with the coordinator's permissions; it is checked once the
     * coordinator's turn ended and again after the forks' turns. A late review without bugs loses nothing the review
     * reads: a reviewer of the coordinator still has its labels and observations collected with the others.
     */
    public Optional<ReviewVerdict> lateReviews(long withBugs, LlmRelay.ProviderCount count) {
        if (withBugs > 0) {
            return Optional.of(ReviewVerdict.commitFailure(new IOException(withBugs + " reviewer reviews with bugs were submitted after the coordinator's answer, "
                    + "so their bugs were not merged"), count.getErrors()));
        }
        return Optional.empty();
    }
    /**
     * The verdict on a review whose caller stopped waiting for it, settled as a turn that did not end in time is, by what
     * the relay counted over the whole review, once the agents were prompted. Until then no agent can have lost an answer,
     * so a review that ran out of time before it was failed on Codiqo's side, never on the commit.
     */
    public ReviewVerdict abandoned(Exception err, Optional<LlmRelay.ProviderCount> countOncePrompted) {
        if (countOncePrompted.isPresent()) {
            return ReviewVerdict.unanswered(err, countOncePrompted.get().failedSince(LlmRelay.ProviderCount.NONE), countOncePrompted.get().getErrors());
        }
        return new ReviewVerdict.CodiqoFailure(err);
    }
    /**
     * Why a session gave no answer through its tool, settled in this order. An answer Codiqo could not read fails the same
     * way on every later run, so it is the commit's failure whatever the provider did: decided by whether the relay
     * counted a provider error during the review, one retried 429 turned it into a project halt that came back on every
     * resume. An accepted answer stands whatever the turn did after it: the agent's closing sentence is one more call to
     * the model, and a provider error on that call loses nothing. Without one, a turn OpenCode ended with an error fails
     * with that error, a refused call before it included, since the agent never got to correct it; OpenCode retries a
     * provider error itself before it gives a turn up, so the error is final ({@code provider.invalid-output},
     * {@code provider.transport}), and the provider's unless the commit caused it ({@link TurnEnd.Failed#isCausedByTheCommit}).
     * A session whose answer call was turned away because OpenCode could not say whether its subagents were still
     * reviewing failed on Codiqo's side, since the answer it gave was never read. A refused answer is the commit's
     * failure, and so is a turn the model ended on its own without the call: the prose-only answers that failed reviews
     * before answers were tool calls. Empty when the session answered, and when it was cut off without either, at its
     * step cap for one, which its caller settles. The turn is read only when the answer does not settle the session.
     */
    private Optional<ReviewVerdict> failureOf(Session session, String tool, LlmRelay.ProviderCount count) throws IOException {
        ReviewAnswers.AnswerState answer = session.getAnswer();
        if (answer.getUnreadable().isPresent()) {
            IllegalStateException unreadable = answer.getUnreadable().get();
            return Optional.of(ReviewVerdict.commitFailure(new IOException(unreadable.getMessage(), unreadable), count.getErrors()));
        }
        if (answer.isAccepted()) {
            return Optional.empty();
        }

        String sessionId = session.getId();
        return switch (session.lastTurn()) {
            case TurnEnd.Failed turnError -> {
                IOException err = new IOException("session " + sessionId + " ended its turn with " + turnError.getType() + ": " + turnError.getMessage());
                if (turnError.isCausedByTheCommit()) {
                    yield Optional.of(ReviewVerdict.commitFailure(err, count.getErrors()));
                }
                yield Optional.of(ReviewVerdict.providerFailure(err, count.getErrors()));
            }
            case TurnEnd.Ending ending -> uncounted(session, count).or(() -> refusalOf(session, tool, count)).or(() -> switch (ending) {
                case STOPPED_ON_ITS_OWN -> Optional.of(ReviewVerdict.commitFailure(
                        new IOException("session " + sessionId + " ended its turn without calling " + tool + ", so it gave no answer"),
                        count.getErrors()));
                case CUT_OFF -> Optional.empty();
            });
        };
    }
    /**
     * A session whose turn ended without an answer after its last answer call was turned away because OpenCode could not
     * say whether its subagents were still reviewing: Codiqo's failure, whether the turn then stopped or was cut off at its
     * step cap. Without this, a turn the agent ended on its own after that refusal would be the commit's failure and
     * exclude the commit. A turn that ended with an error is settled by that error instead, which names a failing
     * provider, and one that ran out of time is unanswered as any other: the refusal did not end it.
     */
    private Optional<ReviewVerdict> uncounted(Session session, LlmRelay.ProviderCount count) {
        return session.getAnswer().getReviewerCountFailure().map(failed -> new ReviewVerdict.CodiqoFailure(new IOException("session " + session.getId()
                + "'s answer was turned away because OpenCode could not say whether its subagents were still reviewing", failed), count.getErrors()));
    }
    /** a refused answer, which the agent never corrected within its turn, is the commit's failure */
    private Optional<ReviewVerdict> refusalOf(Session session, String tool, LlmRelay.ProviderCount count) {
        return session.getAnswer().getRefusal().map(refused -> ReviewVerdict.commitFailure(
                new IOException("session " + session.getId() + "'s " + tool + " answer was refused: " + refused),
                count.getErrors()));
    }
    private ReviewVerdict unanswered(String why, boolean providerFailed, LlmRelay.ProviderCount count) {
        return ReviewVerdict.unanswered(new IOException(why), providerFailed, count.getErrors());
    }

    /**
     * One session as its turn left it: its id, what the answer server holds for it, and how its last turn ended, which is
     * read from the agents only when the answer does not settle the session.
     */
    public static final class Session extends ImmutableTriple<String, ReviewAnswers.AnswerState, FailableSupplier<TurnEnd, IOException>> {
        public Session(String id, ReviewAnswers.AnswerState answer, FailableSupplier<TurnEnd, IOException> lastTurn) {
            super(id, answer, lastTurn);
        }
        public String getId() {
            return getLeft();
        }
        public ReviewAnswers.AnswerState getAnswer() {
            return getMiddle();
        }
        public TurnEnd lastTurn() throws IOException {
            return getRight().get();
        }
    }
}
