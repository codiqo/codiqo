package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.api.RunArgs;
import io.codiqo.llm.client.LlmJson;
import io.codiqo.llm.schema.LlmScoringResponse;
import tools.jackson.databind.JsonNode;

class LocalReviewerTest {
    /** each turn the agents take has its own timeout, so the wait covers every turn: the review, the labelling and the triage */
    @Test
    void theWaitCoversEveryTurn() {
        RunArgs args = new RunArgs();
        args.setReviewTimeout(Duration.ofMinutes(30));
        args.setReviewStartupTimeout(Duration.ofMinutes(1));

        assertEquals(Duration.ofMinutes(1 + 30 * 3), LocalReviewer.longestReview(args, 1, 0));
        assertEquals(Duration.ofMinutes(1 + 30 * 2), LocalReviewer.longestReview(args, 0, 0), "no finding, no triage turn");
        assertEquals(Duration.ofMinutes(1 + 30 * 3), LocalReviewer.longestReview(args, 0, 12), "one turn for every failed test");
        assertEquals(Duration.ofMinutes(1 + 30 * 3), LocalReviewer.longestReview(args, 1, 12), "the failed tests are explained beside the triage");
        assertEquals(Duration.ofMinutes(1 + 30 * 4), LocalReviewer.longestReview(args, args.getReviewTriageBatch() * args.getReviewTriageParallel() + 1, 0), "a second round of triage turns");
    }
    /** the review's progress line counts every severity and adds reasoning to the output tokens, as the usage does */
    @Test
    void theProgressLineSummarisesTheReview() {
        LlmScoringResponse.Bugs bugs = AnswerKinds.readBugs(tree("""
                {"blocking": [{"title": "t", "file": "A.java", "line": 3}], "major": [{"title": "u", "file": "B.java", "line": 5}]}
                """));
        List<SessionUsage> sessions = List.of(
                new SessionUsage("c", "coordinator", "m", 1000, 9000, 200, 50),
                new SessionUsage("r", "reviewer", "m", 500, 4000, 100, 0));
        LocalReview review = new LocalReview("abc", bugs, sessions, Duration.ofMinutes(4), "{}", null, 3, List.of(), List.of(), List.of());

        assertEquals("2 bugs, 2 sessions, 3 reviewers, 1500 input / 350 output tokens", LocalReviewer.progressDetail(review));
    }
    private static JsonNode tree(String arguments) {
        return LlmJson.responseMapper().readTree(arguments);
    }
}
