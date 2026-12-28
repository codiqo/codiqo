package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.apache.commons.collections4.CollectionUtils;
import org.junit.jupiter.api.Test;

import io.codiqo.llm.client.LlmJson;
import io.codiqo.llm.schema.LlmScoringResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class CoordinatorAnswerKindTest {
    /** a coordinator that omits a severity or writes it as null still gives a review whose every severity can be listed */
    @Test
    void aMissingOrNullSeverityReadsAsEmpty() {
        LlmScoringResponse.Bugs bugs = read("""
                {"blocking": [{"title": "t", "file": "A.java", "line": 3}], "minor": null}
                """).getBugs();

        assertEquals(1, bugs.getBlocking().size());
        assertEquals(List.of(), bugs.getMajor());
        assertEquals(List.of(), bugs.getMinor());
    }
    /** the format the coordinator is asked for: the changed signatures as the list, the other two fields beside them */
    @Test
    void theCoordinatorWritesTheSignatureChangesFlat() {
        LlmScoringResponse.BlastRadiusAnalysis blast = read("""
                {"summary": "s", "moduleImpact": {"moduleType": "CORE_LIBRARY", "signatureChanges": ["Mails.send(String, Locale)"],
                 "hasBreakingChanges": true, "breakingChangeType": "PARAMETER_ADDED", "explanation": "every caller of send passes a locale now"}}
                """).getAssessment().getBlastRadiusAnalysis();

        assertEquals(LlmScoringResponse.ModuleType.CORE_LIBRARY, blast.getModuleType());
        assertTrue(blast.getSignatureChanges().isHasBreakingChanges());
        assertEquals(List.of("Mails.send(String, Locale)"), blast.getSignatureChanges().getChangedSignatures());
        assertEquals(LlmScoringResponse.BreakingChangeType.PARAMETER_ADDED, blast.getSignatureChanges().getBreakingChangeType());
        assertEquals("every caller of send passes a locale now", blast.getExplanation());
    }
    /**
     * the two shapes that failed when the nested object was asked for: the list, with only one of the other fields beside
     * it; a left-out hasBreakingChanges reads as not breaking, as it did inside the nested object
     */
    @Test
    void theShapesWrittenForTheNestedObjectAreTheFormatNow() {
        LlmScoringResponse.SignatureChanges typeOnly = read("""
                {"moduleImpact": {"moduleType": "LEAF_APPLICATION", "signatureChanges": ["OrderEvent.note: String -> Masked<String>"],
                 "breakingChangeType": "PARAMETER_CHANGED", "explanation": "the one outside consumer passes the event through"}}
                """).getAssessment().getBlastRadiusAnalysis().getSignatureChanges();
        LlmScoringResponse.SignatureChanges flagOnly = read("""
                {"moduleImpact": {"moduleType": "LEAF_APPLICATION", "signatureChanges": ["Digests.legacy(Order) removed"],
                 "hasBreakingChanges": false, "explanation": "the removed overload had no callers"}}
                """).getAssessment().getBlastRadiusAnalysis().getSignatureChanges();

        assertEquals(LlmScoringResponse.BreakingChangeType.PARAMETER_CHANGED, typeOnly.getBreakingChangeType());
        assertFalse(typeOnly.isHasBreakingChanges());
        assertEquals(List.of("Digests.legacy(Order) removed"), flagOnly.getChangedSignatures());
        assertFalse(flagOnly.isHasBreakingChanges());
    }
    /** a moduleImpact without any signature field carries no signature changes, not a judgment that there are none */
    @Test
    void aBlastRadiusWithoutSignatureFieldsHasNoSignatureChanges() {
        LlmScoringResponse.BlastRadiusAnalysis blast = read("""
                {"moduleImpact": {"moduleType": "LEAF_APPLICATION", "explanation": "a deployable service nothing else depends on"}}
                """).getAssessment().getBlastRadiusAnalysis();

        assertEquals(LlmScoringResponse.ModuleType.LEAF_APPLICATION, blast.getModuleType());
        assertNull(blast.getSignatureChanges());
    }
    /**
     * the coordinator writes the three bug lists in one go and seldom comes back for a field that sorts before the last of
     * them, as blastRadiusAnalysis did under its own name
     */
    @Test
    void noOtherRequiredFieldSortsBeforeTheLastBugList() {
        List<String> required = CoordinatorAnswerKind.schema().path("required").valueStream().map(JsonNode::asString).sorted().toList();

        assertEquals(List.of("blocking", "major", "minor"), required.subList(0, 3));
    }
    /** a coordinator once collapsed every reviewer's labels into their category names; the rest must still read */
    @Test
    void aMalformedFieldTakenFromElsewhereDoesNotCostTheRestOfTheAnswer() {
        LlmScoringResponse read = read("""
                {"summary": "Adds a cancel endpoint", "taskComplexity": 6, "blocking": [], "taskTypes": ["feature", "test"],
                 "blockCategories": ["ROUTINE", "MECHANICAL"]}
                """).getAssessment();

        assertEquals("Adds a cancel endpoint", read.getSummary());
        assertEquals(6, read.getTaskComplexity());
        assertEquals(List.of(LlmScoringResponse.TaskType.FEATURE, LlmScoringResponse.TaskType.TEST), read.getTaskTypes());
        assertTrue(CollectionUtils.isEmpty(read.getBlockCategories()), "the malformed labels are dropped, not half-read");
    }
    /** the nested object is not this answer's format: an answer written that way is refused instead of losing its signatures */
    @Test
    void theNestedSignatureChangesObjectIsRefusedUnderItsPath() {
        String refusal = refusal(tasks("""
                {"moduleImpact": {"moduleType": "CORE_LIBRARY", "signatureChanges": {"hasBreakingChanges": true, "changedSignatures": ["Api.send(String)"]}}}
                """));

        assertTrue(refusal.startsWith("moduleImpact.signatureChanges: "), refusal);
    }
    /** the work split is read with the answer, every area a task with its paths */
    @Test
    void theWorkSplitIsReadWithTheAnswer() {
        List<LocalReviewModels.Task> tasks = read("{}").getTasks();

        assertEquals(1, tasks.size());
        assertEquals(List.of("a/Service.java"), tasks.getFirst().getPaths());
    }
    /** a coordinator that split the commit into no area reviewed none of it, so its answer is refused, each problem under its path */
    @Test
    void aWorkSplitWithoutAreasIsRefused() {
        assertEquals("tasks: missing", refusal("{}"));
        assertEquals("tasks: missing", refusal("""
                {"tasks": null}"""));
        assertEquals("tasks: empty; every area a subagent reviewed is one task with its paths", refusal("""
                {"tasks": []}"""));
        assertEquals("tasks[0]: null; every area is one task with its paths; tasks[1].paths: empty; name the paths the area's subagent reviewed; "
                + "tasks[2].paths: empty; name the paths the area's subagent reviewed",
                refusal("""
                        {"tasks": [null, {"paths": [], "findings": 0}, {"findings": 2}]}"""));
        String lonePath = refusal("""
                {"tasks": [{"paths": "core/", "findings": 2}]}""");
        assertTrue(lonePath.startsWith("tasks[0].paths: "), lonePath);
    }
    /** the answer as the coordinator gives it, with a work split of one area added unless the answer has its own */
    private static CoordinatorAnswerKind.CoordinatorReport read(String arguments) {
        return new CoordinatorAnswerKind().read(LlmJson.responseMapper().readTree(tasks(arguments)));
    }
    private static String refusal(String arguments) {
        return assertThrows(ReviewAnswers.RefusedAnswerException.class, () -> new CoordinatorAnswerKind().read(LlmJson.responseMapper().readTree(arguments))).getMessage();
    }
    private static String tasks(String arguments) {
        ObjectNode toReturn = (ObjectNode) LlmJson.responseMapper().readTree(arguments);
        if (toReturn.has("tasks")) {
            return toReturn.toString();
        }
        toReturn.putArray("tasks").addObject().put("findings", 0).putArray("paths").add("a/Service.java");
        return toReturn.toString();
    }
}
