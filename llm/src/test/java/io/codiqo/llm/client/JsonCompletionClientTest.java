package io.codiqo.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.codiqo.api.RunArgs;
import io.codiqo.llm.schema.SkipRequestResponse;

/** The usage of a call reaches the caller whatever the answer is worth, over a provider that streams one answer. */
class JsonCompletionClientTest {
    private static final LlmUsage USAGE = new LlmUsage(120, 100, 30, 150);
    private static final String DETAILS = ",\"prompt_tokens_details\":{\"cached_tokens\":100}";

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private HttpServer provider;

    @BeforeEach
    void start() throws Exception {
        provider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        provider.start();
    }
    @AfterEach
    void stop() {
        provider.stop(0);
        executor.shutdownNow();
    }
    @Test
    void aReadAnswerReportsItsUsageWithTheCachedPart() throws Exception {
        answers("{\\\"excludeRequested\\\":true}", "stop", DETAILS);

        JsonCompletionClient.Result<SkipRequestResponse> result = ask();

        assertTrue(result.getResponse().isExcludeRequested());
        assertEquals(USAGE, result.getUsage());
    }
    @Test
    void aProviderThatReportsNoCacheReportsNoCachedTokens() throws Exception {
        answers("{}", "stop", "");

        assertEquals(new LlmUsage(120, 0, 30, 150), ask().getUsage());
    }
    @Test
    void anAnswerThatIsNotJsonStillReportsItsUsage() {
        answers("I cannot decide.", "stop", DETAILS);

        assertEquals(USAGE, assertThrows(UnusableAnswerException.class, this::ask).getUsage());
    }
    @Test
    void anAnswerCutOffStillReportsItsUsage() {
        answers("{\\\"excludeRequested\\\":tr", "length", DETAILS);

        UnusableAnswerException err = assertThrows(UnusableAnswerException.class, this::ask);
        assertEquals("test: unexpected finishReason: length", err.getMessage());
        assertEquals(USAGE, err.getUsage());
    }
    private JsonCompletionClient.Result<SkipRequestResponse> ask() throws Exception {
        RunArgs args = new RunArgs();
        args.setLlmModel("test-model");
        args.setLlmApiKey("test-key");
        args.setLlmBaseUrl("http://" + provider.getAddress().getHostString() + ":" + provider.getAddress().getPort() + "/v1");
        try (JsonCompletionClient client = new JsonCompletionClient(args, executor, Map.of())) {
            return client.complete("test", "a prompt", SkipRequestResponse.class);
        }
    }
    private void answers(String content, String finishReason, String promptDetails) {
        String chunk = "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"test-model\",\"choices\":[%s]%s}\n\n";
        byte[] body = (chunk.formatted("{\"index\":0,\"delta\":{\"content\":\"" + content + "\"},\"finish_reason\":\"" + finishReason + "\"}", "")
                + chunk.formatted("", ",\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":30,\"total_tokens\":150" + promptDetails + "}")
                + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
        provider.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }
}
