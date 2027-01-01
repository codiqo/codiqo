package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/** Codiqo's REST API as far as the commands call it: it takes everything, and keeps what it was sent. */
final class CodiqoStub implements AutoCloseable {
    static final String API_KEY = "test-api-key";
    static final String UPLOAD = "6f0c1c1e-3c0b-4a53-9f0a-0d6a5f3e7b11";

    private final HttpServer server;
    private final Map<String, JsonNode> received = Maps.newConcurrentMap();
    private final Set<String> refused = Sets.newConcurrentHashSet();
    private final ArrayNode missing = JsonMapper.shared().createArrayNode();

    CodiqoStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1", this::answer);
        server.start();
    }
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
    void lacks(String commit) {
        missing.add(commit);
    }
    void refuses(String path) {
        refused.add(path);
    }
    /** the body of the last request of this method and path */
    JsonNode sent(String request) {
        assertTrue(received.containsKey(request), () -> request + " is none of " + received.keySet());
        return received.get(request);
    }
    @Override
    public void close() {
        server.stop(0);
    }
    private void answer(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        assertEquals(API_KEY, exchange.getRequestHeaders().getFirst("X-API-Key"));
        byte[] body = exchange.getRequestBody().readAllBytes();
        if (body.length > 0) {
            received.put(exchange.getRequestMethod() + StringUtils.SPACE + path, JsonMapper.shared().readTree(body));
        }

        if (refused.stream().anyMatch(path::endsWith)) {
            exchange.sendResponseHeaders(403, -1);
        } else if (path.endsWith("/missing-analyses")) {
            respond(exchange, JsonMapper.shared().createObjectNode().put("projectId", "acme:shop").set("commitShas", missing));
        } else if (path.endsWith("/commits")) {
            respond(exchange, JsonMapper.shared().createObjectNode().put("accepted", 2));
        } else if (path.endsWith("/uploads")) {
            respond(exchange, JsonMapper.shared().createObjectNode().put("uploadId", UPLOAD).put("expiresAt", "2030-01-02T00:00:00Z"));
        } else if (path.endsWith("/finalize")) {
            respond(exchange, JsonMapper.shared().createObjectNode().put("analysisId", UPLOAD).put("status", "accepted"));
        } else {
            exchange.sendResponseHeaders(204, -1);
        }
        exchange.close();
    }
    private static void respond(HttpExchange exchange, JsonNode answer) throws IOException {
        byte[] body = answer.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }
}
