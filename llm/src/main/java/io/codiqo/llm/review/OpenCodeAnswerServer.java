package io.codiqo.llm.review;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.annotations.VisibleForTesting;
import com.sun.net.httpserver.HttpExchange;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The loop back MCP server OpenCode reaches the review's tools through: it lists {@link ReviewAnswers#tools} and hands
 * every call to {@link ReviewAnswers#call} with the session that made it. Only what OpenCode sends is served: JSON-RPC
 * requests over POST, each answered with JSON, never an event stream.
 *
 * <p>
 * OpenCode 2.1 names the calling session in every call's {@code _meta} ({@link #SESSION_META}, checked on 2.1.1 and
 * 2.1.2), and it puts the server's name in front of every tool name it offers ({@link #calledName}), so an agent calls
 * {@code submit_review} as {@code codiqo_submit_review}, and its permission rules name it so too.
 */
public final class OpenCodeAnswerServer implements AutoCloseable {
    /** the server's name in OpenCode's configuration, which OpenCode puts in front of every tool name it offers */
    public static final String SERVER = "codiqo";
    public static final String PATH = "/mcp";

    /** where OpenCode 2.1 names the calling session of an MCP call */
    @VisibleForTesting
    public static final String SESSION_META = "ai.opencode/sessionID";

    private static final String DEFAULT_PROTOCOL = "2025-06-18";
    private static final String JSONRPC_VERSION = "2.0";
    private static final int PARSE_ERROR = -32700;
    private static final int METHOD_NOT_FOUND = -32601;
    private static final int INVALID_PARAMS = -32602;

    private final LoopbackServer loopback;
    private final ReviewAnswers answers;
    private final JsonMapper mapper = JsonMapper.builder().build();
    /** the {@code tools/list} result, the same for the whole review: the tools a review offers are known when it starts */
    private final ObjectNode tools;
    private final Set<String> offered;
    private final Log log;

    private OpenCodeAnswerServer(LoopbackServer loopback, ReviewAnswers answers, Log log) {
        this.loopback = Objects.requireNonNull(loopback);
        this.answers = Objects.requireNonNull(answers);
        this.log = Objects.requireNonNull(log);

        List<ReviewAnswers.ListedTool> listed = answers.tools();
        this.tools = mapper.createObjectNode();
        ArrayNode entries = tools.putArray("tools");
        for (ReviewAnswers.ListedTool tool : listed) {
            entries.addObject().put("name", tool.getName()).put("description", tool.getDescription()).set("inputSchema", tool.getInputSchema());
        }
        this.offered = listed.stream().map(ReviewAnswers.ListedTool::getName).collect(Collectors.toUnmodifiableSet());
    }
    public Endpoint endpoint() {
        return new Endpoint(RunArgs.loopbackUrl(loopback.getPort()).encodedPath(PATH).build().toString(), loopback.getSecret());
    }
    /** stops serving; a call still being answered, a coordinator's answer held for its reviewers, is interrupted */
    @Override
    public void close() {
        loopback.close();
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
            case "tools/list" -> result(id, tools);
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
    private ObjectNode call(JsonNode id, JsonNode params) {
        String name = params.path("name").asString();
        Optional<String> caller = Optional.of(params.path("_meta").path(SESSION_META).asString()).filter(StringUtils::isNotBlank);
        if (caller.isEmpty()) {
            log.warn("opencode: a call to %s names no session in _meta[%s], so the OpenCode in use does not say who calls", calledName(name), SESSION_META);
        }

        /**
         * A call that names no session fails the review whatever tool it names, an unlisted one included: it shows that
         * the OpenCode in use never says who calls, so no answer of this review can be matched to its session. Turned
         * away first as an unknown tool, such a call would leave the review running until a listed tool is called.
         */
        if (BooleanUtils.or(new boolean[] { offered.contains(name), caller.isEmpty() })) {
            ReviewAnswers.Reply reply = answers.call(caller, name, params.path("arguments"));
            ObjectNode result = mapper.createObjectNode();
            result.putArray("content").addObject().put("type", "text").put("text", reply.getText());
            result.put("isError", reply.isError());
            return result(id, result);
        }
        return error(id, INVALID_PARAMS, "unknown tool " + name);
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
    public static String calledName(String toolName) {
        return SERVER + "_" + toolName;
    }
    public static OpenCodeAnswerServer start(ReviewAnswers answers, Log log) throws IOException {
        LoopbackServer loopback = LoopbackServer.create();
        OpenCodeAnswerServer toReturn = new OpenCodeAnswerServer(loopback, answers, log);
        loopback.serve(PATH, toReturn::serve);
        return toReturn;
    }

    /** where OpenCode reaches the review's tools: the URL it is configured with and the secret it presents */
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
}
