package io.codiqo.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.codiqo.llm.review.ReviewerAnswerKind;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.llm.schema.LlmScoringResponse.BugSource;
import io.codiqo.llm.schema.LlmScoringResponse.BugType;
import io.codiqo.llm.schema.LlmScoringResponse.ChangeClassification;
import io.codiqo.llm.schema.LlmScoringResponse.RiskLevel;
import io.codiqo.llm.schema.LlmScoringResponse.TaskType;
import io.codiqo.llm.schema.RecapAwardsResponse;
import io.codiqo.llm.schema.SkipRequestResponse;
import io.codiqo.llm.schema.TagConsolidationResponse;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

class LlmJsonRoundTripTest {
    private static final ObjectMapper REQUEST = LlmJson.requestMapper();
    private static final ObjectMapper RESPONSE = LlmJson.responseMapper();
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    static Stream<Arguments> documents() throws Exception {
        return Stream.of(
                Arguments.of("scoring response", RESPONSE, LlmScoringResponse.class),
                Arguments.of("tag consolidation response", RESPONSE, TagConsolidationResponse.class),
                Arguments.of("recap awards response", RESPONSE, RecapAwardsResponse.class),
                Arguments.of("skip request response", RESPONSE, SkipRequestResponse.class),
                Arguments.of("reviewer answer", RESPONSE, ReviewerAnswerKind.ReviewerFields.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    void everyFieldSurvivesTheRoundTrip(String label, ObjectMapper mapper, Class<?> type) throws Exception {
        Object original = new JsonFixtures().populated(type);
        String json = mapper.writeValueAsString(original);
        String again = mapper.writeValueAsString(mapper.readValue(json, type));

        assertEquals(mapper.readTree(json), mapper.readTree(again), () -> label + " changed on the way through JSON:\n" + json + "\nread back as:\n" + again);
    }
    @Test
    void aModelAnswerIsReadTheWayTheClientReadsIt() throws Exception {
        ObjectNode model = JSON.objectNode()
                .put("score", 42.5)
                .put("changeClassification", "medium")
                .put("taskComplexity", 7);
        model.putArray("taskTypes").add("feature").add("Bug_Fix").add("SOMETHING_NEW");
        model.putObject("riskAssessment").put("riskScore", 61).put("riskLevel", "very_high");

        ObjectNode bugs = model.putObject("bugs");
        bugs.putArray("blocking").addObject()
                .put("type", "null_pointer")
                .put("title", "NPE on empty cart")
                .put("file", "src/main/java/a/Cart.java")
                .put("line", 42)
                .put("confidence", "high")
                .put("source", "llm");
        bugs.putArray("major");
        bugs.putArray("minor");

        ObjectNode diffClassification = model.putObject("effortBreakdown").putObject("diffClassification");
        diffClassification.putArray("movedPairs").add("src/A.java:10 -> src/B.java:12");
        ObjectNode perFile = diffClassification.putArray("perFile").addObject().put("file", "src/A.java");
        perFile.putArray("inPlaceModifyPairs").addObject().put("deleted", 3).put("added", 4);

        ObjectNode tags = model.putObject("tags");
        tags.putArray("technical").add("kafka");
        tags.putArray("functional").add("checkout");
        model.putObject("inventedByTheModel").putArray("anything").add(1).add(2).add(3);

        /** a model fences its answer and mixes enum case; the reader must take it as the client receives it */
        String answer = "```json\n" + model.toPrettyString() + "\n```";

        LlmScoringResponse response = LlmJson.readAnswer(answer, LlmScoringResponse.class);

        assertEquals(42.5, response.getScore());
        assertEquals(ChangeClassification.MEDIUM, response.getChangeClassification());
        assertEquals(TaskType.FEATURE, response.getTaskTypes().get(0));
        assertEquals(TaskType.BUG_FIX, response.getTaskTypes().get(1));
        assertNull(response.getTaskTypes().get(2), "an enum value the model invents reads as null, not as a failure");
        assertEquals(RiskLevel.VERY_HIGH, response.getRiskAssessment().getRiskLevel());

        LlmScoringResponse.Bug bug = response.getBugs().getBlocking().get(0);
        assertEquals(BugType.NULL_POINTER, bug.getType());
        assertEquals(BugSource.LLM, bug.getSource());
        assertEquals(Integer.valueOf(42), bug.getLine());

        LlmScoringResponse.FileDiffClassification file = response.getEffortBreakdown().getDiffClassification().getPerFile().get(0);
        assertEquals(4, file.getInPlaceModifyPairs().get(0).getAdded());
        assertEquals(List.of("checkout"), response.getTags().getFunctional());
    }
}
