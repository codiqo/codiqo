package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.Lists;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;

import io.codiqo.api.diff.DiffLines;
import io.codiqo.api.diff.DiffLines.ChangeBlock;
import io.codiqo.api.diff.Spacing;
import io.codiqo.lang.config.FileKind;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.MovedLineDetector.MoveCandidate;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringResponse.DiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.FileDiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.LinePair;
import lombok.experimental.UtilityClass;

/**
 * Classifies every effective changed line of a commit from the diff itself: the lines of the confirmed moves
 * (relocated code, {@link MovedLineDetector}'s candidates that {@code FinalScoreCalculator.relocations} confirms) leave
 * the blocks first, then the lines whose only change is their spacing, and within each {@link ChangeBlock} the rest are
 * paired {@code min(D, A)} in diff order while the longer side's excess becomes pure additions or deletions. Each line
 * therefore lands in exactly one bucket, and a file's buckets add up to its effective line counts, which the per-file
 * factor in {@code FinalScoreCalculator} depends on.
 */
@UtilityClass
public class DiffClassificationDeriver {
    /**
     * The most cells of the table a block's respaced lines are paired in: about a thousand lines on each side, an int
     * array of about four megabytes, held only while one block is read.
     */
    private static final long MAX_PAIRING_CELLS = 1_000L * 1_000;

