package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.codiqo.api.testing.FailedTest;
import io.codiqo.llm.client.LlmJson;
import tools.jackson.databind.JsonNode;

/**
 * Each kind's schema and its read agree on a well-formed answer: one with only the required fields and one with every
 * field pass the schema and read without a refusal. A field the schema requires that the read cannot take would refuse
 * every such answer after OpenCode let the call through, and the agent could not correct it. They are not equal at the
 * edges, and need not be: a JSON Schema integer has no bound while the read takes a Java int, so a line past its range
 * passes OpenCode and is refused by the read under its path, within the turn, as any other refused value is.
 */
class AnswerKindsTest {
    private static final List<ReviewUnit> LISTED = List.of(new ReviewUnit("U1", "a/Service.java", "handle(Request)", "MODIFY", "12-30"));
    /** a findings file given to the review goal may name no tool or rule, so the least verdict names neither */
    private static final List<StaticFinding> ASKED = List.of(
            new StaticFinding(null, null, "warning", "a/Service.java", 3, "possible God Class"),
            new StaticFinding("spotbugs", "OS_OPEN_STREAM", "high", "a/Service.java", 19, "stream not closed"));
    private static final List<FailedTest> FAILED = List.of(new FailedTest("a.ServiceTest#handles", "NullPointerException"));
    private static final String BUG = """
            {"type":"RESOURCE_LEAK","title":"Stream never closed","description":"the reader leaks on every call","file":"a/Service.java","line":19,
             "confidence":"HIGH","suggestedFix":"use try-with-resources","suggestedFileFix":"try (Reader reader = open()) { ... }"}""";
    private static final String DIMENSION = """
            {"score":3,"rationale":"one new call path","qualityGateMet":true}""";

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("answers")
    void theSchemaAndTheReadAgree(AnswerTool tool, String shape, AnswerKind<?> kind, String answer) {
        JsonNode arguments = LlmJson.responseMapper().readTree(answer);

        assertEquals(List.of(), ScriptedAgents.schemaErrors(tool, arguments), "the schema refuses the " + shape + " answer");
        assertNotNull(kind.read(arguments));
    }
    /** every problem of the answer is named at once, by its place, so the agent corrects it in one further call */
    @Test
    void aFailedTestsAnswerIsRefusedWithEveryProblem() {
        TestFailuresAnswerKind kind = new TestFailuresAnswerKind(List.of(new FailedTest("a.ATest#a", "x"), new FailedTest("a.ATest#b", "x"), new FailedTest("a.ATest#c", "x")));

        ReviewAnswers.RefusedAnswerException refused = assertThrows(ReviewAnswers.RefusedAnswerException.class, () -> kind.read(LlmJson.responseMapper().readTree("""
                {"failures":[{"id":"T1","cause":"flaky","reason":"r"},null,{"id":"T1","cause":"other","reason":"r"},{"id":"T9","cause":"other","reason":"r"},{"id":"T2","cause":"other","reason":"r"}]}""")));

        assertEquals("failures[0].cause: T1 has no known cause; failures[1]: null; every entry is an object; failures[2].id: T1 is not a listed id, or is judged twice;"
                + " failures[3].id: T9 is not a listed id, or is judged twice; failures: T3 has no entry", refused.getMessage());
    }
    static Stream<Arguments> answers() {
        return Stream.of(
                Arguments.of(AnswerTool.REVIEW, "least", new ReviewerAnswerKind(), """
                        {"blocking":[],"major":[],"minor":[],"unitLabels":[],"observations":[],"notChecked":[]}"""),
                Arguments.of(AnswerTool.REVIEW, "full", new ReviewerAnswerKind(), """
                        {"blocking":[%s],"major":[],"minor":[],
                         "unitLabels":[{"file":"a/Service.java","signature":"handle(Request)","category":"ROUTINE","reason":"adds a guard"}],
                         "observations":["adds a cancel endpoint"],"notChecked":["the enum default comes from an external artifact"]}""".formatted(BUG)),
                Arguments.of(AnswerTool.ANSWER, "least", new CoordinatorAnswerKind(), """
                        {"tasks":[{"paths":["a/"],"findings":0}],"blocking":[],"major":[],"minor":[],"summary":"Adds a cancel endpoint",
                         "tags":{"technical":[],"functional":[]},"taskTypes":[],"taskComplexity":1,"taskComplexityRationale":"one guard",
                         "qualityDimensions":{},"qualityMultiplier":{"architectureAnalysis":{"solidViolations":[],"architectureIssues":[]}},
                         "blastRadiusAnalysis":{"moduleType":"LEAF_APPLICATION","explanation":"nothing depends on it"},
                         "requiresSeniorReview":0,"seniorReviewReasons":[]}"""),
                Arguments.of(AnswerTool.ANSWER, "full", new CoordinatorAnswerKind(), """
                        {"tasks":[{"paths":["a/","README.md"],"findings":1}],"blocking":[],"major":[%s],"minor":[],"summary":"Adds a cancel endpoint",
                         "tags":{"technical":["rest-endpoint"],"functional":["order-cancellation"]},"taskTypes":["feature","test"],
                         "taskComplexity":6,"taskComplexityRationale":"a new state transition","taskComplexityNew":5,"taskComplexityModified":7,
                         "qualityDimensions":{"architectureImpact":%2$s,"concurrencyRisk":%2$s,"integrationSurface":%2$s,"dataIntegrity":%2$s,
                          "securitySensitivity":%2$s,"scalabilityImpact":%2$s,"observability":%2$s,"resilience":%2$s,"performance":%2$s},
                         "qualityMultiplier":{"architectureAnalysis":{"solidViolations":["OrderService opens its own streams"],"architectureIssues":["a controller reads the database"]}},
                         "blastRadiusAnalysis":{"moduleType":"CORE_LIBRARY","signatureChanges":["Orders.cancel(Order, Reason)"],"hasBreakingChanges":true,
                          "breakingChangeType":"PARAMETER_ADDED","explanation":"every caller of cancel passes a reason now"},
                         "requiresSeniorReview":7,"seniorReviewReasons":["changes how an order is cancelled"]}""".formatted(BUG, DIMENSION)),
                Arguments.of(AnswerTool.LABELS, "least", new LabelsAnswerKind(LISTED), """
                        {"labels":[{"id":"U1","category":"ROUTINE"}]}"""),
                Arguments.of(AnswerTool.LABELS, "full", new LabelsAnswerKind(LISTED), """
                        {"labels":[{"id":"U1","category":"SUBSTANTIVE","reason":"a new retry path"}]}"""),
                Arguments.of(AnswerTool.TRIAGE, "least", new TriageAnswerKind(ASKED), """
                        {"verdicts":[{"file":"a/Service.java","line":3,"verdict":"harmless","reason":"a facade"},
                         {"tool":"spotbugs","rule":"OS_OPEN_STREAM","file":"a/Service.java","line":19,"verdict":"false_positive","reason":"closed by the caller"}]}"""),
                Arguments.of(AnswerTool.TRIAGE, "full", new TriageAnswerKind(ASKED), """
                        {"verdicts":[{"file":"a/Service.java","line":3,"verdict":"harmless","reason":"a facade"},
                         {"tool":"spotbugs","rule":"OS_OPEN_STREAM","file":"a/Service.java","line":19,"verdict":"defect","severity":"major",
                          "type":"RESOURCE_LEAK","reason":"never closed","suggestedFix":"use try-with-resources"}]}"""),
                Arguments.of(AnswerTool.TESTS, "least", new TestFailuresAnswerKind(FAILED), """
                        {"failures":[{"id":"T1","cause":"unclear","reason":"the output names no line"}]}"""),
                Arguments.of(AnswerTool.TESTS, "full", new TestFailuresAnswerKind(FAILED), """
                        {"failures":[{"id":"T1","cause":"commit","reason":"handle() now rejects null"}]}"""));
    }
}
