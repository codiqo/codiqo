package io.codiqo.llm;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;

import io.codiqo.llm.MovedLineDetector.MoveCandidate;
import io.codiqo.llm.VolumeScoreCalculator.CodeBlockEffort;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringResponse.DiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.FileDiffClassification;
import lombok.Value;

/**
 * What the changed lines of a commit cost. A change is first billed for a number of lines read off its file's line
 * counts ({@link #changed}, {@link #written}) or its unit's, and once the commit's moves are confirmed it keeps the
 * {@link #share} of that bill its file's lines are worth: a changed line is one deleted and one added line and costs
 * one, a moved line costs a fraction, and a line whose only change is its layout costs nothing.
 */
public final class LinePrices {
    private static final Shares WHOLE = new Shares(1.0, 1.0);

    private final DiffClassification classification;
    private final Map<String, FileDiffClassification> files = Maps.newLinkedHashMap();
    private final Map<String, Shares> shares = Maps.newHashMap();
    private final Counts counts;

    public LinePrices(LlmScoringRequest request, List<MoveCandidate> confirmedMoves, double movedLineCoefficient) {
        this(DiffClassificationDeriver.derive(request, confirmedMoves), movedLineCoefficient);
    }
    @VisibleForTesting
    public LinePrices(DiffClassification classification, double movedLineCoefficient) {
        this.classification = classification;
        countLines(classification);

        /**
         * Git lists a file that became a symbolic link, or stopped being one, as deleted and added under one path. The
         * shares are kept by path, so only the path's last entry counts: adding up both would report raw lines the
         * path's share was not computed from.
         */
        classification.getPerFile().forEach(entry -> files.put(entry.getFile(), entry));

        int cosmetic = 0;
        int pairs = 0;
        int moved = 0;
        int raw = 0;
        double adjusted = 0.0;
        for (Entry<String, FileDiffClassification> file : files.entrySet()) {
            FileDiffClassification entry = file.getValue();
            int pureDelete = CollectionUtils.size(entry.getPureDelete());
            int rawLines = entry.getCosmeticLines() + 2 * entry.getPairsCollapsed() + entry.getPureAddDeleteLines()
                    + CollectionUtils.size(entry.getInPlaceCollapsedAdded()) + entry.getMovedLines();
            if (rawLines > 0) {
                /**
                 * Each side of a moved pair charges movedLineCoefficient/2 to its own file. A same-file move therefore
                 * costs the full coefficient, a cross-file move splits it between the source and destination files, and
                 * the sum over files is pairs × coefficient either way. Charging the full coefficient per side would bill
                 * every move twice.
                 */
                double effectiveLines = entry.getPairsCollapsed() + entry.getPureAddDeleteLines() + entry.getMovedLines() * movedLineCoefficient / 2.0;
                shares.put(file.getKey(), new Shares(effectiveLines / rawLines, pureDelete / (double) rawLines));

                cosmetic += entry.getCosmeticLines();
                pairs += entry.getPairsCollapsed();
                moved += entry.getMovedLines();
                raw += rawLines;
                adjusted += effectiveLines;
            }
        }

        /**
         * A moved-only commit can yield a fractional adjusted total below 0.5 (for example one pair at the default
         * coefficient gives 0.25), which rounds to 0. Reporting 0 effective lines for a non-empty change would
         * mislead API consumers, so any positive fraction is clamped to at least 1.
         */
        int adjustedLines = (int) Math.round(adjusted);
        if (adjusted > 0) {
            adjustedLines = Math.max(1, adjustedLines);
        }
        counts = new Counts(raw, adjustedLines, cosmetic, pairs, moved);
    }
    /**
     * The share of its bill a unit, or a file billed as one, keeps. What is billed as a removal keeps only its file's
     * genuine removals: a moved-out line is already paid for on the added side, so a method relocated to another file
     * earns nothing on the deleted one. A file without a classified line keeps the whole bill.
     */
    public double share(CodeBlockEffort billed) {
        Shares file = shares.getOrDefault(billed.getFile(), WHOLE);
        return billed.getOperation() == LlmScoringRequest.Operation.DELETE ? file.getOfRemoval() : file.getOfChange();
    }
    /** whether no file of the commit has a classified line, so every bill stays whole */
    public boolean isEmpty() {
        return shares.isEmpty();
    }
    public DiffClassification getClassification() {
        return classification;
    }
    /** each path's lines by what happened to them */
    public Map<String, FileDiffClassification> getFiles() {
        return files;
    }
    public Counts getCounts() {
        return counts;
    }
    /** every changed line of the file, both sides of a changed line counted, which its share halves again */
    public static int changed(FileChange file) {
        return file.getLinesAdded() + file.getLinesDeleted();
    }
    /** the file's added lines and as many deleted ones, since a changed value is one of each */
    public static int written(FileChange file) {
        return file.getLinesAdded() + Math.min(file.getLinesAdded(), file.getLinesDeleted());
    }
    /** writes the number of lines of each kind into the classification, where the stored analysis reports them */
    private static void countLines(DiffClassification classification) {
        for (FileDiffClassification entry : classification.getPerFile()) {
            entry.setCosmeticLines(sizes(entry.getCosmeticAdded(), entry.getCosmeticDeleted()));
            entry.setPairsCollapsed(sizes(entry.getInPlaceModifyPairs(), entry.getTrueModifyPairs()));
            entry.setPureAddDeleteLines(sizes(entry.getPureAdd(), entry.getPureDelete()));
            entry.setMovedLines(sizes(entry.getMovedAdded(), entry.getMovedDeleted()));
        }

        classification.setCosmeticLines(classification.getPerFile().stream().mapToInt(FileDiffClassification::getCosmeticLines).sum());
        classification.setPairsCollapsed(classification.getPerFile().stream().mapToInt(FileDiffClassification::getPairsCollapsed).sum());
        classification.setPureAddDeleteLines(classification.getPerFile().stream().mapToInt(FileDiffClassification::getPureAddDeleteLines).sum());
        classification.setMovedLines(classification.getPerFile().stream().mapToInt(FileDiffClassification::getMovedLines).sum());
    }
    private static int sizes(Collection<?> first, Collection<?> second) {
        return CollectionUtils.size(first) + CollectionUtils.size(second);
    }

    /** the line counts of the whole commit, as the volume score reports them */
    @Value
    public static class Counts {
        int raw;
        int adjusted;
        int cosmetic;
        int pairs;
        int moved;
    }

    private static final class Shares extends ImmutablePair<Double, Double> {
        private static final long serialVersionUID = 1L;

        private Shares(double ofChange, double ofRemoval) {
            super(ofChange, ofRemoval);
        }
        private double getOfChange() {
            return getLeft();
        }
        private double getOfRemoval() {
            return getRight();
        }
    }
}
