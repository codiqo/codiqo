package io.codiqo.llm.review;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Starts the agents of one local review: OpenCode in a build ({@link OpenCodeAgents}), scripted ones in a test that runs
 * a whole review.
 */
public interface ReviewAgents {
    /**
     * The name the agents call one of the review's tools by, from the tool's own name ({@link AnswerTool#getToolName}):
     * what a refusal tells an agent to call, and what a review that failed for want of an answer names.
     */
    String calledName(String toolName);
    /**
     * Starts the agents for one review of the work tree and returns once they can reach the review's tools, since without
     * them no answer can be given.
     *
     * @param model where the agents call the model: the review's relay, which counts what the provider failed
     * @param answers takes every call the agents make to the review's tools ({@link ReviewAnswers#call}), each answer
     *            through its {@link AnswerTool}
     * @param namingRules how a reviewer writes a unit's signature, one rule per language the commit changes
     */
    ReviewSessions start(Path workTree, ReviewEndpoint model, ReviewAnswers answers, List<String> namingRules) throws IOException;
}
