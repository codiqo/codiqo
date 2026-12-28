package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;

import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneDetail;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneLocation;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringRequest.Operation;

class PortedUnitsTest {
    private static final int LINES = 10;

    @Test
    void aNewUnitIsPortedByTheShareOfItsLinesAnotherFileHeld() {
        CloneDetail clone = clone(written("two/open.ts", 1, 6), held("one/open.ts"));
        LlmScoringRequest request = request("two/open.ts", Operation.NEW, clone, clone(written("two/open.ts", 5, 7), held("one/open.ts")));

        assertEquals(Map.of(Pair.of("two/open.ts", "open"), 0.7), PortedUnits.find(request));
        assertTrue(PortedUnits.isPaidAsCopy(request, clone, RepeatedUnits.groups(request)));
    }
    @Test
    void anEditedUnitIsNoPort() {
        assertNotPorted("two/open.ts", Operation.MODIFY, clone(written("two/open.ts", 1, 6), held("one/open.ts")));
    }
    @Test
    void aCopyWithinTheFileOrTheCommitIsNoPort() {
        assertNotPorted("two/open.ts", Operation.NEW, clone(written("two/open.ts", 1, 6), held("two/open.ts")));
        assertNotPorted("two/open.ts", Operation.NEW, clone(written("two/open.ts", 1, 6), written("three/open.ts", 1, 6)));
    }
    @Test
    void aJavaMethodIsPaidInFull() {
        assertNotPorted("two/A.java", Operation.NEW, clone(written("two/A.java", 1, 6), held("one/A.java")));
    }
    @Test
    void theRepeatsOfOneChangeAreNotChargedAgain() {
        CloneDetail clone = clone(written("two/open.ts", 1, 6), written("three/open.ts", 1, 6));
        LlmScoringRequest request = request("two/open.ts", Operation.NEW, clone);
        CodeBlockChange other = CodeBlockChange.builder().file("three/open.ts").signature("open").operation(Operation.NEW).startLine(1).endLine(LINES).build();
        request.setCodeBlockChanges(List.of(request.getCodeBlockChanges().iterator().next(), other));

        assertTrue(PortedUnits.isPaidAsCopy(request, clone, List.of(Set.of(Pair.of("two/open.ts", "open"), Pair.of("three/open.ts", "open")))));
        assertFalse(PortedUnits.isPaidAsCopy(request, clone, List.of()), "copies the commit then changed are paid in full");
    }
    private static void assertNotPorted(String path, Operation operation, CloneDetail clone) {
        LlmScoringRequest request = request(path, operation, clone);
        assertEquals(Map.of(), PortedUnits.find(request));
        assertFalse(PortedUnits.isPaidAsCopy(request, clone, RepeatedUnits.groups(request)));
    }
    private static LlmScoringRequest request(String path, Operation operation, CloneDetail... clones) {
        String diff = "--- /dev/null\n+++ b/" + path + "\n@@ -0,0 +1," + LINES + " @@\n"
                + IntStream.rangeClosed(1, LINES).mapToObj(line -> "+call" + line + "()\n").collect(Collectors.joining());
        return LlmScoringRequest.builder()
                .fileChanges(List.of(FileChange.builder().path(path).diff(diff).linesAdded(LINES).build()))
                .codeBlockChanges(List.of(CodeBlockChange.builder().file(path).signature("open").operation(operation).startLine(1).endLine(LINES).build()))
                .duplication(DuplicationInfo.builder().cloneDetails(List.of(clones)).build())
                .build();
    }
    private static CloneDetail clone(CloneLocation... locations) {
        return CloneDetail.builder().introducedInCommit(true).locations(Stream.of(locations).toList()).build();
    }
    private static CloneLocation written(String path, int from, int to) {
        return CloneLocation.builder().file(path).startLine(from).endLine(to).introducedInCommit(true).build();
    }
    private static CloneLocation held(String path) {
        return CloneLocation.builder().file(path).startLine(40).endLine(45).build();
    }
}
