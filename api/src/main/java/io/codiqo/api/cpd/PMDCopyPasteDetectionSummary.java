package io.codiqo.api.cpd;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.BitSet;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.List;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.DuplicateMark;
import io.codiqo.api.IndexingSummary;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import lombok.Getter;
import lombok.experimental.Accessors;

@Getter
@Accessors(fluent = true)
public class PMDCopyPasteDetectionSummary implements CopyPasteDetectionSummary {
    private final Map<CodeBlockInfo, Set<CodeBlockInfo>> copyPasteFrom = Maps.newLinkedHashMap();
    private final Set<Set<CodeBlockInfo>> copyPasteNew = Sets.newLinkedHashSet();
    private final Set<DuplicationMatch> affected = Sets.newLinkedHashSet();
    private final List<CloneLocations> clones;
    private final Map<File, Integer> tokensPerFile;
    private static final int READ_BUFFER_BYTES = 64 * 1024;

    private final int duplicatedLines;
    private final int scannedLines;

    public PMDCopyPasteDetectionSummary(
            Map<File, Integer> tokensPerFile,
            Set<DuplicationMatch> matches,
            IndexingSummary summary,
            CommitAnalysis analysis,
            boolean keepClones) {
        this.tokensPerFile = Objects.requireNonNull(tokensPerFile);

        List<CloneLocations> kept = List.of();
        if (keepClones) {
            kept = matches.stream()
                    .map(match -> new CloneLocations(match.getLineCount(), match.getTokenCount(), spans(match)))
                    .toList();
        }
        this.clones = kept;

        /**
         * Measured over every match, before the commit filter below narrows the set: a duplication density describes
         * the codebase, so both of its sides have to be drawn from everything the detector read.
         */
        this.duplicatedLines = countDuplicatedLines(matches);
        this.scannedLines = countSourceLines(tokensPerFile.keySet());

        matches.forEach(match -> {
            Collection<File> locations = analysis.locations();
            for (DuplicateMark mark : match) {
                if (locations.contains(mark.getFile())) {
                    int markStart = mark.getLocation().getStartLine();
                    int markEnd = mark.getLocation().getEndLine();

                    for (FileAnalysis fileAnalysis : analysis) {
                        if (mark.getFile().equals(fileAnalysis.getFile())) {
                            for (AffectedSymbolInfo symbol : fileAnalysis.getPotentiallyAffectedSymbols()) {
                                if (symbol.getLocation().getStartLine() <= markStart && markEnd <= symbol.getLocation().getEndLine()) {
                                    symbol.block().ifPresent(_ -> {
                                        affected.add(match);
                                    });
                                }
                            }
                        }
                    }
                }
            }
        });

        matches.forEach(match -> {
            if (affected.contains(match)) {
                for (DuplicateMark mark : match) {
                    Collection<CodeBlockInfo> blocks = summary.getBlocks().get(mark.getFile());
                    int markStart = mark.getLocation().getStartLine();
                    int markEnd = mark.getLocation().getEndLine();
                    for (CodeBlockInfo block : blocks) {
                        if (block.getLocation().getStartLine() <= markStart && markEnd <= block.getLocation().getEndLine()) {
                            match.accept(block);
                            mark.accept(block);
                        }
                    }
                }
            }
        });

        affected.forEach(match -> {
            Set<CodeBlockInfo> modifiedSet = Sets.newLinkedHashSet();
            Set<CodeBlockInfo> staticSet = Sets.newLinkedHashSet();

            for (DuplicateMark mark : match) {
                mark.block().ifPresent(block -> {
                    if (analysis.isPresent(mark.getFile(), block)) {
                        modifiedSet.add(block);
                    } else {
                        staticSet.add(block);
                    }
                });
            }

            if (staticSet.isEmpty()) {
                copyPasteNew.add(modifiedSet);
            } else {
                for (CodeBlockInfo it : modifiedSet) {
                    copyPasteFrom.computeIfAbsent(it, _ -> Sets.newLinkedHashSet()).addAll(staticSet);
                }
            }
        });
    }
    @Override
    public List<CloneLocations> clones() {
        return clones;
    }
    private static List<CloneLocations.Span> spans(DuplicationMatch match) {
        List<CloneLocations.Span> toReturn = Lists.newArrayList();
        for (DuplicateMark mark : match) {
            toReturn.add(new CloneLocations.Span(mark.getFile(), mark.getLocation().getStartLine(), mark.getLocation().getEndLine()));
        }
        return toReturn;
    }
    @VisibleForTesting
    public static int countDuplicatedLines(Set<DuplicationMatch> matches) {
        Map<File, BitSet> linesByFile = Maps.newHashMap();

        for (DuplicationMatch match : matches) {
            for (DuplicateMark mark : match) {
                BitSet lines = linesByFile.computeIfAbsent(mark.getFile(), _ -> new BitSet());
                lines.set(mark.getLocation().getStartLine(), mark.getLocation().getEndLine() + 1);
            }
        }

        return linesByFile.values().stream().mapToInt(BitSet::cardinality).sum();
    }
    @VisibleForTesting
    public static int countSourceLines(Collection<File> files) {
        int toReturn = 0;
        byte[] buffer = new byte[READ_BUFFER_BYTES];

        for (File file : files) {
            try (InputStream in = Files.newInputStream(file.toPath())) {
                int read;
                int last = -1;
                while ((read = in.read(buffer)) > 0) {
                    for (int i = 0; i < read; i++) {
                        if (buffer[i] == CharUtils.LF) {
                            toReturn++;
                        }
                    }
                    last = buffer[read - 1];
                }
                if (BooleanUtils.and(new boolean[] { last >= 0, last != CharUtils.LF })) {
                    toReturn++;
                }
            } catch (IOException err) {
                continue;
            }
        }
        return toReturn;
    }
}
