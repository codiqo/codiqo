package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;

import com.google.common.base.Joiner;

import io.codiqo.llm.VolumeScoreCalculator.CodeBlockEffort;
import io.codiqo.llm.VolumeScoreCalculator.PreComputedScores;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;

class RepeatedUnitsTest {
    private static final String BODY = "const open = () => run('a')";

    @Test
    void everyCopyButTheOneWorthMostIsARepeat() {
        assertEquals(Set.of(Pair.of("one/open.ts", "open"), Pair.of("three/open.ts", "open")), find(Map.of(Pair.of("two/open.ts", "open"), 1.4),
                unit("one/open.ts", "open", BODY), unit("two/open.ts", "open", BODY), unit("three/open.ts", "open", "const open = () => run(\"a\");")));
    }
    @Test
    void aCopyTheFormatterWrappedIsARepeat() {
        assertEquals(Set.of(Pair.of("two/open.ts", "open")), find(Map.of(Pair.of("one/open.ts", "open"), 1.4),
                unit("one/open.ts", "open", BODY), unit("two/open.ts", "open", "const open = () =>", "  run(", "    'a',", "  )")));
    }
    /** the lines between the changed ones, and the comma after a last element, are not part of the change */
    @Test
    void aCopyIsARepeatWhateverStandsAroundIt() {
        assertEquals(Set.of(Pair.of("two/open.ts", "open")), find(Map.of(Pair.of("one/open.ts", "open"), 1.4),
                changed("one/open.ts", "open", "-  retries: 1,", "-  timeout: 1,", "+  retries: 2,", "+  timeout: 2,", " })"),
                changed("two/open.ts", "open", "-  retries: 1,", "+  retries: 2,", "   color: 'red',", "-  timeout: 1", "+  timeout: 2")));
    }
    @Test
    void anotherNameOrAnotherChangeIsWorkOfItsOwn() {
        assertEquals(Set.of(), find(Map.of(), unit("one/open.ts", "open", BODY), unit("two/open.ts", "show", BODY)));
        assertEquals(Set.of(), find(Map.of(), unit("one/open.ts", "open", BODY), unit("two/open.ts", "open", "const open = () => run('b')")));
    }
    @Test
    void aJavaMethodIsPaidEachTimeItIsWritten() {
        assertEquals(Set.of(), find(Map.of(), unit("one/A.java", "open", BODY), unit("two/A.java", "open", BODY)));
    }
    private static Set<Pair<String, String>> find(Map<Pair<String, String>, Double> coefficients, Unit... units) {
        LlmScoringRequest request = LlmScoringRequest.builder()
                .fileChanges(Stream.of(units).map(unit -> unit.file).toList())
                .codeBlockChanges(Stream.of(units).map(unit -> unit.change).toList())
                .build();
        List<CodeBlockEffort> efforts = Stream.of(units)
                .map(unit -> CodeBlockEffort.builder().file(unit.change.getFile()).signature(unit.change.getSignature()).effort(10).build())
                .toList();
        return RepeatedUnits.find(request, PreComputedScores.builder().codeBlockEfforts(efforts).build(), coefficients);
    }
    private static Unit unit(String path, String name, String... lines) {
        return unit(path, name, lines.length, "--- /dev/null\n+++ b/" + path + "\n@@ -0,0 +1," + lines.length + " @@\n+" + Joiner.on("\n+").join(lines) + "\n");
    }
    /** a unit of three lines */
    private static Unit changed(String path, String name, String... diffLines) {
        return unit(path, name, 3, "--- a/" + path + "\n+++ b/" + path + "\n@@ -1,3 +1,3 @@\n" + Joiner.on("\n").join(diffLines) + "\n");
    }
    private static Unit unit(String path, String name, int lines, String diff) {
        return new Unit(
                FileChange.builder().path(path).diff(diff).linesAdded(lines).build(),
                CodeBlockChange.builder().file(path).signature(name).startLine(1).endLine(lines).build());
    }

    private static final class Unit {
        private final FileChange file;
        private final CodeBlockChange change;

        private Unit(FileChange file, CodeBlockChange change) {
            this.file = file;
            this.change = change;
        }
    }
}
