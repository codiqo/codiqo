package io.codiqo.api;

import java.util.Optional;

/**
 * Every model Codiqo calls, named by its Ollama id, which is also the id the build plugin and the LLM proxy speak; a
 * server that calls another provider translates it to that provider's id.
 */
public enum LlmModel {
    DEEPSEEK_V4_1_FLASH("deepseek-v4.1-flash:cloud", RunArgs.DEFAULT_NUM_CTX),
    /**
     * The December revision of deepseek-v4.1-flash, which Ollama serves under a tag of its own beside the {@code :cloud}
     * id above. The purposes name the tag, so the revision they run on changes only when a new one is measured and named
     * here. ollama.com answers it as {@code :1214} and {@code :1214-cloud}, but a local Ollama daemon, which a review may
     * call directly ({@code codiqo.review.baseUrl}), knows only the {@code -cloud} spelling and answers the other with
     * "model not found" (checked on Ollama 0.40.21).
     */
    DEEPSEEK_V4_1_FLASH_1214("deepseek-v4.1-flash:1214-cloud", RunArgs.DEFAULT_NUM_CTX),
    GLM_5_3("glm-5.3:cloud", RunArgs.DEFAULT_NUM_CTX),
    GLM_5_3_FLASH("glm-5.3-flash:cloud", RunArgs.DEFAULT_NUM_CTX),
    GLM_5_4("glm-5.4:cloud", RunArgs.DEFAULT_NUM_CTX);

    private final String id;
    private final int contextWindow;

    LlmModel(String id, int contextWindow) {
        this.id = id;
        this.contextWindow = contextWindow;
    }
    public String id() {
        return id;
    }
    public int contextWindow() {
        return contextWindow;
    }
    public static Optional<LlmModel> byId(String id) {
        for (LlmModel model : values()) {
            if (model.id.equals(id)) {
                return Optional.of(model);
            }
        }
        return Optional.empty();
    }
}
