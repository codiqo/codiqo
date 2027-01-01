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

        assertEquals(Map.of(Pair.of("two/open.ts", "open"), 0.7), new PortedUnits(request).find());
        assertTrue(new PortedUnits(request).isPaidAsCopy(clone, RepeatedUnits.groups(request)));
    }
    /** most lines of the original are the commit's own, so by its lines it would be new code as well, and the copy no copy */
    @Test
    void anOriginalTheCommitEditsTooIsStillTheOriginal() {
        CloneDetail clone = clone(written("one/open.ts", 1, 6), written("two/open.ts", 1, 6));
        LlmScoringRequest request = request(List.of(unit("one/open.ts", Operation.MODIFY), unit("two/open.ts", Operation.NEW)), clone);

        assertEquals(Map.of(Pair.of("two/open.ts", "open"), 0.6), new PortedUnits(request).find());
        assertTrue(new PortedUnits(request).isPaidAsCopy(clone, RepeatedUnits.groups(request)));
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
        LlmScoringRequest request = request(List.of(unit("two/open.ts", Operation.NEW), unit("three/open.ts", Operation.NEW)), clone);

        assertTrue(new PortedUnits(request).isPaidAsCopy(clone, List.of(Set.of(Pair.of("two/open.ts", "open"), Pair.of("three/open.ts", "open")))));
        assertFalse(new PortedUnits(request).isPaidAsCopy(clone, List.of()), "copies the commit then changed are paid in full");
    }
    private static void assertNotPorted(String path, Operation operation, CloneDetail clone) {
        LlmScoringRequest request = request(path, operation, clone);
        assertEquals(Map.of(), new PortedUnits(request).find());
        assertFalse(new PortedUnits(request).isPaidAsCopy(clone, RepeatedUnits.groups(request)));
    }
    private static LlmScoringRequest request(String path, Operation operation, CloneDetail... clones) {
        return request(List.of(unit(path, operation)), clones);
    }
    private static LlmScoringRequest request(List<CodeBlockChange> units, CloneDetail... clones) {
        return LlmScoringRequest.builder()
                .fileChanges(units.stream().map(unit -> file(unit.getFile())).toList())
                .codeBlockChanges(units)
                .duplication(DuplicationInfo.builder().cloneDetails(List.of(clones)).build())
                .build();
    }
    private static FileChange file(String path) {
        String diff = "--- /dev/null\n+++ b/" + path + "\n@@ -0,0 +1," + LINES + " @@\n"
                + IntStream.rangeClosed(1, LINES).mapToObj(line -> "+call" + line + "()\n").collect(Collectors.joining());
        return FileChange.builder().path(path).diff(diff).linesAdded(LINES).build();
    }
    private static CodeBlockChange unit(String path, Operation operation) {
        return CodeBlockChange.builder().file(path).signature("open").operation(operation).startLine(1).endLine(LINES).build();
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
