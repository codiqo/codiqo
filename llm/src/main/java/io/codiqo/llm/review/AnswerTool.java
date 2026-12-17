package io.codiqo.llm.review;

import java.util.Optional;
import java.util.stream.Stream;

import tools.jackson.databind.node.ObjectNode;

/**
 * The tools the review's agents answer with, one per answer: the arguments of the call are the answer, and nothing an
 * agent writes as text is read. A text answer had to be found inside whatever the model wrote, and in about 2 of 85
 * reviews the model's last message held only prose ("All checks are done...", "Final answer:") with the JSON left in its
 * reasoning, which failed the review however the prompt asked for the JSON. A tool call's arguments cannot be announced
 * instead of given.
 *
 * <p>
 * What each tool accepts, its schema, read and checks, is its {@link AnswerKind}; the tool is its name and the
 * description the agents read.
 */
public enum AnswerTool {
    REVIEW("submit_review", "Submits your review of your paths. This call is your answer: the review is read from its arguments only, and a reviewer that ends without it fails the whole review."),
    ANSWER("submit_answer", "Submits the merged review and assessment of the whole commit. This call is your answer: it is read from its arguments only, and a review that ends without it fails."),
    LABELS("submit_labels", "Submits one label per listed code unit. This call is your answer: it is read from its arguments only."),
    TRIAGE("submit_triage", "Submits one verdict per listed static-analysis finding. This call is your answer: it is read from its arguments only.");

    private final String toolName;
    private final String description;

    AnswerTool(String toolName, String description) {
        this.toolName = toolName;
        this.description = description;
    }
    /** the name {@link ReviewAnswers} lists the tool under */
    public String getToolName() {
        return toolName;
    }
    /** the name the agents call the tool by: OpenCode prefixes every tool of an MCP server with the server's name */
    public String getOpenCodeName() {
        return ReviewAnswers.openCodeName(toolName);
    }
    public String getDescription() {
        return description;
    }
    /**
     * The schema OpenCode checks a call's arguments against before the call reaches {@link ReviewAnswers}: a missing
     * field or a value of the wrong type is refused within the turn, with the path of what is wrong, and the agent calls
     * again. A field the prompt allows to be left out is not required.
     */
    public ObjectNode inputSchema() {
        return switch (this) {
            case REVIEW -> ReviewerAnswerKind.schema();
            case ANSWER -> CoordinatorAnswerKind.schema();
            case LABELS -> LabelsAnswerKind.schema();
            case TRIAGE -> TriageAnswerKind.schema();
        };
    }
    public static Optional<AnswerTool> byToolName(String toolName) {
        return Stream.of(values()).filter(tool -> tool.toolName.equals(toolName)).findFirst();
    }
}
