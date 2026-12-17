package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.codiqo.api.RunArgs;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.llm.NoopLog;
import io.codiqo.util.RequestAuthorizer;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class OpenCodeAnswerServerTest {
    private static final String REVIEW = """
            {"blocking":[],"major":[],"minor":[],"unitLabels":[],"observations":["adds a cancel endpoint"],"notChecked":[]}""";

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    private ReviewAnswers answers;
    private OpenCodeAnswerServer server;
    private int nextId;

    @BeforeEach
    void start() throws Exception {
        serving(Optional.empty());
    }
    @AfterEach
    void stop() {
        server.close();
        http.close();
    }
    /** any process on the machine can reach the port, so only the review's own secret is served, and only over POST */
    @Test
    void onlyTheReviewsSecretIsServed() throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(server.endpoint().getUrl()));
        String secret = RequestAuthorizer.bearer(server.endpoint().getSecret());

        assertEquals(HttpResponseStatus.UNAUTHORIZED.code(), http.send(request.copy().header(HttpHeaderNames.AUTHORIZATION.toString(), RequestAuthorizer.bearer("guess"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(HttpResponseStatus.METHOD_NOT_ALLOWED.code(), http.send(request.copy().header(HttpHeaderNames.AUTHORIZATION.toString(), secret)
                .GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(HttpResponseStatus.NOT_FOUND.code(), http.send(HttpRequest.newBuilder(URI.create(server.endpoint().getUrl() + "/other"))
                .header(HttpHeaderNames.AUTHORIZATION.toString(), secret)
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
    }
    /** OpenCode is offered exactly the tools the review lists, in its order, each under its own name: OpenCode adds the prefix */
    @Test
    void theToolsAreListedAsTheReviewListsThem() throws Exception {
        serving(Optional.of(new NoNavigation()));
        JsonNode initialized = rpc("initialize", mapper.createObjectNode().put("protocolVersion", "2025-11-25")).path("result");
        assertEquals("2025-11-25", initialized.path("protocolVersion").asString());
        assertEquals(OpenCodeAnswerServer.SERVER, initialized.path("serverInfo").path("name").asString());

        JsonNode tools = rpc("tools/list", mapper.createObjectNode()).path("result").path("tools");
        List<ReviewAnswers.ListedTool> listed = answers.tools();
        assertEquals(listed.stream().map(ReviewAnswers.ListedTool::getName).toList(), tools.valueStream().map(tool -> tool.path("name").asString()).toList());
        for (int i = 0; i < listed.size(); i++) {
            assertEquals(listed.get(i).getDescription(), tools.get(i).path("description").asString());
            assertEquals(listed.get(i).getInputSchema(), tools.get(i).path("inputSchema"));
        }
    }
    @Test
    void aCallIsAnsweredForTheSessionItsMetaNames() throws Exception {
        JsonNode result = call(Optional.of("ses_r1"), "submit_review", REVIEW).path("result");

        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertEquals("text", result.path("content").get(0).path("type").asString());
        assertEquals(List.of("adds a cancel endpoint"), answers.accepted("ses_r1", ReviewerAnswerKind.ReviewerAnswer.class).orElseThrow().getParsed().getObservations());
    }
    /** what an agent reads names each tool as OpenCode offers it */
    @Test
    void aRefusalNamesTheToolAsOpenCodeOffersIt() throws Exception {
        answers.expect("ses_fork", new LabelsAnswerKind(List.of(new ReviewUnit("U1", "a/Service.java", "handle(Request)", "MODIFY", "12-30"))));

        JsonNode result = call(Optional.of("ses_fork"), "submit_labels", "{\"labels\":[]}").path("result");

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertTrue(text(result).contains("call codiqo_submit_labels again"), text(result));
    }
    /** a call without the session OpenCode 2.1 names in its _meta is refused, and no answer is read after it */
    @Test
    void aCallThatNamesNoSessionIsRefused() throws Exception {
        JsonNode result = call(Optional.empty(), "submit_review", REVIEW).path("result");

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertTrue(text(result).contains("a call to codiqo_submit_review named no calling session"), text(result));
        assertTrue(answers.state("ses_r1").getUnreadable().isPresent());
    }
    /** the missing session shows the runtime never says who calls, whichever tool the call names */
    @Test
    void aCallThatNamesNoSessionIsRefusedEvenForAnUnlistedTool() throws Exception {
        JsonNode result = call(Optional.empty(), "find_callers", "{}").path("result");

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertTrue(text(result).contains("a call to codiqo_find_callers named no calling session"), text(result));
        assertTrue(answers.state("ses_r1").getUnreadable().isPresent());
    }
    /** a tool the server does not list is an error of the protocol, which leaves every answer readable */
    @Test
    void anUnlistedToolIsAnInvalidCall() throws Exception {
        JsonNode response = call(Optional.of("ses_r1"), "find_callers", "{\"path\":\"a/Refunds.java\",\"line\":7,\"symbol\":\"refund\"}");

        assertEquals(-32602, response.path("error").path("code").asInt());
        assertEquals("unknown tool find_callers", response.path("error").path("message").asString());
        assertEquals(Optional.empty(), answers.state("ses_r1").getUnreadable());
    }
    @Test
    void aNotificationIsTakenWithoutAnAnswer() throws Exception {
        HttpResponse<String> response = post(mapper.createObjectNode().put("jsonrpc", "2.0").put("method", "notifications/initialized").toString());

        assertEquals(HttpResponseStatus.ACCEPTED.code(), response.statusCode());
    }
    @Test
    void aBodyThatIsNotJsonIsAParseError() throws Exception {
        HttpResponse<String> response = post("{not json");

        assertEquals(HttpResponseStatus.BAD_REQUEST.code(), response.statusCode());
        assertEquals(-32700, mapper.readTree(response.body()).path("error").path("code").asInt());
    }
    private void serving(Optional<CodeNavigation> navigation) throws Exception {
        if (Objects.nonNull(server)) {
            server.close();
        }
        answers = new ReviewAnswers(new RunArgs(), navigation, OpenCodeAnswerServer::calledName, new NoopLog());
        answers.expectFromAnySession(new ReviewerAnswerKind());
        server = OpenCodeAnswerServer.start(answers, new NoopLog());
    }
    private JsonNode call(Optional<String> sessionId, String tool, String arguments) throws Exception {
        ObjectNode params = mapper.createObjectNode().put("name", tool);
        params.set("arguments", mapper.readTree(arguments));
        sessionId.ifPresent(session -> params.putObject("_meta").put(OpenCodeAnswerServer.SESSION_META, session).put("progressToken", 1));
        return rpc("tools/call", params);
    }
    private JsonNode rpc(String method, ObjectNode params) throws Exception {
        ObjectNode request = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", ++nextId).put("method", method);
        request.set("params", params);
        HttpResponse<String> response = post(request.toString());
        assertEquals(HttpResponseStatus.OK.code(), response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }
    private HttpResponse<String> post(String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(server.endpoint().getUrl()))
                .header(HttpHeaderNames.AUTHORIZATION.toString(), RequestAuthorizer.bearer(server.endpoint().getSecret()))
                .header(HttpHeaderNames.CONTENT_TYPE.toString(), HttpHeaderValues.APPLICATION_JSON.toString())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }
    private static String text(JsonNode result) {
        return result.path("content").get(0).path("text").asString();
    }

    /** a navigation the listing test needs only to exist: no question is asked of it */
    private static final class NoNavigation implements CodeNavigation {
        @Override
        public CodeAnswer callers(String path, int line, String symbol) {
            throw new UnsupportedOperationException();
        }
        @Override
        public CodeAnswer references(String path, int line, String symbol) {
            throw new UnsupportedOperationException();
        }
        @Override
        public CodeAnswer implementations(String path, int line, String symbol) {
            throw new UnsupportedOperationException();
        }
        @Override
        public CodeAnswer definitions(String path, int line, String symbol) {
            throw new UnsupportedOperationException();
        }
    }
}
