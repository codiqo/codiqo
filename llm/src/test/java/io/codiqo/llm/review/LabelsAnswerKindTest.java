package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.llm.client.LlmJson;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategory;

class LabelsAnswerKindTest {
    private static final List<ReviewUnit> LISTED = List.of(
            new ReviewUnit("U1", "a/Service.java", "handle(Request)", "MODIFY", "12-30"),
            new ReviewUnit("U2", "a/Service.java", "build()", "NEW", "41-44"),
            new ReviewUnit("U3", "a/Service.java", "kept()", "NEW", "50-52"));

    /** one label with a known category per listed id is an answer the labelling takes as it is */
    @Test
    void oneLabelPerListedUnitIsTaken() {
        UnitLabels read = read("""
                {"labels":[{"id":"U1","category":"SUBSTANTIVE","reason":"a new retry path"},{"id":"U2","category":"MECHANICAL"},{"id":"U3","category":"MECHANICAL"}]}""");

        assertEquals(CodeBlockCategory.SUBSTANTIVE, read.getLabels().getFirst().getCategory());
    }
    /** no list, or null in its place, is refused alike: neither labels nothing, which is the empty list */
    @Test
    void anAnswerWithoutItsListIsRefusedAsMissingIt() {
        assertEquals("labels: missing", refusal("{}"));
        assertEquals("labels: missing", refusal("""
                {"labels":null}"""));
    }
    /** anything but one label with a known category per listed id is named by its path, so the agent corrects exactly that */
    @Test
    void anAnswerThatIsNotOneLabelPerUnitIsRefusedUnderItsPaths() {
        assertEquals("labels[1]: null; every entry is a label object; labels: U2 has no label; labels: U3 has no label", refusal("""
                {"labels":[{"id":"U1","category":"ROUTINE","reason":"glue"},null]}"""));
        assertEquals("labels[1].id: U1 is labelled twice; "
                + "labels[2].category: U2 has no known category; "
                + "labels[3].id:  U3 is not a listed id; "
                + "labels[4].id: U9 is not a listed id; "
                + "labels: U3 has no label",
                refusal("""
                        {"labels":[{"id":"U1","category":"ROUTINE","reason":"glue"},{"id":"U1","category":"INTRICATE","reason":"a lock"},
                         {"id":"U2","category":"TRIVIAL","reason":"unknown category"},{"id":" U3","category":"MECHANICAL"},{"id":"U9","category":"ROUTINE","reason":"not listed"}]}"""));
    }
    private static UnitLabels read(String arguments) {
        return new LabelsAnswerKind(LISTED).read(LlmJson.responseMapper().readTree(arguments));
    }
    private static String refusal(String arguments) {
        return assertThrows(ReviewAnswers.RefusedAnswerException.class, () -> read(arguments)).getMessage();
    }
}
