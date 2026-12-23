package io.codiqo.llm.client;

import java.io.IOException;
import java.util.Objects;

import lombok.Getter;

/**
 * The model answered, but the answer is cut off or is not the JSON asked for. It carries the call's usage, since the
 * provider bills the tokens whatever the answer is worth: a caller that meters its calls records them from here, and
 * without it a model that keeps answering badly would spend with nothing to show for it.
 */
@Getter
public class UnusableAnswerException extends IOException {
    private static final long serialVersionUID = 1L;

    private final transient LlmUsage usage;

    public UnusableAnswerException(String message, LlmUsage usage) {
        super(message);
        this.usage = Objects.requireNonNull(usage);
    }
    public UnusableAnswerException(String message, LlmUsage usage, Throwable cause) {
        super(message, cause);
        this.usage = Objects.requireNonNull(usage);
    }
}
