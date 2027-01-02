package io.codiqo.llm.client;

import java.util.Locale;
import java.util.Objects;

import org.apache.commons.collections4.CollectionUtils;

import com.openai.client.OpenAIClient;
import com.openai.core.http.StreamResponse;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.completions.CompletionUsage;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

@RequiredArgsConstructor
public class OpenAIClientWrapper {
    private final OpenAIClient client;

    public StreamingResult stream(ChatCompletionCreateParams params, StreamingHandler handler) {
        StreamingResult result = new StreamingResult();

        try (StreamResponse<ChatCompletionChunk> stream = client.chat().completions().createStreaming(params)) {
            stream.stream().forEach(chunk -> {
                if (CollectionUtils.isNotEmpty(chunk.choicesOrThrow())) {
                    ChatCompletionChunk.Choice choice = chunk.choicesOrThrow().iterator().next();
                    choice.finishReason().ifPresent(reason -> result.setFinishReason(reason.toString()));
                    ChatCompletionChunk.Choice.Delta delta = choice.deltaOrThrow();

                    delta.content().ifPresent(content -> {
                        result.appendContent(content);
                        handler.onContent(content);
                    });
                }

                chunk.usage().ifPresent(usage -> {
                    result.setPromptTokens((int) usage.promptTokensOrThrow());
                    usage.promptTokensDetails().flatMap(CompletionUsage.PromptTokensDetails::cachedTokens).ifPresent(cached -> result.setCachedPromptTokens((int) (long) cached));
                    result.setCompletionTokens((int) usage.completionTokensOrThrow());
                    result.setTotalTokens((int) usage.totalTokensOrThrow());
                });
            });
        }

        handler.onComplete(result);
        return result;
    }

    public interface StreamingHandler {
        default void onContent(String delta) {}
        default void onComplete(StreamingResult result) {}
    }

    @Getter
    @Setter
    public static class StreamingResult {
        private final StringBuilder content = new StringBuilder();
        private String finishReason;
        private int promptTokens;
        private int cachedPromptTokens;
        private int completionTokens;
        private int totalTokens;

        private void appendContent(String text) {
            if (Objects.nonNull(text)) {
                content.append(text);
            }
        }
        @Override
        public String toString() {
            return String.format(Locale.ROOT, "StreamingResult{content=%d chars, tokens=%d}", content.length(), totalTokens);
        }
    }
}
