package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.llm.client.LlmJson;

/**
 * The reviewer answers that excluded six production commits: a label written as a bare string, a lone observation
 * written as a string, an answer cut off mid-object, and the review topics and unchecked items two later commits wrote
 * where the labels go. A shape that says what the format says is read; any other is refused. An answer cut off
 * mid-object no longer reaches the reader: OpenCode parses a tool call's arguments before the call is made.
 */
class ReviewerAnswerKindTest {
    private static final String GOOD = """
            {"unitLabels":[{"file":"server/Router.java","signature":"route()","category":"MECHANICAL","reason":"annotation-only"}],
             "observations":["Adds a router"]}""";
    private static final String BARE_LABEL = """
            {"unitLabels":["CreateInvoiceResponse.getOrder(): MECHANICAL — annotation-only change, adds @JsonIgnore with no logic change"],
             "observations":["Adds a router"]}""";
    private static final String LONE_OBSERVATION = """
            {"unitLabels":[{"file":"server/Router.java","signature":"route()","category":"MECHANICAL","reason":"annotation-only"}],
             "observations":"Adds a router"}""";
    private static final String TOPICS_AS_LABELS = """
            {"unitLabels":["range-notation-fidelity-vs-toString","tests were not executed"],
             "observations":["Adds a router"]}""";
    private static final String NOT_CHECKED = """
            {"unitLabels":[{"file":"server/Router.java","signature":"route()","category":"MECHANICAL"}],
             "observations":["Adds a router"],
             "notChecked":["tests were not executed","the enum default comes from an external protobuf artifact"]}""";
    private static final String LONE_NOT_CHECKED = """
            {"unitLabels":[],"observations":[],"notChecked":"tests were not executed"}""";
    /** a production review: a reviewer's final answer that was one finding, with no labels at all */
    private static final String ONE_FINDING = """
            {"type":"LOGIC","title":"Non-idempotent insert","description":"fails on re-execution","file":"a/B.java","line":3,"confidence":"HIGH"}""";

    @Test
    void aReadableAnswerIsTakenAsItIs() {
        ReviewerAnswerKind.ReviewerAnswer answer = read(GOOD);

        assertEquals("route()", answer.getLabels().getFirst().getSignature());
        assertEquals(List.of("Adds a router"), answer.getObservations());
        assertEquals(List.of(), answer.getNotChecked(), "a reviewer that checked everything may leave the field out");
    }
    @Test
    void aLoneObservationWrittenAsAStringIsReadAsOne() {
        assertEquals(List.of("Adds a router"), read(LONE_OBSERVATION).getObservations());
    }
    @Test
    void whatTheReviewerCouldNotVerifyIsReadBesideItsLabels() {
        ReviewerAnswerKind.ReviewerAnswer answer = read(NOT_CHECKED);

        assertEquals(1, answer.getLabels().size());
        assertEquals(List.of("tests were not executed", "the enum default comes from an external protobuf artifact"), answer.getNotChecked());
        assertEquals(List.of("tests were not executed"), read(LONE_NOT_CHECKED).getNotChecked(), "a lone note says what a one-item list says");
    }
    /** the bugs a review reports are read with it, each severity empty when the review leaves it out */
    @Test
    void theBugsAreReadBesideTheLabels() {
        ReviewerAnswerKind.ReviewerAnswer answer = read("""
                {"major":[{"type":"LOGIC","title":"t","description":"d","file":"a/B.java","line":3,"confidence":"HIGH"}],"unitLabels":[]}""");

        assertEquals(1, answer.getBugs().getMajor().size());
        assertEquals(List.of(), answer.getBugs().getBlocking());
        assertTrue(answer.hasBugs());
        assertFalse(read(GOOD).hasBugs());
    }
    @Test
    void aLabelWrittenAsABareStringIsRefusedUnderItsPath() {
        assertTrue(refusal(BARE_LABEL).startsWith("unitLabels[0]: "), refusal(BARE_LABEL));
    }
    @Test
    void topicsWrittenWhereTheLabelsGoAreRefused() {
        assertTrue(refusal(TOPICS_AS_LABELS).startsWith("unitLabels[0]: "), refusal(TOPICS_AS_LABELS));
    }
    @Test
    void aNullLabelIsRefused() {
        assertEquals("unitLabels[1]: null; every entry is a label object", refusal("""
                {"unitLabels":[{"file":"server/Router.java","signature":"route()","category":"MECHANICAL"},null],"observations":[]}"""));
    }
    @Test
    void anAnswerWithoutLabelsIsRefusedRatherThanLabellingNothing() {
        assertEquals("unitLabels: missing", refusal(ONE_FINDING));
        assertEquals("unitLabels: missing", refusal("""
                {"unitLabels":null,"observations":[]}"""), "null is no list either");
    }
    private static ReviewerAnswerKind.ReviewerAnswer read(String arguments) {
        return new ReviewerAnswerKind().read(LlmJson.responseMapper().readTree(arguments));
    }
    private static String refusal(String arguments) {
        return assertThrows(ReviewAnswers.RefusedAnswerException.class, () -> read(arguments)).getMessage();
    }
}
