package io.codiqo.api;

/**
 * What Codiqo calls a model for, and the model each purpose uses: the same for every organization, which gives only its
 * provider and key. {@link #operation()} is the operation code a call's usage is recorded under.
 */
public enum LlmModelUsageIntent {
    /**
     * Plans the local review and writes its commit-level answer, through the LLM proxy. That answer, one JSON object of
     * several thousand tokens, is the arguments of the coordinator's answer tool call ({@code AnswerTool}): OpenCode checks
     * them against the tool's schema, and a call that does not fit is refused within the turn and made again. The
     * coordinator is a non-flash model: at the review's temperature of 1.0 ({@code RunArgs.reviewTemperature})
     * deepseek-v4.1-flash closed the answer's last array with a brace in 2 of 83 reviews, against none of 392 at 0.0,
     * while the answer was text that only the prompt held to JSON, and each of those reviews failed. Lowering the
     * temperature to 0.0 instead repeats tool calls. Whether a refused call and its retry absorb such a slip has not been
     * measured, for deepseek-v4.1-flash or for GLM-5.3.
     */
    LOCAL_REVIEW_COORDINATOR(LlmModel.GLM_5_3, "local_review"),
    /**
     * Reviews one part of the commit for the coordinator. Reviewing the same commits side by side with the coordinator
     * unchanged, deepseek-v4.1-flash found again most of the bugs their authors went on to fix, where glm-5.3-flash
     * found few and answered several commits with no bug at all; it refused no answer call. It files most of its bugs as
     * major and makes more tool calls, which give the coordinator more to verify, so a review costs about the same as
     * with glm-5.3-flash at Ollama's off-peak price and more at its peak price. That comparison ran on the revision
     * Ollama tags {@code 1214}, while the {@code :cloud} tag named here still served an earlier one: the tag follows
     * whichever revision Ollama puts behind it, so a change in the reviews with no change here may be a move of the tag.
     */
    LOCAL_REVIEW_SUB_AGENT(LlmModel.DEEPSEEK_V4_1_FLASH, "local_review"),
    SKIP_REQUEST_DETECTION(LlmModel.DEEPSEEK_V4_1_FLASH, "skip_request_detection"),
    TAG_CONSOLIDATION(LlmModel.DEEPSEEK_V4_1_FLASH, "tag_consolidation"),
    AWARD_RECAP(LlmModel.DEEPSEEK_V4_1_FLASH, "award_recap"),
    AWARD_CITATION(LlmModel.DEEPSEEK_V4_1_FLASH, "award_citation"),
    ORG_DIGEST(LlmModel.DEEPSEEK_V4_1_FLASH, "org_digest"),
    /**
     * Answers a member's questions in the dashboard's assistant, calling Codiqo's read tools over several steps before it
     * answers. Measured on the assistant's own system prompt and its 26 tools, nine typical questions asked twice, the
     * first step was the right tool with valid arguments in 15 of 18 calls for glm-5.3-flash, 14 for glm-5.3 and 12 for
     * deepseek-v4.1-flash; no call was malformed, and the misses looked a project up before naming it. It runs on
     * deepseek-v4.1-flash with the reviewers and the server's purposes, at the cost of that weaker first step. Each extra
     * step is another model call the organization pays for, so a first step that misses more often costs more for the
     * same answer: measure it before blaming the assistant's prompt for a rise in its spend.
     */
    ASSISTANT(LlmModel.DEEPSEEK_V4_1_FLASH, "assistant");

    private final LlmModel model;
    private final String operation;

    LlmModelUsageIntent(LlmModel model, String operation) {
        this.model = model;
        this.operation = operation;
    }
    public LlmModel model() {
        return model;
    }
    public String operation() {
        return operation;
    }
}
