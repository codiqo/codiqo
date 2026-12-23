package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.Lists;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.codiqo.api.RunArgs;
import io.codiqo.llm.NoopLog;
import io.netty.handler.codec.http.HttpResponseStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * How OpenCode records the end of a turn, as its adapter ({@link OpenCodeSessions}) reads it over OpenCode's HTTP API. A
 * turn is sent once. OpenCode records a turn it gave up as idle, its newest assistant message finished with
 * {@code error}; the adapter reads that error, and which of its types the commit causes, rather than prompting the turn
 * again. A turn that outlives the review timeout is told apart here from a wait that failed sooner. The verdict each end
 * makes is {@link ReviewSettlement}'s ({@code ReviewSettlementTest}).
 */
class TurnTest {
    private static final String SESSION = "ses_coordinator";
    private static final String PROMPT = "Review commit 1a2b3c of this repository.";
    private static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration TURN_TIMEOUT = Duration.ofMillis(300);

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final List<String> prompts = Lists.newCopyOnWriteArrayList();
    /** held by a turn that does not end, until the test is over */
    private final CountDownLatch turnEnds = new CountDownLatch(1);
    private HttpServer server;
    private String url;
    /** the error type the turn ends with, or none for a turn that ended on its own */
    private Optional<String> error = Optional.empty();
    /** a turn cut off at its step cap: its last message neither stopped on its own nor failed */
    private boolean cutOff;
    private boolean endless;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        url = RunArgs.loopbackUrl(server.getAddress().getPort()).build().toString();
    }
    @AfterEach
    void stop() {
        turnEnds.countDown();
        server.stop(0);
    }
    /** OpenCode's fork copies the forked session's messages with their original times, which the trace holds already */
    @Test
    void aForksTraceHoldsOnlyWhatTheForkAdded() {
        JsonNodeFactory json = JsonNodeFactory.instance;
        JsonNode fork = json.objectNode().set("time", json.objectNode().put("created", 100));
        JsonNode copied = json.objectNode().put("id", "copied").set("time", json.objectNode().put("created", 99));
        JsonNode own = json.objectNode().put("id", "own").set("time", json.objectNode().put("created", 100));
        JsonNode undated = json.objectNode().put("id", "undated");

        assertEquals(List.of(own, undated), OpenCodeSessions.ownMessages(fork, List.of(copied, own, undated)));
    }
    @Test
    void aTurnIsSentOnce() throws Exception {
        assertEquals(TurnEnd.Ending.STOPPED_ON_ITS_OWN, turn(new RunArgs(), CLIENT_TIMEOUT));
        assertEquals(List.of(PROMPT), prompts);
    }
    @Test
    void aTurnThatEndedWithAnErrorIsReadWithIt() throws Exception {
        error = Optional.of("provider.invalid-output");

        TurnEnd.Failed failed = assertInstanceOf(TurnEnd.Failed.class, turn(new RunArgs(), CLIENT_TIMEOUT));

        assertEquals("provider.invalid-output", failed.getType());
        assertEquals("stream cut", failed.getMessage());
        assertFalse(failed.isCausedByTheCommit());
        assertEquals(List.of(PROMPT), prompts, "the turn is not prompted again");
    }
    /**
     * Every type OpenCode 2.5.1 ends a turn with other than the two the commit causes, plus one no version has yet: each
     * halts the project, so the commit is reviewed again on resume rather than silently excluded. The types are those of
     * its session/to-session-error.ts, which provider.chatgpt-workspace-limit joined in 2.4.0 and provider.go-access in
     * 2.4.6, those its runner records itself (aborted and tool.result-missing in session/runner/step.ts, output-limit in
     * session/runner/llm.ts once an answer is still cut at the output limit after two continuations, aborted again in
     * session/execution/restart.ts) and those of session/compaction.ts. An exhausted quota (provider.quota) excluded 28
     * commits of one project when only the listed types halted.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "provider.auth", "provider.budget-limit", "provider.chatgpt-limit", "provider.chatgpt-workspace-limit",
            "provider.free-limit", "provider.go-access", "provider.go-limit",
            "provider.internal", "provider.invalid-output", "provider.model-budget-limit", "provider.no-route",
            "provider.quota", "provider.rate-limit", "provider.timeout", "provider.transport", "provider.unknown",
            "provider.unsupported-operation", "permission.rejected", "tool.execution", "tool.result-missing", "aborted",
            "output-limit", "compaction.failed", "compaction.interrupted", "compaction.unavailable", "unknown",
            "provider.added-in-a-later-version" })
    void aTurnThatFailedOnAnythingButTheCommitIsNotTheCommits(String type) throws Exception {
        error = Optional.of(type);

        assertFalse(assertInstanceOf(TurnEnd.Failed.class, turn(new RunArgs(), CLIENT_TIMEOUT)).isCausedByTheCommit());
    }
    /** a request too large for the model, or content its filter refuses, fails again on every resume: the commit is excluded */
    @ParameterizedTest
    @ValueSource(strings = { "provider.invalid-request", "provider.content-filter" })
    void aTurnThatFailedOnWhatTheCommitAsksIsTheCommits(String type) throws Exception {
        error = Optional.of(type);

        assertTrue(assertInstanceOf(TurnEnd.Failed.class, turn(new RunArgs(), CLIENT_TIMEOUT)).isCausedByTheCommit());
    }
    /** a session cut off at its step cap says nothing of why it stopped */
    @Test
    void aSessionCutOffIsReadAsCutOff() throws Exception {
        cutOff = true;

        assertEquals(TurnEnd.Ending.CUT_OFF, turn(new RunArgs(), CLIENT_TIMEOUT));
    }
    @Test
    void aTurnThatDidNotEndInTimeIsNotWaitedForLonger() throws Exception {
        endless = true;
        RunArgs args = new RunArgs();
        args.setReviewTimeout(TURN_TIMEOUT);

        try (OpenCodeSessions sessions = sessions(args, TURN_TIMEOUT)) {
            sessions.prompt(SESSION, PROMPT);

            assertFalse(sessions.awaitTurn(SESSION, () -> false));
        }
    }
    /**
     * OkHttp ends a connect to OpenCode that timed out with the same kind of exception as a call that outlived the review
     * timeout: one that ends sooner is no turn that ran out of time, and goes on as Codiqo's failure.
     */
    @Test
    void aWaitThatFailedBeforeTheReviewTimeoutIsNoTurnThatRanOutOfTime() throws Exception {
        endless = true;

        try (OpenCodeSessions sessions = sessions(new RunArgs(), TURN_TIMEOUT)) {
            sessions.prompt(SESSION, PROMPT);

            assertThrows(InterruptedIOException.class, () -> sessions.awaitTurn(SESSION, () -> false));
        }
    }
    /** the session's one turn, prompted and waited for until it ended, as the adapter reads its end */
    private TurnEnd turn(RunArgs args, Duration clientTimeout) throws IOException {
        try (OpenCodeSessions sessions = sessions(args, clientTimeout)) {
            sessions.prompt(SESSION, PROMPT);
            assertTrue(sessions.awaitTurn(SESSION, () -> false), "the turn ended within the review timeout");
            return sessions.lastTurn(SESSION);
        }
    }
    /** sessions waited for under the review timeout of the arguments, OpenCode answering within the client's own timeout */
    private OpenCodeSessions sessions(RunArgs args, Duration clientTimeout) {
        return new OpenCodeSessions(new OpenCodeClient(url, "pw", clientTimeout), Path.of("."), args.getReviewTimeout(), NoopLog.INSTANCE);
    }
    private void handle(HttpExchange exchange) throws IOException {
        String route = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
        String body = "{}";
        if (route.equals("POST /api/session/" + SESSION + "/prompt")) {
            prompts.add(mapper.readTree(exchange.getRequestBody().readAllBytes()).path("text").asString());
        } else if (route.equals("POST /api/experimental/session/" + SESSION + "/wait")) {
            awaitTurn();
        } else if (route.equals("GET /api/session/" + SESSION + "/message")) {
            body = messages(error);
        } else if (route.equals("GET /api/session/active")) {
            body = "{\"data\":{}}";
        } else if (route.equals("GET /api/experimental/job")) {
            body = "{\"data\":[]}";
        }
        respond(exchange, HttpResponseStatus.OK.code(), body);
    }
    /** a turn that does not end holds its wait until the test is over, as OpenCode's wait on a running session does */
    private void awaitTurn() throws IOException {
        if (endless) {
            try {
                turnEnds.await(CLIENT_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException err) {
                Thread.currentThread().interrupt();
                throw new IOException(err);
            }
        }
    }
    /** the session's one turn, oldest first: the prompt, then an assistant message that stopped, failed or was cut off */
    private String messages(Optional<String> turnError) {
        ObjectNode message = JsonNodeFactory.instance.objectNode().put("type", "assistant");
        if (turnError.isPresent()) {
            message.put("finish", "error");
            message.putObject("error").put("type", turnError.get()).put("message", "stream cut");
        } else if (cutOff) {
            message.put("finish", "tool-calls");
        } else {
            message.put("finish", "stop").put("text", "All units are labelled.");
        }
        ObjectNode toReturn = JsonNodeFactory.instance.objectNode();
        toReturn.putArray("data").add(JsonNodeFactory.instance.objectNode().put("type", "user").put("text", PROMPT)).add(message);
        toReturn.putObject("cursor").putNull("next");
        return toReturn.toString();
    }
    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
