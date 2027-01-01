package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;

import com.google.common.base.Joiner;
import com.google.common.collect.Lists;

import io.codiqo.llm.MovedLineDetector.MoveCandidate;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringResponse.DiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.FileDiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.LinePair;

class DiffClassificationDeriverTest {
    // B1: deleted {11} / added {11}; B2: deleted {13, 14} / added {13} (delete-heavy run)
    private static final String DIFF = Joiner.on(StringUtils.LF).join(
            "--- a/Foo.java",
            "+++ b/Foo.java",
            "@@ -10,6 +10,5 @@",
            " context",
            "-old line A",
            "+new line A",
            " context2",
            "-old line B",
            "-old line C",
            "+new line B",
            " context3");
    /** B1: deleted {11, 12} / added {11, 12}; line 11 changes only its spacing, line 12 a string literal's */
    private static final String SPACING_DIFF = Joiner.on(StringUtils.LF).join(
            "--- a/Foo.java",
            "+++ b/Foo.java",
            "@@ -10,4 +10,4 @@",
            " context",
            "-return  process(a,b);",
            "-log(\"a  b\");",
            "+return process(a, b);",
            "+log(\"a b\");",
            " context2");
    /** B1: a( ), b( ), c( ) re-spaced, with c() moved ahead of the other two */
    private static final String REORDERED_DIFF = Joiner.on(StringUtils.LF).join(
            "--- a/Foo.java",
            "+++ b/Foo.java",
            "@@ -10,5 +10,5 @@",
            " context",
            "-a( );",
            "-b( );",
            "-c( );",
            "+c();",
            "+a();",
            "+b();",
            " context2");

    /** only a kind whose layout a formatter owns: in Java the wrapped lines are priced as they always were */
    @Test
    void aWrappedStatementIsCosmeticOnlyWhereAFormatterOwnsTheLayout() {
        String diff = Joiner.on(StringUtils.LF).join(
                "--- a/Foo",
                "+++ b/Foo",
                "@@ -10,3 +10,5 @@",
                " context",
                "-save(first, second);",
                "+save(",
                "+first,",
                "+second);",
                " context2");

        FileDiffClassification script = soleEntry(DiffClassificationDeriver.derive(requestWithDiff("foo.ts", diff), List.of()));
        assertEquals(List.of(11), script.getCosmeticDeleted());
        assertEquals(List.of(11, 12, 13), script.getCosmeticAdded());
        assertTrue(soleEntry(DiffClassificationDeriver.derive(requestWithDiff("Foo.java", diff), List.of())).getCosmeticAdded().isEmpty());
    }
    @Test
    void pairsEachBlockInDiffOrderAndLeavesTheExcessPure() {
        LlmScoringRequest request = requestWithDiff("Foo.java", DIFF);

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of());

