package io.codiqo.llm.review;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.function.FailableFunction;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.time.StopWatch;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Queues;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.review.CodeNavigation;
import lombok.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The review's tools, one {@link AnswerTool} per answer, as the agents call them through their runtime's transport
 * ({@link OpenCodeAnswerServer} for OpenCode). Each answer is read and checked as it is submitted, by the
 * {@link AnswerKind} the review registered for it, and a refused answer is answered with what is wrong, so the agent
 * corrects it within the same turn instead of the review failing after it. An agent gets
 * {@link RunArgs#getReviewAnswerAttempts()} refused calls; after that its answer stays refused and the review fails for
 * it.
 *
 * <p>
 * Every call names the session that made it, which is how an answer is matched to the session that was asked for it: a
 * reviewer's session exists only once the coordinator started it, so any session may answer with a tool registered
 * through {@link #expectFromAnySession}. What the agents read names each tool as their runtime does, which the review
 * is built with.
 */
public final class ReviewAnswers {
    /** the tool the coordinator reads its reviewers' reviews with: a subagent's reply text is only the end of its turn */
    public static final String REVIEWS_TOOL = "reviewer_reports";
    /** the argument of {@link #REVIEWS_TOOL} that asks for the reviewers' unit labels instead of their findings */
    public static final String LABELS_ARGUMENT = "unitLabels";

    private static final String STOPPING = "Refused: the review is being stopped. End your turn.";
    private static final String READ_FAILED = "Your answer could not be read because of an error on Codiqo's side, so the review fails. End your turn.";

    private final int attempts;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Map<String, Slot<?>> slots = Maps.newConcurrentMap();
    private final Map<AnswerTool, AnswerKind<?>> anySession = Maps.newConcurrentMap();
    /** the reviews accepted so far, each with the session that gave it, in the order they arrived */
    private final Queue<Pair<String, JsonNode>> reviews = Queues.newConcurrentLinkedQueue();
    /** how many reviews each session had read when it last called {@link #REVIEWS_TOOL} for the findings */
    private final Map<String, Integer> reviewsRead = Maps.newConcurrentMap();
    /**
     * Set when a call named no session: the agents' runtime does not say who calls, so no answer can be matched to its
     * session and every review would be paid for in full and then fail on a missing answer.
     */
    private final AtomicReference<String> unmatchable = new AtomicReference<>();
    /**
     * The failure to count a session's running reviewers that turned its last answer call away, by session: no fault of
     * the agent's. A later answer call clears it, whatever comes of that one.
     */
    private final Map<String, IOException> reviewerCountFailures = Maps.newConcurrentMap();
    /**
     * How many reviews each coordinator had read when its answer was taken: a review submitted after that never reached
     * the merge. Recorded in the coordinator's own slot, so no slot ever waits on another's lock.
     */
    private final Map<String, Integer> readAtAnswer = Maps.newConcurrentMap();
    /** the coordinator's sub-agents still running, as the review's agents report them; none until the agents are started */
    private final AtomicReference<FailableFunction<String, Set<String>, IOException>> runningSubagents = new AtomicReference<>(_ -> Set.of());
    /** how long a coordinator's answer waits for its reviewers at most: the review's own timeout */
    private final Duration reviewTimeout;
    /** the language's answers about the code the {@link NavigationTool}s ask, when the review has them */
    private final Optional<CodeNavigation> navigation;
    /** the name the agents call a tool by, from the tool's own name ({@link ReviewAgents#calledName}) */
    private final UnaryOperator<String> naming;
    private final Log log;

    /**
     * @param navigation answers the {@link NavigationTool}s, which are listed only when it is given
     * @param naming the name the agents call a tool by, from the tool's own name ({@link ReviewAgents#calledName})
     */
    public ReviewAnswers(RunArgs args, Optional<CodeNavigation> navigation, UnaryOperator<String> naming, Log log) {
        this.navigation = Objects.requireNonNull(navigation);
        this.naming = Objects.requireNonNull(naming);
        this.attempts = Math.max(1, args.getReviewAnswerAttempts());
        this.reviewTimeout = args.getReviewTimeout();
        this.log = Objects.requireNonNull(log);
    }
    /**
     * Every tool the agents may call, by its own name, in the order a runtime offers them: the answer tools, the
     * reviews, and the {@link NavigationTool}s when the review has a navigation.
     */
    public List<ListedTool> tools() {
        List<ListedTool> toReturn = Lists.newArrayList();
        for (AnswerTool tool : AnswerTool.values()) {
            toReturn.add(new ListedTool(tool.getToolName(), tool.getDescription(), tool.inputSchema()));
        }

        ObjectNode reports = mapper.createObjectNode().put("type", "object");
        reports.putObject("properties").putObject(LABELS_ARGUMENT).put("type", "boolean");
        toReturn.add(new ListedTool(REVIEWS_TOOL, "Returns every review your subagents submitted, each with its subagent's sessionID, in the order they arrived: their findings, "
                + "observations and notChecked, which are here only. With unitLabels true it returns only their unitLabels instead.", reports));

        if (navigation.isPresent()) {
            for (NavigationTool tool : NavigationTool.values()) {
                toReturn.add(new ListedTool(tool.getToolName(), tool.getDescription(), NavigationTool.inputSchema()));
            }
        }
        return toReturn;
    }
    /**
     * What one call of a listed tool gets back. A call that names no session is refused, and no answer of the review
     * can be read after it ({@link #state}): without the session, none can be matched to the session that was asked.
     *
     * @param caller the session that made the call, as the agents' runtime names it
     * @param tool the tool's own name, one {@link #tools} lists
     */
    public Reply call(Optional<String> caller, String tool, JsonNode arguments) {
        return caller.map(sessionId -> answer(sessionId, tool, arguments)).orElseGet(() -> unmatched(tool));
    }
    /** asks the session for an answer of the kind, read through its tool as each call arrives */
    public <T> void expect(String sessionId, AnswerKind<T> kind) {
        slots.put(sessionId, new Slot<>(kind));
    }
    /**
     * Where a coordinator's answer learns which of its sub-agents still run: from OpenCode 2.3 a reviewer runs in the
     * background and reports after the coordinator's response ended, so an answer given before then would leave its
     * review out of the merge.
     */
    public void watchReviewers(FailableFunction<String, Set<String>, IOException> running) {
        runningSubagents.set(Objects.requireNonNull(running));
    }
    /** takes an answer of the kind from any session asked for nothing else, each read as its calls arrive */
    public <T> void expectFromAnySession(AnswerKind<T> kind) {
        anySession.put(kind.getTool(), kind);
    }
    /**
     * The answer the session gave, as its kind read it, with the arguments it was read from; empty when no call of
     * the session was accepted. Fails, as Codiqo's failure rather than the agent's, when the session's answer is
     * unreadable ({@link #state}): returned empty instead, it could not be told from an answer the session never gave.
     * {@link ReviewSettlement} settles an unreadable answer from the state, so this fails only a caller that reads an
     * answer settlement did not take.
     */
    public <T> Optional<Accepted<T>> accepted(String sessionId, Class<T> type) {
        state(sessionId).getUnreadable().ifPresent(unreadable -> {
            throw unreadable;
        });
        return Optional.ofNullable(slots.get(sessionId))
                .flatMap(Slot::accepted)
                .map(answer -> new Accepted<>(type.cast(answer.getParsed()), answer.getArguments()));
    }
    /**
     * What the session's answer slot holds now, for {@link ReviewSettlement}. An answer is unreadable, as Codiqo's failure
     * rather than the agent's, when the calls could not be matched to their sessions or a read failed on something
     * other than the answer.
     */
    public AnswerState state(String sessionId) {
        Optional<IllegalStateException> unreadable = Optional.ofNullable(unmatchable.get()).map(IllegalStateException::new);
        Optional<IOException> countFailure = Optional.ofNullable(reviewerCountFailures.get(sessionId));
        return Optional.ofNullable(slots.get(sessionId))
                .map(slot -> slot.state(unreadable, countFailure))
                .orElseGet(() -> new AnswerState(false, unreadable, Optional.empty(), countFailure));
    }
    /**
     * The sessions whose reviews were submitted after the coordinator's answer, which the answer, the one carrier of the
     * review's bugs, left out; each review is the session's {@link #accepted} answer.
     */
    public List<String> reviewersAfterAnswer(String sessionId) {
        return Optional.ofNullable(readAtAnswer.get(sessionId))
                .map(read -> reviews.stream().skip(read).map(Pair::getLeft).toList())
                .orElse(List.of());
    }
    private Reply answer(String sessionId, String toolName, JsonNode arguments) {
        if (REVIEWS_TOOL.equals(toolName)) {
            return reviewsFor(sessionId, arguments.path(LABELS_ARGUMENT).asBoolean(false));
        }
        Optional<NavigationTool> asked = NavigationTool.byToolName(toolName).filter(_ -> navigation.isPresent());
        if (asked.isPresent()) {
            return navigate(sessionId, asked.get(), arguments);
        }

        AnswerTool tool = AnswerTool.byToolName(toolName).orElseThrow(() -> new IllegalArgumentException("unknown tool " + toolName));
        Slot<?> slot = slots.get(sessionId);
        if (BooleanUtils.and(new boolean[] { Objects.isNull(slot), anySession.containsKey(tool) })) {
            slot = slots.computeIfAbsent(sessionId, _ -> new Slot<>(anySession.get(tool)));
        }
        if (Objects.isNull(slot)) {
            return Reply.error("Refused: nobody asked this session for " + calledName(tool) + "; carry on with what you were asked.");
        }
        /**
         * Asked of the agents' runtime before the slot is locked, a slow answer holding up none of its other calls, and
         * only while the slot still takes an answer: one already accepted or out of attempts says so instead.
         */
        if (BooleanUtils.and(new boolean[] { tool == AnswerTool.ANSWER, slot.tool == AnswerTool.ANSWER, slot.isOpen() })) {
            Optional<Reply> refused = awaitReviewers(sessionId, slot);
            if (refused.isPresent()) {
                return refused.get();
            }
        }
        return slot.submit(sessionId, tool, arguments);
    }
    private Reply unmatched(String toolName) {
        String failure = "a call to " + naming.apply(toolName) + " named no calling session, so no answer can be matched to its session";
        unmatchable.compareAndSet(null, failure);
        log.error("review answers: %s", failure);
        return Reply.error("Refused: " + failure + ". End your turn.");
    }
    /**
     * Holds the coordinator's answer while a sub-agent it started still runs without having submitted a review: only the
     * coordinator's answer carries bugs, so an answer taken earlier would leave that review's bugs out of the merge. The
     * hold is inside the call, which OpenCode lets run for 12 hours, and OpenCode delivers a report to a coordinator busy
     * in it without waiting for it, so the hold never waits on itself. Once it ends, an answer given before the
     * coordinator read the reviews that came in meanwhile is refused as any such answer is. A sub-agent that already
     * submitted is not waited for: its closing sentence adds nothing. Two refusals here do not count against the answer's
     * attempts: running out of the review timeout, and OpenCode unable to say which sub-agents run, Codiqo's failure if no
     * later answer is taken ({@link #reviewerCountFailure}). The review timeout is counted from when the answer was asked
     * for, just before the coordinator was prompted, so the hold never outlives the coordinator's turn. An interrupt, as a
     * transport that stops sends its calls ({@link OpenCodeAnswerServer#close}), is the review being stopped, never a
     * failed count. It runs on the call's own thread and holds no slot's lock.
     */
    private Optional<Reply> awaitReviewers(String sessionId, Slot<?> slot) {
        reviewerCountFailures.remove(sessionId);
        try {
            Set<String> waitingFor = stillReviewing(sessionId);
            while (CollectionUtils.isNotEmpty(waitingFor)) {
                if (slot.asked.getDuration().compareTo(reviewTimeout) >= 0) {
                    return Optional.of(Reply.error("Refused: your subagents " + waitingFor + " are still reviewing after " + reviewTimeout
                            + ". Call " + calledName(slot.tool) + " again with your whole answer."));
                }
                Thread.sleep(RunArgs.REVIEW_HOLD_POLL);
                waitingFor = stillReviewing(sessionId);
            }
            return Optional.empty();
        } catch (IOException err) {
            if (Thread.currentThread().isInterrupted()) {
                return Optional.of(Reply.error(STOPPING));
            }
            reviewerCountFailures.put(sessionId, err);
            log.warn("review answers: could not tell whether the subagents of %s are still reviewing, so its answer was turned away: %s", sessionId, err.getMessage());
            return Optional.of(Reply.error("Refused: whether your subagents are still reviewing could not be checked. Call " + calledName(slot.tool)
                    + " again with your whole answer."));
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            return Optional.of(Reply.error(STOPPING));
        }
    }
    /** the session's sub-agents still running that have not submitted a review: those an answer has to wait for */
    private Set<String> stillReviewing(String sessionId) throws IOException {
        return runningSubagents.get().apply(sessionId).stream()
                .filter(child -> Optional.ofNullable(slots.get(child)).filter(Slot::hasAnswer).isEmpty())
                .collect(Collectors.toCollection(Sets::newTreeSet));
    }
    private String calledName(AnswerTool tool) {
        return naming.apply(tool.getToolName());
    }
    /**
     * A question about the code, answered from the language's model of it. Every failure is answered as the tool's error,
     * which the agent reads, and never fails the review: the agent's shell still answers the same question by text.
     */
    private Reply navigate(String sessionId, NavigationTool tool, JsonNode arguments) {
        try {
            return Reply.ok(tool.answer(navigation.get(), arguments));
        } catch (IllegalArgumentException err) {
            return Reply.error(err.getMessage());
        } catch (IOException | RuntimeException err) {
            log.warn("review answers: %s of %s could not answer %s: %s", tool.getToolName(), sessionId, arguments, err.getMessage());
            return Reply.error("No answer: " + err.getMessage() + ". Use grep or read the files instead.");
        }
    }
    /**
     * The reviews for the coordinator, each with the session that gave it, so it can tell which area a review covers.
     * A unit label is the labelling turn's starting point and never the coordinator's, so labels come only when asked
     * for: OpenCode cuts a tool's output at 51,200 bytes by default, and the five reviews of one production commit were
     * 36,000 characters, 21,000 of them labels.
     */
    private Reply reviewsFor(String sessionId, boolean labels) {
        ArrayNode submitted = mapper.createArrayNode();
        for (Pair<String, JsonNode> review : reviews) {
            ObjectNode entry = submitted.addObject().put("sessionID", review.getLeft());
            if (labels) {
                entry.set(LABELS_ARGUMENT, review.getRight().path(LABELS_ARGUMENT));
            } else {
                entry.setAll((ObjectNode) review.getRight());
                entry.remove(LABELS_ARGUMENT);
            }
        }
        if (labels) {
            return Reply.ok(submitted.toString());
        }
        reviewsRead.put(sessionId, submitted.size());
        return Reply.ok(submitted.toString());
    }
    /** an answer its {@link AnswerKind} cannot take, with what is wrong with it in words the agent can act on */
    public static final class RefusedAnswerException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RefusedAnswerException(String problems) {
            super(problems);
        }
    }

    /** what a call gets back: the text the agent reads, and whether the call failed */
    public static final class Reply extends ImmutablePair<String, Boolean> {
        private Reply(String text, boolean error) {
            super(text, error);
        }
        public String getText() {
            return getLeft();
        }
        public boolean isError() {
            return getRight();
        }
        public static Reply ok(String text) {
            return new Reply(text, false);
        }
        public static Reply error(String text) {
            return new Reply(text, true);
        }
    }

    /** a tool the agents may call: its own name, the description they read and the schema of its arguments */
    public static final class ListedTool extends ImmutableTriple<String, String, ObjectNode> {
        public ListedTool(String name, String description, ObjectNode inputSchema) {
            super(name, description, inputSchema);
        }
        public String getName() {
            return getLeft();
        }
        public String getDescription() {
            return getMiddle();
        }
        public ObjectNode getInputSchema() {
            return getRight();
        }
    }

    /**
     * What one session's answer slot holds at one moment: whether a call was accepted as its answer, an answer Codiqo
     * could not read, what was wrong with its last refused call while none was accepted, and the failure to count its
     * running reviewers that turned its last answer call away. {@link ReviewSettlement} decides which of them settles
     * the session.
     */
    @Value
    public static class AnswerState {
        boolean accepted;
        Optional<IllegalStateException> unreadable;
        Optional<String> refusal;
        Optional<IOException> reviewerCountFailure;

        /** taken, or unreadable: once nothing of the turn runs, waiting longer changes neither */
        public boolean isFinal() {
            return BooleanUtils.or(new boolean[] { accepted, unreadable.isPresent() });
        }
    }

    /** an accepted answer as its kind read it, and the arguments, as JSON text, it was read from */
    public static final class Accepted<T> extends ImmutablePair<T, String> {
        public Accepted(T parsed, String arguments) {
            super(parsed, arguments);
        }
        public T getParsed() {
            return getLeft();
        }
        public String getArguments() {
            return getRight();
        }
    }

    /** the answer one session was asked for, and what became of its calls */
    private final class Slot<T> {
        private final AnswerTool tool;
        private final AnswerKind<T> kind;
        private Accepted<T> accepted;
        private int refused;
        private String lastRefusal;
        private RuntimeException failure;
        /** when the session was asked for its answer, from which a coordinator's answer waits at most the review timeout */
        private final StopWatch asked = StopWatch.createStarted();

        private Slot(AnswerKind<T> kind) {
            this.kind = Objects.requireNonNull(kind);
            this.tool = kind.getTool();
        }
        /**
         * The first accepted call is the answer. The subagent tool can continue a reviewer that already answered, and the
         * coordinator did so with no-op prompts ("reply with an empty report") in 6 of 194 production reviews; a later
         * call replacing the first would let such a reply stand for the review.
         *
         * <p>
         * A call to another answer tool than the one asked for, and a coordinator answer given before it read every
         * review, are turned away without counting against the answer's attempts: neither is an answer in the wrong
         * shape. A fork carries the coordinator's prompt, which names the coordinator's tool, and the coordinator is
         * allowed the forks' tools, so either can be called by mistake.
         */
        private synchronized Reply submit(String sessionId, AnswerTool called, JsonNode arguments) {
            if (Objects.nonNull(failure)) {
                return Reply.error(READ_FAILED);
            }
            if (Objects.nonNull(accepted)) {
                log.warn("review answers: session %s called %s again after its answer was accepted; the first answer stands", sessionId, calledName(called));
                return Reply.ok("Your answer was already accepted and is final; this call changed nothing. End your turn.");
            }
            if (refused >= attempts) {
                return Reply.error("Your answer was refused " + refused + " times, so no further call is read and the review fails. End your turn.");
            }
            if (called != tool) {
                return Reply.error("Refused: this turn is answered with " + calledName(tool) + ", not " + calledName(called) + "; call "
                        + calledName(tool) + " with your answer.");
            }
            if (BooleanUtils.and(new boolean[] { tool == AnswerTool.ANSWER, reviews.size() > reviewsRead.getOrDefault(sessionId, 0) })) {
                return Reply.error("Refused: your subagents submitted reviews you have not read. Call " + naming.apply(REVIEWS_TOOL)
                        + ", merge the findings it returns, then call " + calledName(tool) + " again.");
            }
            if (arguments.isObject()) {
                return read(sessionId, arguments);
            }
            return refuse(sessionId, "the arguments are not a JSON object");
        }
        /** whether a call can still be taken as the answer: none accepted yet, attempts left and no failed read */
        private synchronized boolean isOpen() {
            return BooleanUtils.and(new boolean[] { Objects.isNull(failure), Objects.isNull(accepted), refused < attempts });
        }
        /** read by an answer that waits for its reviewers, which holds no slot's lock while it asks */
        private synchronized boolean hasAnswer() {
            return Objects.nonNull(accepted);
        }
        private Reply read(String sessionId, JsonNode arguments) {
            try {
                accepted = new Accepted<>(kind.read(arguments), arguments.toString());
            } catch (RefusedAnswerException err) {
                return refuse(sessionId, err.getMessage());
            } catch (RuntimeException err) {
                /** a read that failed on its own is no fault of the answer: the review fails with this error, never the agent */
                failure = err;
                log.error("review answers: reading the %s answer of session %s failed: %s", calledName(tool), sessionId, err);
                return Reply.error(READ_FAILED);
            }
            if (tool == AnswerTool.REVIEW) {
                reviews.add(Pair.of(sessionId, arguments));
            }
            if (tool == AnswerTool.ANSWER) {
                readAtAnswer.put(sessionId, reviewsRead.getOrDefault(sessionId, 0));
            }
            return Reply.ok("Accepted; your answer is final. End your turn with one short sentence.");
        }
        private Reply refuse(String sessionId, String problems) {
            refused++;
            lastRefusal = problems;
            log.warn("review answers: refused the %s answer of session %s (%d of %d): %s", calledName(tool), sessionId, refused, attempts, problems);
            String next = refused < attempts
                    ? " Correct exactly that and call " + calledName(tool) + " again with your whole answer."
                    : " That was the last call read: the review fails. End your turn.";
            return Reply.error("Refused: " + problems + "." + next);
        }
        private synchronized Optional<Accepted<T>> accepted() {
            return Optional.ofNullable(accepted);
        }
        /** a refusal counts only while no call was accepted: an answer accepted in the end is no refused one */
        private synchronized AnswerState state(Optional<IllegalStateException> unmatched, Optional<IOException> countFailure) {
            Optional<IllegalStateException> unreadable = unmatched.or(() -> Optional.ofNullable(failure)
                    .map(err -> new IllegalStateException("reading the " + calledName(tool) + " answer failed", err)));
            if (Objects.nonNull(accepted)) {
                return new AnswerState(true, unreadable, Optional.empty(), countFailure);
            }
            return new AnswerState(false, unreadable, Optional.ofNullable(lastRefusal), countFailure);
        }
    }
}
