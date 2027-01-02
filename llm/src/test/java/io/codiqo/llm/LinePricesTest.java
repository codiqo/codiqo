package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.llm.VolumeScoreCalculator.CodeBlockEffort;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringRequest.Operation;
import io.codiqo.llm.schema.LlmScoringResponse.DiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.FileDiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.LinePair;

class LinePricesTest {
    private static final double MOVED_LINE = 0.25;
    private static final String FILE = "Foo.java";

    @Test
    void aChangedLineCostsOneOfTheTwoLinesItIsBilledFor() {
        FileDiffClassification file = FileDiffClassification.builder().file(FILE).trueModifyPairs(List.of(pair(1, 1), pair(2, 2))).build();

        LinePrices prices = prices(file);

        assertEquals(0.5, prices.share(billed(FILE, Operation.MODIFY)));
        assertEquals(new LinePrices.Counts(4, 2, 0, 2, 0), prices.getCounts());
    }
    @Test
    void aLineWithOnlyItsLayoutChangedCostsNothing() {
        FileDiffClassification file = FileDiffClassification.builder().file(FILE).cosmeticAdded(List.of(1)).cosmeticDeleted(List.of(1)).pureAdd(List.of(2, 3)).build();

        LinePrices prices = prices(file);

        assertEquals(0.5, prices.share(billed(FILE, Operation.MODIFY)));
        assertEquals(2, file.getCosmeticLines());
    }
    @Test
    void aMoveCostsTheSameWithinAFileAndAcrossTwo() {
        LinePrices within = prices(FileDiffClassification.builder().file(FILE).movedAdded(List.of(9)).movedDeleted(List.of(1)).build());
        LinePrices across = prices(
                FileDiffClassification.builder().file(FILE).movedDeleted(List.of(1)).build(),
                FileDiffClassification.builder().file("Bar.java").movedAdded(List.of(9)).build());

        assertEquals(MOVED_LINE, 2 * within.share(billed(FILE, Operation.MODIFY)));
        assertEquals(MOVED_LINE, across.share(billed(FILE, Operation.MODIFY)) + across.share(billed("Bar.java", Operation.MODIFY)));
        assertEquals(1, across.getCounts().getAdjusted(), "a change that is not empty never reports no lines");
    }
    @Test
    void aMoveCostsTheSameBetweenAUnitAndCodeOutsideTheUnits() {
        String table = "table.ts";
        CodeBlockEffort outside = billed(table, Operation.MODIFY).toBuilder().isOutsideUnits(true).effectiveLinesChanged(1).build();
        LinePrices outOfTheUnit = prices(
                FileDiffClassification.builder().file(FILE).movedDeleted(List.of(1)).build(),
                FileDiffClassification.builder().file(table).movedAdded(List.of(9)).build());
        LinePrices intoTheUnit = prices(
                FileDiffClassification.builder().file(FILE).movedAdded(List.of(9)).build(),
                FileDiffClassification.builder().file(table).movedDeleted(List.of(1)).build());

        assertEquals(MOVED_LINE, outOfTheUnit.share(billed(FILE, Operation.MODIFY)) + outOfTheUnit.linesPaid(100, List.of(outside)).get(table));
        assertEquals(MOVED_LINE, intoTheUnit.share(billed(FILE, Operation.MODIFY)) + intoTheUnit.linesPaid(100, List.of(outside)).get(table));
    }
    @Test
    void aRemovalKeepsOnlyWhatDidNotMoveAway() {
        LinePrices prices = prices(FileDiffClassification.builder().file(FILE).pureDelete(List.of(1)).movedDeleted(List.of(2, 3, 4)).build());

        assertEquals(0.25, prices.share(billed(FILE, Operation.DELETE)));
    }
    @Test
    void aFileWithoutAClassifiedLineKeepsItsWholeBill() {
        LinePrices prices = prices(FileDiffClassification.builder().file(FILE).build());

        assertTrue(prices.isEmpty());
        assertEquals(1.0, prices.share(billed(FILE, Operation.MODIFY)));
        assertEquals(1.0, prices.share(billed("Other.java", Operation.DELETE)));
    }
    /** git lists a file that became a symbolic link as deleted and added under one path */
    @Test
    void ofAPathListedTwiceTheLastEntryCounts() {
        LinePrices prices = prices(
                FileDiffClassification.builder().file(FILE).pureDelete(List.of(1, 2, 3)).build(),
                FileDiffClassification.builder().file(FILE).pureAdd(List.of(1)).build());

        assertEquals(0.0, prices.share(billed(FILE, Operation.DELETE)));
        assertEquals(1, prices.getCounts().getRaw());
    }
    @Test
    void whatWasWrittenLeavesOutTheLinesRemovedPastTheAddedOnes() {
        FileChange file = FileChange.builder().path(FILE).linesAdded(1).linesDeleted(11).build();

        assertEquals(12, LinePrices.changed(file));
        assertEquals(2, LinePrices.written(file));
    }
    private static LinePrices prices(FileDiffClassification... files) {
        return new LinePrices(DiffClassification.builder().perFile(List.of(files)).build(), MOVED_LINE);
    }
    private static CodeBlockEffort billed(String file, Operation operation) {
        return CodeBlockEffort.builder().file(file).operation(operation).build();
    }
    private static LinePair pair(int deleted, int added) {
        return LinePair.builder().deleted(deleted).added(added).build();
    }
}
