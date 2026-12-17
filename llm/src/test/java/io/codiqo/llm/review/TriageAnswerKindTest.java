package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.llm.client.LlmJson;

class TriageAnswerKindTest {
    private static final List<StaticFinding> ASKED = List.of(
            new StaticFinding("pmd", "GodClass", "warning", "a/Service.java", 3, "possible God Class"),
            new StaticFinding("spotbugs", "OS_OPEN_STREAM", "high", "a/Service.java", 19, "stream not closed"));
    private static final String HARMLESS_GOD_CLASS = """
            {"tool":"pmd","rule":"GodClass","file":"a/Service.java","line":3,"verdict":"harmless","reason":"a facade"}""";
    private static final String OPEN_STREAM_DEFECT = """
            {"tool":"spotbugs","rule":"OS_OPEN_STREAM","file":"a/Service.java","line":19,"verdict":"defect","severity":"major","type":"RESOURCE_LEAK","reason":"never closed"}""";

    /** one verdict per asked finding, a defect with its severity and type, is an answer the submission takes as it is */
    @Test
    void oneVerdictPerFindingIsTaken() {
        FindingTriage read = read("""
                {"verdicts":[%s,%s]}""".formatted(HARMLESS_GOD_CLASS.replace("\"pmd\"", "\"PMD\""), OPEN_STREAM_DEFECT));

        assertEquals(2, read.getVerdicts().size(), "the tool is matched in any case");
    }
    /** a coordinator once answered the triage under the list's own name, "findings": the list it was asked for is missing */
    @Test
    void anAnswerUnderAnotherFieldNameIsRefusedAsMissingItsList() {
        assertEquals("verdicts: missing", refusal("""
                {"findings":[{"tool":"Error Prone","rule":"StringSplitter","file":"a/Service.java","line":3,"verdict":"false_positive"}]}"""));
        assertEquals("verdicts: missing", refusal("""
                {"verdicts":null}"""));
    }
    /** anything but one verdict with a known value per asked finding is named by its path, so the agent corrects exactly that */
    @Test
    void anAnswerThatIsNotOneVerdictPerFindingIsRefusedUnderItsPaths() {
        assertEquals("verdicts[0]: null; every entry is a verdict object; "
                + "verdicts[1].verdict: pmd GodClass at a/Service.java:3 has no known verdict; "
                + "verdicts: spotbugs OS_OPEN_STREAM at a/Service.java:19 has no verdict",
                refusal("""
                        {"verdicts":[null,%s]}""".formatted(HARMLESS_GOD_CLASS.replace("harmless", "maybe"))));
        assertEquals("verdicts[1].severity: spotbugs OS_OPEN_STREAM at a/Service.java:19 is a defect without a known severity; "
                + "verdicts[1].type: spotbugs OS_OPEN_STREAM at a/Service.java:19 is a defect without a known bug type; "
                + "verdicts[2]: pmd GodClass at a/Service.java:3 is not a listed finding, or is judged twice; "
                + "verdicts[3]: pmd GodClass at a/Service.java:4 is not a listed finding, or is judged twice",
                refusal("""
                        {"verdicts":[%s,%s,%s,%s]}""".formatted(
                        HARMLESS_GOD_CLASS,
                        """
                                {"tool":"spotbugs","rule":"OS_OPEN_STREAM","file":"a/Service.java","line":19,"verdict":"defect","reason":"never closed"}""",
                        HARMLESS_GOD_CLASS,
                        HARMLESS_GOD_CLASS.replace("\"line\":3", "\"line\":4"))));
    }
    private static FindingTriage read(String arguments) {
        return new TriageAnswerKind(ASKED).read(LlmJson.responseMapper().readTree(arguments));
    }
    private static String refusal(String arguments) {
        return assertThrows(ReviewAnswers.RefusedAnswerException.class, () -> read(arguments)).getMessage();
    }
}
