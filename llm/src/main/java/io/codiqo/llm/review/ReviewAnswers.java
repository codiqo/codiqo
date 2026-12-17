package io.codiqo.llm.review;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.function.FailableFunction;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.time.StopWatch;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;
import com.google.common.collect.Queues;
import com.google.common.collect.Sets;
import com.sun.net.httpserver.HttpExchange;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.review.CodeNavigation;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import lombok.Value;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The loop back MCP server the review's agents give their answers to, one {@link AnswerTool} per answer. Each answer is
 * read and checked as it is submitted, by the reader the review registered for it, and a refused answer is answered
 * with what is wrong, so the agent corrects it within the same turn instead of the review failing after it. An agent
 * gets {@link RunArgs#getReviewAnswerAttempts()} refused calls; after that its answer stays refused and the review
 * fails for it.
 *
 * <p>
 * OpenCode 2.1 names the calling session in every call's {@code _meta} ({@link #SESSION_META}, checked on 2.1.1 and
 * 2.1.2), which is how an answer is matched to the session that was asked for it: a reviewer's session exists only once
 * the coordinator started it, so any session may answer with a tool registered through {@link #expectFromAnySession}.
 * Only what OpenCode sends is served: JSON-RPC requests over POST, each answered with JSON, never an event stream.
 */
public final class ReviewAnswers implements AutoCloseable {
    /** the server's name in OpenCode's configuration, which OpenCode puts in front of every tool name it offers */
    public static final String SERVER = "codiqo";
    public static final String PATH = "/mcp";
    /** the tool the coordinator reads its reviewers' reviews with: a subagent's reply text is only the end of its turn */
    public static final String REVIEWS_TOOL = "reviewer_reports";
    /** the argument of {@link #REVIEWS_TOOL} that asks for the reviewers' unit labels instead of their findings */
    public static final String LABELS_ARGUMENT = "unitLabels";

    /** where OpenCode 2.1 names the calling session of an MCP call, the one a scripted agent of a test names too */
    @VisibleForTesting
    public static final String SESSION_META = "ai.opencode/sessionID";

    private static final String DEFAULT_PROTOCOL = "2025-06-18";
    private static final String JSONRPC_VERSION = "2.0";
    private static final int PARSE_ERROR = -32700;
    private static final int METHOD_NOT_FOUND = -32601;
    private static final int INVALID_PARAMS = -32602;
    private static final String STOPPING = "Refused: the review is being stopped. End your turn.";
    private static final String READ_FAILED = "Your answer could not be read because of an error on Codiqo's side, so the review fails. End your turn.";

    private final LoopbackServer loopback;
    private final int attempts;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Map<String, Slot<?>> slots = Maps.newConcurrentMap();
    private final Map<AnswerTool, AnswerReader<?>> anySession = Maps.newConcurrentMap();
    /** the reviews accepted so far, each with the session that gave it, in the order they arrived */
    private final Queue<Pair<String, JsonNode>> reviews = Queues.newConcurrentLinkedQueue();
    /** how many reviews each session had read when it last called {@link #REVIEWS_TOOL} for the findings */
    private final Map<String, Integer> reviewsRead = Maps.newConcurrentMap();
    /**
     * Set when a call named no session: the OpenCode in use does not say who calls, so no answer can be matched to its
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
    private final Log log;

    private ReviewAnswers(LoopbackServer loopback, RunArgs args, Optional<CodeNavigation> navigation, Log log) {
        this.loopback = Objects.requireNonNull(loopback);
        this.navigation = Objects.requireNonNull(navigation);
        this.attempts = Math.max(1, args.getReviewAnswerAttempts());
        this.reviewTimeout = args.getReviewTimeout();
        this.log = Objects.requireNonNull(log);
    }
    public Endpoint endpoint() {
        return new Endpoint(RunArgs.loopbackUrl(loopback.getPort()).encodedPath(PATH).build().toString(), loopback.getSecret());
    }
    /** asks the session for its answer through the tool, read by the reader as each call arrives */
    public <T> void expect(String sessionId, AnswerTool tool, AnswerReader<T> reader) {
        slots.put(sessionId, new Slot<>(tool, reader));
    }
    /**
     * Where a coordinator's answer learns which of its sub-agents still run: from OpenCode 2.3 a reviewer runs in the
     * background and reports after the coordinator's response ended, so an answer given before then would leave its
     * review out of the merge.
     */
    public void watchReviewers(FailableFunction<String, Set<String>, IOException> running) {
        runningSubagents.set(Objects.requireNonNull(running));
    }
    /** takes the tool's answer from any session asked for nothing else, each read by the reader as its calls arrive */
    public <T> void expectFromAnySession(AnswerTool tool, AnswerReader<T> reader) {
        anySession.put(tool, reader);
    }
    /**
     * The answer the session gave, as its reader read it, with the arguments it was read from; empty when no call of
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
     * rather than the agent's, when the calls could not be matched to their sessions or a reader failed on something
     * other than the answer.
     */
    public AnswerState state(String sessionId) {
        Optional<IllegalStateException> unreadable = Optional.ofNullable(unmatchable.get()).map(IllegalStateException::new);
        Optional<IOException> countFailure = Optional.ofNullable(reviewerCountFailures.get(sessionId));
        return Optional.ofNullable(slots.get(sessionId))
                .map(slot -> slot.state(unreadable, countFailure))
                .orElseGet(() -> new AnswerState(false, unreadable, Optional.empty(), countFailure));
    }
    /** the reviews submitted after the coordinator's answer, which the answer, the one carrier of the review's bugs, left out */
    public List<JsonNode> reviewsAfterAnswer(String sessionId) {
        return Optional.ofNullable(readAtAnswer.get(sessionId))
                .map(read -> reviews.stream().skip(read).map(Pair::getRight).toList())
                .orElse(List.of());
    }
    /** what one call of a tool gets back, as {@code tools/call} answers it once the calling session is known */
    @VisibleForTesting
    public ObjectNode answerCall(String sessionId, String toolName, JsonNode arguments) {
        if (REVIEWS_TOOL.equals(toolName)) {
            return reviewsFor(sessionId, arguments.path(LABELS_ARGUMENT).asBoolean(false));
        }

        AnswerTool tool = AnswerTool.byToolName(toolName).orElseThrow(() -> new IllegalArgumentException("unknown tool " + toolName));
        Slot<?> slot = slots.get(sessionId);
        if (BooleanUtils.and(new boolean[] { Objects.isNull(slot), anySession.containsKey(tool) })) {
            slot = slots.computeIfAbsent(sessionId, _ -> new Slot<>(tool, anySession.get(tool)));
        }
        if (Objects.isNull(slot)) {
            return toolResult("Refused: nobody asked this session for " + tool.getOpenCodeName() + "; carry on with what you were asked.", true);
        }
        /**
         * Asked of OpenCode before the slot is locked, a slow answer holding up none of its other calls, and only while
         * the slot still takes an answer: one already accepted or out of attempts says so instead.
         */
        if (BooleanUtils.and(new boolean[] { tool == AnswerTool.ANSWER, slot.tool == AnswerTool.ANSWER, slot.isOpen() })) {
            Optional<ObjectNode> refused = awaitReviewers(sessionId, slot);
            if (refused.isPresent()) {
                return refused.get();
            }
        }
        return slot.submit(sessionId, tool, arguments);
    }
    @Override
    public void close() {
        loopback.close();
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
     * for, just before the coordinator was prompted, so the hold never outlives the coordinator's turn. An interrupt, as
     * {@link #close} sends, is the review being stopped, never a failed count. It runs on the call's own thread and holds
     * no slot's lock.
     */
    private Optional<ObjectNode> awaitReviewers(String sessionId, Slot<?> slot) {
        reviewerCountFailures.remove(sessionId);
        try {
            Set<String> waitingFor = stillReviewing(sessionId);
            while (CollectionUtils.isNotEmpty(waitingFor)) {
                if (slot.asked.getDuration().compareTo(reviewTimeout) >= 0) {
                    return Optional.of(toolResult("Refused: your subagents " + waitingFor + " are still reviewing after " + reviewTimeout
                            + ". Call " + slot.tool.getOpenCodeName() + " again with your whole answer.", true));
                }
                Thread.sleep(RunArgs.REVIEW_HOLD_POLL);
                waitingFor = stillReviewing(sessionId);
            }
            return Optional.empty();
        } catch (IOException err) {
            if (Thread.currentThread().isInterrupted()) {
                return Optional.of(toolResult(STOPPING, true));
            }
            reviewerCountFailures.put(sessionId, err);
            log.warn("review answers: could not tell whether the subagents of %s are still reviewing, so its answer was turned away: %s", sessionId, err.getMessage());
            return Optional.of(toolResult("Refused: whether your subagents are still reviewing could not be checked. Call " + slot.tool.getOpenCodeName()
                    + " again with your whole answer.", true));
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            return Optional.of(toolResult(STOPPING, true));
        }
    }
    /** the session's sub-agents still running that have not submitted a review: those an answer has to wait for */
    private Set<String> stillReviewing(String sessionId) throws IOException {
        return runningSubagents.get().apply(sessionId).stream()
                .filter(child -> Optional.ofNullable(slots.get(child)).filter(Slot::hasAnswer).isEmpty())
                .collect(Collectors.toCollection(Sets::newTreeSet));
    }
    private void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (loopback.isAuthorized(exchange)) {
                if (HttpMethod.POST.name().equals(exchange.getRequestMethod())) {
                    if (PATH.equals(exchange.getRequestURI().getRawPath())) {
                        answer(exchange);
                    } else {
                        respond(exchange, HttpResponseStatus.NOT_FOUND.code(), null);
                    }
                } else {
                    /** the event stream a GET would open carries nothing here, and the MCP transport answers it with 405 */
                    exchange.getResponseHeaders().set(HttpHeaderNames.ALLOW.toString(), HttpMethod.POST.name());
                    respond(exchange, HttpResponseStatus.METHOD_NOT_ALLOWED.code(), null);
                }
            } else {
                respond(exchange, HttpResponseStatus.UNAUTHORIZED.code(), null);
            }
        }
    }
    private void answer(HttpExchange exchange) throws IOException {
        JsonNode request;
        try {
            request = mapper.readTree(exchange.getRequestBody());
        } catch (JacksonException err) {
            respond(exchange, HttpResponseStatus.BAD_REQUEST.code(), error(mapper.nullNode(), PARSE_ERROR, "not a JSON-RPC message: " + err.getOriginalMessage()));
            return;
        }
        if (request.has("id")) {
            respond(exchange, HttpResponseStatus.OK.code(), response(request));
        } else {
            /** a notification ("notifications/initialized") or a response, neither of which is answered */
            respond(exchange, HttpResponseStatus.ACCEPTED.code(), null);
        }
    }
    private ObjectNode response(JsonNode request) {
        JsonNode id = request.get("id");
        JsonNode params = request.path("params");
        String method = request.path("method").asString();
        return switch (method) {
            case "initialize" -> result(id, initialized(params));
            case "ping" -> result(id, mapper.createObjectNode());
            case "tools/list" -> result(id, tools());
            case "tools/call" -> call(id, params);
            default -> error(id, METHOD_NOT_FOUND, "unknown method " + method);
        };
    }
    private ObjectNode initialized(JsonNode params) {
        ObjectNode toReturn = mapper.createObjectNode();
        toReturn.put("protocolVersion", StringUtils.defaultIfBlank(params.path("protocolVersion").asString(), DEFAULT_PROTOCOL));
        toReturn.putObject("capabilities").putObject("tools").put("listChanged", false);
        toReturn.putObject("serverInfo").put("name", SERVER).put("version", "1");
        return toReturn;
    }
    private ObjectNode tools() {
        ObjectNode toReturn = mapper.createObjectNode();
        ArrayNode tools = toReturn.putArray("tools");
        for (AnswerTool tool : AnswerTool.values()) {
            ObjectNode listed = tools.addObject().put("name", tool.getToolName()).put("description", tool.getDescription());
            listed.set("inputSchema", tool.inputSchema());
        }
        ObjectNode reports = tools.addObject()
                .put("name", REVIEWS_TOOL)
                .put("description", "Returns every review your subagents submitted, each with its subagent's sessionID, in the order they arrived: their findings, "
                        + "observations and notChecked, which are here only. With unitLabels true it returns only their unitLabels instead.");
        ObjectNode schema = reports.putObject("inputSchema").put("type", "object");
        schema.putObject("properties").putObject(LABELS_ARGUMENT).put("type", "boolean");

        if (navigation.isPresent()) {
            for (NavigationTool tool : NavigationTool.values()) {
                tools.addObject().put("name", tool.getToolName()).put("description", tool.getDescription()).set("inputSchema", NavigationTool.inputSchema());
            }
        }
        return toReturn;
    }
    private ObjectNode call(JsonNode id, JsonNode params) {
        String name = params.path("name").asString();
        String sessionId = params.path("_meta").path(SESSION_META).asString();
        if (StringUtils.isBlank(sessionId)) {
            String failure = "OpenCode named no calling session in _meta[" + SESSION_META + "] of a call to " + name + ", so no answer can be matched to its session";
            unmatchable.compareAndSet(null, failure);
            log.error("review answers: %s", failure);
            return error(id, INVALID_PARAMS, failure);
        }
        if (BooleanUtils.or(new boolean[] { REVIEWS_TOOL.equals(name), AnswerTool.byToolName(name).isPresent() })) {
            return result(id, answerCall(sessionId, name, params.path("arguments")));
        }
        Optional<NavigationTool> asked = NavigationTool.byToolName(name).filter(_ -> navigation.isPresent());
        if (asked.isPresent()) {
            return result(id, navigate(sessionId, asked.get(), params.path("arguments")));
        }
        return error(id, INVALID_PARAMS, "unknown tool " + name);
    }
    /**
     * A question about the code, answered from the language's model of it. Every failure is answered as the tool's error,
     * which the agent reads, and never fails the review: the agent's shell still answers the same question by text.
     */
    private ObjectNode navigate(String sessionId, NavigationTool tool, JsonNode arguments) {
        try {
            return toolResult(tool.answer(navigation.get(), arguments), false);
        } catch (IllegalArgumentException err) {
            return toolResult(err.getMessage(), true);
        } catch (IOException | RuntimeException err) {
            log.warn("review answers: %s of %s could not answer %s: %s", tool.getToolName(), sessionId, arguments, err.getMessage());
            return toolResult("No answer: " + err.getMessage() + ". Use grep or read the files instead.", true);
        }
    }
    /**
     * The reviews for the coordinator, each with the session that gave it, so it can tell which area a review covers.
     * A unit label is the labelling turn's starting point and never the coordinator's, so labels come only when asked
     * for: OpenCode cuts a tool's output at 51,200 bytes by default, and the five reviews of one production commit were
     * 36,000 characters, 21,000 of them labels.
     */
    private ObjectNode reviewsFor(String sessionId, boolean labels) {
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
            return toolResult(submitted.toString(), false);
        }
        reviewsRead.put(sessionId, submitted.size());
        return toolResult(submitted.toString(), false);
    }
    private ObjectNode toolResult(String text, boolean isError) {
        ObjectNode toReturn = mapper.createObjectNode();
        toReturn.putArray("content").addObject().put("type", "text").put("text", text);
        toReturn.put("isError", isError);
        return toReturn;
    }
    private ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode toReturn = mapper.createObjectNode().put("jsonrpc", JSONRPC_VERSION);
        toReturn.set("id", id);
        toReturn.set("result", result);
        return toReturn;
    }
    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode toReturn = mapper.createObjectNode().put("jsonrpc", JSONRPC_VERSION);
        toReturn.set("id", id);
        toReturn.putObject("error").put("code", code).put("message", message);
        return toReturn;
    }
    private void respond(HttpExchange exchange, int status, JsonNode body) throws IOException {
        if (Objects.isNull(body)) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set(HttpHeaderNames.CONTENT_TYPE.toString(), HttpHeaderValues.APPLICATION_JSON.toString());
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
    /** the name an agent calls a tool of this server by: OpenCode puts the server's name in front of every tool name it offers */
    public static String openCodeName(String toolName) {
        return SERVER + "_" + toolName;
    }
    public static ReviewAnswers start(RunArgs args, Log log) throws IOException {
        return start(args, Optional.empty(), log);
    }
    /** @param navigation answers the {@link NavigationTool}s, which are listed only when it is given */
    public static ReviewAnswers start(RunArgs args, Optional<CodeNavigation> navigation, Log log) throws IOException {
        LoopbackServer loopback = LoopbackServer.create();
        ReviewAnswers toReturn = new ReviewAnswers(loopback, args, navigation, log);
        loopback.serve(PATH, toReturn::serve);
        return toReturn;
    }
    /**
     * What a model reads to correct its answer: Jackson's message with the path to the value it is about, written the
     * way the answer's own fields are ({@code unitLabels[2].category}), never the Java classes the path runs through.
     */
    private static String describe(JacksonException err) {
        String path = err.getPath().stream()
                .map(step -> Objects.nonNull(step.getPropertyName()) ? "." + step.getPropertyName() : "[" + step.getIndex() + "]")
                .collect(Collectors.joining());
        if (StringUtils.isEmpty(path)) {
            return err.getOriginalMessage();
        }
        return Strings.CS.removeStart(path, ".") + ": " + err.getOriginalMessage();
    }

    /** reads a call's arguments into an answer, or names what keeps them from being one */
    @FunctionalInterface
    public interface AnswerReader<T> {
        /** @throws JacksonException or {@link RefusedAnswerException} when the arguments are not an answer the review can take */
        T read(JsonNode arguments);
    }

    /** an answer a reader cannot take, with what is wrong with it in words the agent can act on */
    public static final class RefusedAnswerException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RefusedAnswerException(String problems) {
            super(problems);
        }
    }

    /** where the agents reach the answers: the URL OpenCode is configured with and the secret it presents */
    public static final class Endpoint extends ImmutablePair<String, String> {
        public Endpoint(String url, String secret) {
            super(url, secret);
        }
        public String getUrl() {
            return getLeft();
        }
        public String getSecret() {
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

    /** an accepted answer as its reader read it, and the arguments, as JSON text, it was read from */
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
        private final AnswerReader<T> reader;
        private Accepted<T> accepted;
        private int refused;
        private String lastRefusal;
        private RuntimeException failure;
        /** when the session was asked for its answer, from which a coordinator's answer waits at most the review timeout */
        private final StopWatch asked = StopWatch.createStarted();

        private Slot(AnswerTool tool, AnswerReader<T> reader) {
            this.tool = Objects.requireNonNull(tool);
            this.reader = Objects.requireNonNull(reader);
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
        private synchronized ObjectNode submit(String sessionId, AnswerTool called, JsonNode arguments) {
            if (Objects.nonNull(failure)) {
                return toolResult(READ_FAILED, true);
            }
            if (Objects.nonNull(accepted)) {
                log.warn("review answers: session %s called %s again after its answer was accepted; the first answer stands", sessionId, called.getOpenCodeName());
                return toolResult("Your answer was already accepted and is final; this call changed nothing. End your turn.", false);
            }
            if (refused >= attempts) {
                return toolResult("Your answer was refused " + refused + " times, so no further call is read and the review fails. End your turn.", true);
            }
            if (called != tool) {
                return toolResult("Refused: this turn is answered with " + tool.getOpenCodeName() + ", not " + called.getOpenCodeName() + "; call "
                        + tool.getOpenCodeName() + " with your answer.", true);
            }
            if (BooleanUtils.and(new boolean[] { tool == AnswerTool.ANSWER, reviews.size() > reviewsRead.getOrDefault(sessionId, 0) })) {
                return toolResult("Refused: your subagents submitted reviews you have not read. Call " + openCodeName(REVIEWS_TOOL)
                        + ", merge the findings it returns, then call " + tool.getOpenCodeName() + " again.", true);
            }
            if (arguments.isObject()) {
                return read(sessionId, arguments);
            }
            return refuse(sessionId, "the arguments are not a JSON object");
        }
        /** whether a call can still be taken as the answer: none accepted yet, attempts left and no reader failure */
        private synchronized boolean isOpen() {
            return BooleanUtils.and(new boolean[] { Objects.isNull(failure), Objects.isNull(accepted), refused < attempts });
        }
        /** read by an answer that waits for its reviewers, which holds no slot's lock while it asks */
        private synchronized boolean hasAnswer() {
            return Objects.nonNull(accepted);
        }
        private ObjectNode read(String sessionId, JsonNode arguments) {
            try {
                accepted = new Accepted<>(reader.read(arguments), arguments.toString());
            } catch (JacksonException err) {
                return refuse(sessionId, describe(err));
            } catch (RefusedAnswerException err) {
                return refuse(sessionId, err.getMessage());
            } catch (RuntimeException err) {
                /** a reader that failed on its own is no fault of the answer: the review fails with this error, never the agent */
                failure = err;
                log.error("review answers: reading the %s answer of session %s failed: %s", tool.getOpenCodeName(), sessionId, err);
                return toolResult(READ_FAILED, true);
            }
            if (tool == AnswerTool.REVIEW) {
                reviews.add(Pair.of(sessionId, arguments));
            }
            if (tool == AnswerTool.ANSWER) {
                readAtAnswer.put(sessionId, reviewsRead.getOrDefault(sessionId, 0));
            }
            return toolResult("Accepted; your answer is final. End your turn with one short sentence.", false);
        }
        private ObjectNode refuse(String sessionId, String problems) {
            refused++;
            lastRefusal = problems;
            log.warn("review answers: refused the %s answer of session %s (%d of %d): %s", tool.getOpenCodeName(), sessionId, refused, attempts, problems);
            String next = refused < attempts
                    ? " Correct exactly that and call " + tool.getOpenCodeName() + " again with your whole answer."
                    : " That was the last call read: the review fails. End your turn.";
            return toolResult("Refused: " + problems + "." + next, true);
        }
        private synchronized Optional<Accepted<T>> accepted() {
            return Optional.ofNullable(accepted);
        }
        /** a refusal counts only while no call was accepted: an answer accepted in the end is no refused one */
        private synchronized AnswerState state(Optional<IllegalStateException> unmatched, Optional<IOException> countFailure) {
            Optional<IllegalStateException> unreadable = unmatched.or(() -> Optional.ofNullable(failure)
                    .map(err -> new IllegalStateException("reading the " + tool.getOpenCodeName() + " answer failed", err)));
            if (Objects.nonNull(accepted)) {
                return new AnswerState(true, unreadable, Optional.empty(), countFailure);
            }
            return new AnswerState(false, unreadable, Optional.ofNullable(lastRefusal), countFailure);
        }
    }
}