        FileDiffClassification entry = soleEntry(classification);
        assertEquals("Foo.java", entry.getFile());
        assertTrue(entry.getInPlaceModifyPairs().isEmpty(), "nothing tells an in-place pair apart, so every pair is a trueModify one");
        assertEquals(List.of(pair(11, 11), pair(13, 13)), entry.getTrueModifyPairs(),
                "B1 pairs 11→11; B2 pairs 13→13 (min(2,1) = 1)");
        assertEquals(List.of(14), entry.getPureDelete(), "B2's unpaired deletion is pure");
        assertTrue(entry.getPureAdd().isEmpty());
    }
    @Test
    void onlyEligibleFilesAreClassified() {
        FileChange eligible = fileChange("Foo.java", DIFF, true);
        FileChange config = fileChange("pom.xml", DIFF, false);
        LlmScoringRequest request = LlmScoringRequest.builder()
                .fileChanges(Lists.newArrayList(List.of(eligible, config)))
                .build();

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of());

        List<FileDiffClassification> perFile = classification.getPerFile();
        assertEquals(1, perFile.size(), "only eligible files survive derivation");
        assertEquals("Foo.java", perFile.get(0).getFile());
    }
    @Test
    void confirmedMovedLinesAreExcludedFromPairing() {
        LlmScoringRequest request = requestWithDiff("Foo.java", DIFF);

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of(candidate("M1", "Foo.java", 14, "Foo.java", 13)));

        FileDiffClassification entry = soleEntry(classification);
        assertEquals(List.of(13), entry.getMovedAdded());
        assertEquals(List.of(14), entry.getMovedDeleted());
        assertEquals(List.of(pair(11, 11)), entry.getTrueModifyPairs(), "B1 pairing unaffected by the move");
        assertEquals(List.of(13), entry.getPureDelete(),
                "B2: added 13 and deleted 14 left as moved → remaining deleted 13 is pure");
        assertTrue(entry.getPureAdd().isEmpty());
        assertEquals(List.of("M1"), classification.getConfirmedMoveIds());
        assertEquals(List.of("Foo.java:14->Foo.java:13"), classification.getMovedPairs());
    }
    @Test
    void crossFileMoveSplitsSidesAcrossFiles() {
        LlmScoringRequest request = LlmScoringRequest.builder()
                .fileChanges(Lists.newArrayList(List.of(fileChange("A.java", DIFF, true), fileChange("B.java", DIFF, true))))
                .build();

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of(candidate("M1", "A.java", 14, "B.java", 13)));

        List<FileDiffClassification> perFile = classification.getPerFile();
        assertEquals(2, perFile.size());
        assertEquals(List.of(14), perFile.get(0).getMovedDeleted(), "A.java carries the deleted side");
        assertTrue(perFile.get(0).getMovedAdded().isEmpty());
        assertEquals(List.of(13), perFile.get(1).getMovedAdded(), "B.java carries the added side");
        assertTrue(perFile.get(1).getMovedDeleted().isEmpty());
    }
    @Test
    void totalsReflectEffectiveTargets() {
        FileChange fc = fileChange("Foo.java", DIFF, true);
        fc.setLinesAdded(2);
        fc.setLinesDeleted(3);
        LlmScoringRequest request = LlmScoringRequest.builder().fileChanges(Lists.newArrayList(List.of(fc))).build();

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of());

        assertEquals(2, classification.getTotalLinesAddedRaw());
        assertEquals(3, classification.getTotalLinesDeletedRaw());
    }
    @Test
    void aLineWhoseOnlyChangeIsSpacingIsCosmeticInAFreeFormFile() {
        LlmScoringRequest request = requestWithDiff("Foo.java", SPACING_DIFF);

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of());

        FileDiffClassification entry = soleEntry(classification);
        assertEquals(List.of(11), entry.getCosmeticDeleted(), "return  process(a,b) and return process(a, b) read the same");
        assertEquals(List.of(11), entry.getCosmeticAdded());
        assertEquals(List.of(pair(12, 12)), entry.getTrueModifyPairs(), "the string literal's spacing is a real change");
    }
    @Test
    void spacingInAWhitespaceSensitiveFileIsARealChange() {
        LlmScoringRequest request = requestWithDiff("tool.py", SPACING_DIFF);

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of());

        FileDiffClassification entry = soleEntry(classification);
        assertTrue(entry.getCosmeticAdded().isEmpty(), "Python's whitespace is not free-form");
        assertEquals(List.of(pair(11, 11), pair(12, 12)), entry.getTrueModifyPairs());
    }
    @Test
    void aReorderedLineStaysWork() {
        LlmScoringRequest request = requestWithDiff("Foo.java", Joiner.on(StringUtils.LF).join(
                "--- a/Foo.java",
                "+++ b/Foo.java",
                "@@ -10,4 +10,4 @@",
                " context",
                "-first();",
                "-second();",
                "+second();",
                "+first( );",
                " context2"));

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of());

        FileDiffClassification entry = soleEntry(classification);
        assertEquals(List.of(12), entry.getCosmeticDeleted(), "second() pairs with second(); first( ) comes before it and is not taken");
        assertEquals(List.of(11), entry.getCosmeticAdded());
        assertEquals(List.of(pair(11, 12)), entry.getTrueModifyPairs(), "the reordered first() stays a modified line");
    }
    @Test
    void aRespacedLineAConfirmedMoveClaimsStaysMoved() {
        LlmScoringRequest request = requestWithDiff("Foo.java", Joiner.on(StringUtils.LF).join(
                "--- a/Foo.java",
                "+++ b/Foo.java",
                "@@ -10,4 +10,4 @@",
                " context",
                "-return  process(alpha,beta);",
                "-return  process(gamma,delta);",
                "+return process(alpha, beta);",
                "+return process(gamma, delta);",
                " context2"));

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of(candidate("M1", "Foo.java", 11, "Foo.java", 11)));

        FileDiffClassification entry = soleEntry(classification);
        assertEquals(List.of(11), entry.getMovedAdded(), "move confirmation already decided line 11, and the spacing pass leaves it");
        assertEquals(List.of(12), entry.getCosmeticAdded());
        assertEquals(List.of(12), entry.getCosmeticDeleted());
        assertTrue(entry.getTrueModifyPairs().isEmpty());
    }
    @Test
    void respacedLinesPairByTheLongestRunTheyShare() {
        LlmScoringRequest request = requestWithDiff("Foo.java", REORDERED_DIFF);

        DiffClassification classification = DiffClassificationDeriver.derive(request, List.of());

        FileDiffClassification entry = soleEntry(classification);
        assertEquals(List.of(11, 12), entry.getCosmeticDeleted(), "a( ) and b( ) pair; only c( ), moved ahead of them, is work");
        assertEquals(List.of(12, 13), entry.getCosmeticAdded());
        assertEquals(List.of(pair(13, 11)), entry.getTrueModifyPairs());
    }
    @Test
    void aBlockTooLargeToCompareWholePairsLineByLine() {
        int size = 1_001;
        List<String> lines = Lists.newArrayList("--- a/Foo.java", "+++ b/Foo.java", "@@ -10," + (size + 2) + " +10," + (size + 2) + " @@", " context");
        for (int i = 0; i < size; i++) {
            lines.add("-int  v" + i + " = compute(a" + i + ",b" + i + ");");
        }
        for (int i = 0; i < size; i++) {
            lines.add("+int v" + i + " = compute(a" + i + ", b" + i + ");");
        }
        lines.add(" context2");

        DiffClassification classification = DiffClassificationDeriver.derive(requestWithDiff("Foo.java", Joiner.on(StringUtils.LF).join(lines)), List.of());

        FileDiffClassification entry = soleEntry(classification);
        assertEquals(size, entry.getCosmeticAdded().size(), "a formatter pass over a whole file is respaced line by line");
        assertTrue(entry.getTrueModifyPairs().isEmpty());
    }
    private static FileDiffClassification soleEntry(DiffClassification classification) {
        List<FileDiffClassification> perFile = classification.getPerFile();
        assertEquals(1, perFile.size());
        return perFile.get(0);
    }
    private static LlmScoringRequest requestWithDiff(String file, String diff) {
        return LlmScoringRequest.builder()
                .fileChanges(Lists.newArrayList(List.of(fileChange(file, diff, true))))
                .build();
    }
    private static FileChange fileChange(String file, String diff, boolean linesJustificationRequired) {
        return FileChange.builder()
                .path(file)
                .diff(diff)
                .linesJustificationRequired(linesJustificationRequired)
                .build();
    }
    private static LinePair pair(int deleted, int added) {
        return LinePair.builder().deleted(deleted).added(added).build();
    }
    private static MoveCandidate candidate(String id, String fromFile, int fromLine, String toFile, int toLine) {
        return new MoveCandidate(id, fromFile, fromLine, toFile, toLine, 1.0, "moved content");
    }
}