    public DiffClassification derive(LlmScoringRequest request, List<MoveCandidate> moves) {
        ConfirmedMoves confirmed = new ConfirmedMoves(moves);
        List<FileDiffClassification> perFile = Lists.newArrayList();
        int totalAdded = 0;
        int totalDeleted = 0;
        for (FileChange fc : CollectionUtils.emptyIfNull(request.getFileChanges())) {
            if (fc.isLinesJustificationRequired() && StringUtils.isNotBlank(fc.getDiff())) {
                perFile.add(deriveFile(fc, confirmed));
                totalAdded += fc.getLinesAdded();
                totalDeleted += fc.getLinesDeleted();
            }
        }

        return DiffClassification.builder()
                .confirmedMoveIds(moves.stream().map(MoveCandidate::getId).collect(Collectors.toList()))
                .movedPairs(moves.stream().map(DiffClassificationDeriver::movedPair).collect(Collectors.toList()))
                .perFile(perFile)
                .totalLinesAddedRaw(totalAdded)
                .totalLinesDeletedRaw(totalDeleted)
                .build();
    }
    private FileDiffClassification deriveFile(FileChange fc, ConfirmedMoves confirmed) {
        DiffLines diffLines = fc.diffLines();
        /**
         * Moves are confirmed by path, and git lists a file that became a symbolic link, or stopped being one, as
         * deleted and added under one path: each entry takes only the moved lines its own diff has, or the added half
         * would be discounted for the lines the deleted half lost.
         */
        Set<Integer> movedAdded = Sets.filter(confirmed.addedFor(fc.getPath()), diffLines.getEffectiveAdded()::containsKey);
        Set<Integer> movedDeleted = Sets.filter(confirmed.deletedFor(fc.getPath()), diffLines.getEffectiveDeleted()::containsKey);
        RespacedLines cosmetic = respacedLines(fc.getPath(), diffLines, movedDeleted, movedAdded);
        if (FileKinds.of(fc.getPath()).filter(FileKind::isFormatterOwned).isPresent()) {
            addReflowedLines(diffLines, movedDeleted, movedAdded, cosmetic);
        }

        List<LinePair> modifyPairs = Lists.newArrayList();
        List<Integer> pureAdd = Lists.newArrayList();
        List<Integer> pureDelete = Lists.newArrayList();
        for (ChangeBlock block : diffLines.getBlocks()) {
            List<Integer> deleted = block.getDeletedLines().stream()
                    .filter(not(cosmetic.getDeleted()::contains))
                    .filter(not(movedDeleted::contains))
                    .toList();
            List<Integer> added = block.getAddedLines().stream()
                    .filter(not(cosmetic.getAdded()::contains))
                    .filter(not(movedAdded::contains))
                    .toList();

            int pairCount = Math.min(deleted.size(), added.size());
            for (int i = 0; i < pairCount; i++) {
                modifyPairs.add(LinePair.builder().deleted(deleted.get(i)).added(added.get(i)).build());
            }

            pureDelete.addAll(deleted.subList(pairCount, deleted.size()));
            pureAdd.addAll(added.subList(pairCount, added.size()));
        }

        return FileDiffClassification.builder()
                .file(fc.getPath())
                .cosmeticAdded(Lists.newArrayList(cosmetic.getAdded()))
                .cosmeticDeleted(Lists.newArrayList(cosmetic.getDeleted()))
                .trueModifyPairs(modifyPairs)
                .pureAdd(pureAdd)
                .pureDelete(pureDelete)
                .movedAdded(Lists.newArrayList(movedAdded))
                .movedDeleted(Lists.newArrayList(movedDeleted))
                .build();
    }
    /**
     * The lines of a free-form file whose only change is their spacing ({@link Spacing}): a deleted and an added line of
     * one block that read the same once their spacing is set aside, so {@code foo(a,  b)} to {@code foo(a, b)} costs no
     * effort. The diff ignores a re-indent of a free-form file but not the spacing inside a line, and nothing else marks
     * such a line. A file of any other kind has none: in Python or YAML the same whitespace changes the program.
     *
     * <p>A confirmed move keeps its lines, so a moved line takes no part. The move detector compares a line's tokens and
     * offers a line re-spaced in place as moved onto itself, so a run of such lines, each beside another, is confirmed as
     * a relocation and keeps costing the moved-line fraction of a line rather than nothing: taking those moves back
     * would have to decide again which lines relocate, after move confirmation already has.
     *
     * <p>A block's lines pair by the longest run they share in diff order, so a block that reorders lines keeps the
     * reordering as work. A block with more than {@link #MAX_PAIRING_CELLS} cells to compare pairs only in diff order,
     * line by line, and only when both sides have as many lines, which is what a formatter pass over a whole file is.
     */
    private static RespacedLines respacedLines(String file, DiffLines diffLines, Set<Integer> movedDeleted, Set<Integer> movedAdded) {
        RespacedLines toReturn = new RespacedLines(Sets.newTreeSet(), Sets.newTreeSet());
        if (FileKinds.of(file).filter(FileKind::isFreeFormWhitespace).isPresent()) {
            for (ChangeBlock block : diffLines.getBlocks()) {
                List<Integer> deleted = block.getDeletedLines().stream().filter(not(movedDeleted::contains)).toList();
                List<Integer> added = block.getAddedLines().stream().filter(not(movedAdded::contains)).toList();
                /** a block that only adds or only deletes pairs nothing, so its lines are neither read nor tabled */
                if (BooleanUtils.and(new boolean[] { CollectionUtils.isNotEmpty(deleted), CollectionUtils.isNotEmpty(added) })) {
                    List<String> deletedReads = deleted.stream().map(diffLines.getEffectiveDeleted()::get).map(Spacing::withoutSpacing).toList();
                    List<String> addedReads = added.stream().map(diffLines.getEffectiveAdded()::get).map(Spacing::withoutSpacing).toList();
                    for (Pair<Integer, Integer> pair : pairReads(deletedReads, addedReads)) {
                        toReturn.getDeleted().add(deleted.get(pair.getLeft()));
                        toReturn.getAdded().add(added.get(pair.getRight()));
                    }
                }
            }
        }
        return toReturn;
    }
    /** adds the lines of each block whose only change is their layout ({@link ReflowedLines}) to the cosmetic ones */
    private static void addReflowedLines(DiffLines diffLines, Set<Integer> movedDeleted, Set<Integer> movedAdded, RespacedLines cosmetic) {
        for (ChangeBlock block : diffLines.getBlocks()) {
            List<Integer> deleted = block.getDeletedLines().stream().filter(not(movedDeleted::contains)).toList();
            List<Integer> added = block.getAddedLines().stream().filter(not(movedAdded::contains)).toList();
            /** a block that only adds or only deletes has nothing to compare, so its lines are not read */
            if (BooleanUtils.and(new boolean[] { CollectionUtils.isNotEmpty(deleted), CollectionUtils.isNotEmpty(added) })) {
                ReflowedLines reflowed = ReflowedLines.of(
                        deleted.stream().map(diffLines.getEffectiveDeleted()::get).toList(),
                        added.stream().map(diffLines.getEffectiveAdded()::get).toList());
                reflowed.getDeleted().forEach(index -> cosmetic.getDeleted().add(deleted.get(index)));
                reflowed.getAdded().forEach(index -> cosmetic.getAdded().add(added.get(index)));
            }
        }
    }
    /**
     * The indexes of the deleted and added lines that read the same, paired by their longest common subsequence, or, above
     * {@link #MAX_PAIRING_CELLS}, in diff order when both sides are as long. The comparison table is one flat array of
     * {@code (deleted + 1) * (added + 1)} cells.
     */
    private static List<Pair<Integer, Integer>> pairReads(List<String> deleted, List<String> added) {
        List<Pair<Integer, Integer>> toReturn = Lists.newArrayList();
        long cells = (long) (deleted.size() + 1) * (added.size() + 1);
        if (cells > MAX_PAIRING_CELLS) {
            if (deleted.size() == added.size()) {
                for (int i = 0; i < deleted.size(); i++) {
                    if (deleted.get(i).equals(added.get(i))) {
                        toReturn.add(Pair.of(i, i));
                    }
                }
            }
            return toReturn;
        }

        int width = added.size() + 1;
        int[] common = new int[(int) cells];
        for (int i = deleted.size() - 1; i >= 0; i--) {
            for (int j = added.size() - 1; j >= 0; j--) {
                common[i * width + j] = deleted.get(i).equals(added.get(j)) ? common[(i + 1) * width + j + 1] + 1 : Math.max(common[(i + 1) * width + j], common[i * width + j + 1]);
            }
        }

        int i = 0;
        int j = 0;
        while (BooleanUtils.and(new boolean[] { i < deleted.size(), j < added.size() })) {
            if (deleted.get(i).equals(added.get(j))) {
                toReturn.add(Pair.of(i++, j++));
            } else if (common[(i + 1) * width + j] >= common[i * width + j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        return toReturn;
    }
    /** the stored form of a move, {@code fromFile:fromLine->toFile:toLine}, an old-file line and a new-file one */
    private static String movedPair(MoveCandidate move) {
        return move.getFromFile() + ":" + move.getFromLine() + "->" + move.getToFile() + ":" + move.getToLine();
    }

    /** the deleted (old-file) and added (new-file) lines of a file whose only change is their spacing */
    private static final class RespacedLines extends ImmutablePair<Set<Integer>, Set<Integer>> {
        private static final long serialVersionUID = 1L;

        private RespacedLines(Set<Integer> deleted, Set<Integer> added) {
            super(deleted, added);
        }
        private Set<Integer> getDeleted() {
            return getLeft();
        }
        private Set<Integer> getAdded() {
            return getRight();
        }
    }

    /** the moved lines of each file: a move across files has its deleted side in one and its added side in the other */
    private static final class ConfirmedMoves extends ImmutablePair<SetMultimap<String, Integer>, SetMultimap<String, Integer>> {
        private static final long serialVersionUID = 1L;

        private ConfirmedMoves(List<MoveCandidate> moves) {
            super(MultimapBuilder.hashKeys().treeSetValues().build(), MultimapBuilder.hashKeys().treeSetValues().build());
            for (MoveCandidate move : moves) {
                getLeft().put(move.getFromFile(), move.getFromLine());
                getRight().put(move.getToFile(), move.getToLine());
            }
        }
        private Set<Integer> deletedFor(String file) {
            return getLeft().get(file);
        }
        private Set<Integer> addedFor(String file) {
            return getRight().get(file);
        }
    }
}
