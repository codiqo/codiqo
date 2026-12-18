package io.codiqo.llm.review;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;

/**
 * The review's agents as OpenCode runs them ({@link OpenCodeSessions#start}): the review's tools are served to OpenCode
 * over MCP ({@link OpenCodeAnswerServer}) and named as OpenCode names them.
 */
public final class OpenCodeAgents implements ReviewAgents {
    private final RunArgs args;
    private final String conventionGuidance;
    private final ReviewTags tags;
    private final boolean navigation;
    private final Log log;

    /** @param navigation whether the review's tools include the {@link NavigationTool}s, which every agent may then call */
    public OpenCodeAgents(RunArgs args, String conventionGuidance, ReviewTags tags, boolean navigation, Log log) {
        this.args = Objects.requireNonNull(args);
        this.conventionGuidance = Objects.requireNonNull(conventionGuidance);
        this.tags = Objects.requireNonNull(tags);
        this.navigation = navigation;
        this.log = Objects.requireNonNull(log);
    }
    @Override
    public String calledName(String toolName) {
        return OpenCodeAnswerServer.calledName(toolName);
    }
    @Override
    public ReviewSessions start(Path workTree, ReviewEndpoint model, ReviewAnswers answers, List<String> namingRules) throws IOException {
        return OpenCodeSessions.start(args, endpoint -> OpenCodeReviewConfig.build(args, model, endpoint, conventionGuidance, namingRules, tags, navigation), answers, workTree, log);
    }
}
