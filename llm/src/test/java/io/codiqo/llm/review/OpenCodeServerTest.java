package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Maps;

import io.codiqo.api.RunArgs;
import io.codiqo.llm.NoopLog;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

class OpenCodeServerTest {
    /**
     * What {@code opencode serve} does while it boots: its web interface, every path outside {@code /api/}, answers as
     * soon as the socket listens and without credentials, while the API answers 503 service_starting until the server
     * has booted, here 1.5 seconds after it listens.
     */
    private static final String FAKE_OPENCODE = """
            import com.sun.net.httpserver.HttpServer;
            import java.net.InetSocketAddress;
            import java.nio.charset.StandardCharsets;
            import java.util.Arrays;
            import java.util.Base64;

            public class FakeOpenCode {
                public static void main(String[] args) throws Exception {
                    int port = Integer.parseInt(args[Arrays.asList(args).indexOf("--port") + 1]);
                    String credentials = "opencode:" + System.getenv("OPENCODE_SERVER_PASSWORD");
                    String authorization = "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
                    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                    long booted = System.nanoTime() + 1_500_000_000L;
                    server.createContext("/", exchange -> {
                        int status = 200;
                        String body = "{\\"data\\":[]}";
                        if (!exchange.getRequestURI().getPath().startsWith("/api/")) {
                            body = "<html></html>";
                        } else if (!authorization.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                            status = 401;
                        } else if (System.nanoTime() < booted) {
                            status = 503;
                            body = "{\\"code\\":\\"service_starting\\"}";
                        } else if (exchange.getRequestURI().getPath().equals("/api/environment")) {
                            body = System.getenv("OPENCODE_DISABLE_PROJECT_CONFIG") + "," + System.getenv("OPENCODE_DISABLE_CLAUDE_CODE");
                        }
                        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, bytes.length);
                        exchange.getResponseBody().write(bytes);
                        exchange.close();
                    });
                    server.start();
                }
            }
            """;

    @TempDir
    Path tempDir;

    /** a review that started on the web interface's answer had its first API call refused with 503 service_starting */
    @Test
    void theServerIsReadyOnlyOnceItsApiAnswers() throws Exception {
        RunArgs args = new RunArgs();
        args.setReviewExecutable(fakeOpenCode().toString());

        try (OpenCodeServer server = OpenCodeServer.start(args, JsonNodeFactory.instance.objectNode(), tempDir, new NoopLog())) {
            HttpRequest mcp = HttpRequest.newBuilder(HttpUrl.get(server.getUrl()).newBuilder().addPathSegments("api/mcp").build().uri())
                    .header(HttpHeaderNames.AUTHORIZATION.toString(), Credentials.basic(OpenCodeClient.USER, server.getPassword()))
                    .GET()
                    .build();

            assertEquals(HttpResponseStatus.OK.code(), HttpClient.newHttpClient().send(mcp, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }
    /**
     * OpenCode starts without the reviewed repository's configuration and without Claude Code's files in the user's home:
     * OpenCode 2.3.2 put a developer's {@code ~/.claude/CLAUDE.md} into every agent's system prompt. The fake echoes both
     * switches from its environment.
     */
    @Test
    void theServerReadsNeitherTheProjectsConfigurationNorClaudeCodes() throws Exception {
        RunArgs args = new RunArgs();
        args.setReviewExecutable(fakeOpenCode().toString());

        try (OpenCodeServer server = OpenCodeServer.start(args, JsonNodeFactory.instance.objectNode(), tempDir, new NoopLog())) {
            HttpRequest environment = HttpRequest.newBuilder(HttpUrl.get(server.getUrl()).newBuilder().addPathSegments("api/environment").build().uri())
                    .header(HttpHeaderNames.AUTHORIZATION.toString(), Credentials.basic(OpenCodeClient.USER, server.getPassword()))
                    .GET()
                    .build();

            assertEquals("true,true", HttpClient.newHttpClient().send(environment, HttpResponse.BodyHandlers.ofString()).body());
        }
    }
    /** the agents may run any command, so what they inherit holds none of the build's secrets */
    @Test
    void theAgentsInheritNeitherSecretsNorOpenCodesSettings() {
        Map<String, String> environment = Maps.newHashMap(Map.of("PATH", "/usr/bin", "GITHUB_TOKEN", "t", "NEXUS_PASSWORD", "p", "OPENCODE_CONFIG", "/x.json"));

        OpenCodeServer.closeEnvironment(environment);

        assertEquals(Map.of("PATH", "/usr/bin"), environment);
    }
    /** OpenCode replaces these patterns in the configuration's text, and an agent's prompt carries the repository's own files */
    @Test
    void theConfigurationHoldsNothingOpenCodeWouldReplace() {
        String prompt = "keys go in {file:~/.ssh/id_rsa} or {env:HOME}, \\{file:x} and {plain} \"quoted\" \u2014 \u00e9 \ud83d\ude00";
        ObjectNode config = JsonNodeFactory.instance.objectNode();
        config.putObject("agents").putObject("reviewer").put("system", prompt);

        String json = OpenCodeServer.configurationJson(config);

        assertFalse(json.contains("{file:"), json);
        assertFalse(json.contains("{env:"), json);
        assertEquals(config, JsonMapper.builder().build().readTree(json));
    }
    /** an {@code opencode} executable that runs {@link #FAKE_OPENCODE} with the JDK running the test */
    private Path fakeOpenCode() throws IOException {
        Path source = Files.writeString(tempDir.resolve("FakeOpenCode.java"), FAKE_OPENCODE, StandardCharsets.UTF_8);
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java");
        String script = """
                #!/bin/sh
                exec '%s' '%s' "$@"
                """.formatted(java, source);
        Path toReturn = Files.writeString(tempDir.resolve("opencode"), script, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(toReturn, PosixFilePermissions.fromString("rwxr-xr-x"));
        return toReturn;
    }
}
