package io.codiqo.api.diff;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.function.Predicate;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.eclipse.jgit.patch.FileHeader;
import org.eclipse.jgit.patch.FormatError;
import org.eclipse.jgit.patch.HunkHeader;
import org.eclipse.jgit.patch.Patch;
import org.eclipse.jgit.util.RawParseUtils;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import lombok.Getter;

/**
 * A file's unified diff, read once: every changed line, and which of them count as work. This is the one place that
 * decides which lines count, so a file's totals, its change blocks, its moved lines and the lines its code units are
 * billed cannot disagree about it. An added line carries its new-file number and a deleted line its old-file number.
 *
 * <p>A line is <i>effective</i> when it is not blank, not a comment and not an import, as the file's
 * {@link IneffectiveLineFilter} reads them. A code unit's own added lines ({@link #getUnitAddedLines()}) keep the
 * imports: a line inside a unit is part of its body even where it reads like an import, while a file's imports are
 * written by the editor and are no work. Counting both by one rule would change the scores of stored commits.
 */
@Getter
public final class DiffLines {
    private static final byte ADDED_PREFIX = '+';
    private static final byte DELETED_PREFIX = '-';
    private static final byte CONTEXT_PREFIX = ' ';
    private static final byte LF = (byte) CharUtils.LF;

    private final Set<Integer> addedLines = Sets.newTreeSet();
    private final Set<Integer> deletedLines = Sets.newTreeSet();
    private final Set<Integer> unitAddedLines = Sets.newTreeSet();
    /** the content of each effective line, without its prefix */
    private final NavigableMap<Integer, String> effectiveAdded = Maps.newTreeMap();
    private final NavigableMap<Integer, String> effectiveDeleted = Maps.newTreeMap();
    /**
     * Maps an effective deleted line to its new-file anchor: the number of the next line the new file has. A deletion is
     * billed to the code unit whose new-file span holds its anchor, and a moved-out line is taken back from that unit by
     * the same anchor.
     */
    private final Map<Integer, Integer> deletedAnchors = Maps.newTreeMap();
    /** the runs of changed lines no unchanged line interrupts, in diff order; a run with no effective line is left out */
    private final List<ChangeBlock> blocks = Lists.newArrayList();

    private DiffLines(Patch patch, IneffectiveLineFilter filter) {
        for (FileHeader file : patch.getFiles()) {
            for (HunkHeader hunk : file.getHunks()) {
                readHunk(hunk, filter.commentFilter(), filter.commentOrImportFilter());
            }
        }
    }
    /** the effective deleted lines by the new-file line they are anchored to, trimmed, in diff order */
    public NavigableMap<Integer, List<String>> effectiveDeletedByAnchor() {
        NavigableMap<Integer, List<String>> toReturn = Maps.newTreeMap();
        effectiveDeleted.forEach((line, content) -> toReturn.computeIfAbsent(deletedAnchors.get(line), _ -> Lists.newArrayList()).add(content.trim()));
        return toReturn;
    }
    public boolean hasEffectiveChanges() {
        return BooleanUtils.or(new boolean[] { effectiveAdded.size() > 0, effectiveDeleted.size() > 0 });
    }
    private void readHunk(HunkHeader hunk, Predicate<String> comment, Predicate<String> commentOrImport) {
        byte[] buf = hunk.getBuffer();
        int end = hunk.getEndOffset();
        int oldLine = hunk.getOldImage().getStartLine();
        int newLine = hunk.getNewStartLine();

        List<Integer> runDeleted = Lists.newArrayList();
        List<Integer> runAdded = Lists.newArrayList();
        int ptr = RawParseUtils.nextLF(buf, hunk.getStartOffset());
        while (ptr < end) {
            int lineEnd = RawParseUtils.nextLF(buf, ptr);
            /**
             * A blank context line may come without its leading space (git's diff.suppressBlankEmpty writes it so). Anything
             * else is git's "\ No newline at end of file", which is no line of either file. It can stand between the
             * deleted and the added half of one block, so it does not end the block either.
             */
            switch (buf[ptr]) {
                case ADDED_PREFIX -> {
                    String content = content(buf, ptr, lineEnd);
                    addedLines.add(newLine);
                    if (counts(content, comment)) {
                        unitAddedLines.add(newLine);
                    }
                    if (counts(content, commentOrImport)) {
                        effectiveAdded.put(newLine, content);
                        runAdded.add(newLine);
                    }
                    newLine++;
                }
                case DELETED_PREFIX -> {
                    String content = content(buf, ptr, lineEnd);
                    deletedLines.add(oldLine);
                    if (counts(content, commentOrImport)) {
                        effectiveDeleted.put(oldLine, content);
                        deletedAnchors.put(oldLine, newLine);
                        runDeleted.add(oldLine);
                    }
                    oldLine++;
                }
                case CONTEXT_PREFIX, LF -> {
                    closeRun(runDeleted, runAdded);
                    oldLine++;
                    newLine++;
                }
                default -> {
                }
            }
            ptr = lineEnd;
        }
        closeRun(runDeleted, runAdded);
    }
    private void closeRun(List<Integer> runDeleted, List<Integer> runAdded) {
        if (BooleanUtils.or(new boolean[] { CollectionUtils.isNotEmpty(runDeleted), CollectionUtils.isNotEmpty(runAdded) })) {
            blocks.add(new ChangeBlock(List.copyOf(runDeleted), List.copyOf(runAdded)));
            runDeleted.clear();
            runAdded.clear();
        }
    }
    /**
     * @throws IllegalArgumentException for a diff git's own format does not allow, since a file read in part would be
     *                                  scored on the lines that happened to be readable
     */
    public static DiffLines read(String diff, IneffectiveLineFilter filter) {
        Patch patch = new Patch();
        byte[] bytes = diff.getBytes(StandardCharsets.UTF_8);
        patch.parse(bytes, 0, bytes.length);

        List<FormatError> errors = patch.getErrors().stream().filter(error -> error.getSeverity() == FormatError.Severity.ERROR).toList();
        if (CollectionUtils.isNotEmpty(errors)) {
            throw new IllegalArgumentException("failed to parse diff: " + errors);
        }
        return new DiffLines(patch, filter);
    }
    private static boolean counts(String content, Predicate<String> ineffective) {
        String trimmed = content.trim();
        return BooleanUtils.and(new boolean[] { BooleanUtils.negate(trimmed.isEmpty()), BooleanUtils.negate(ineffective.test(trimmed)) });
    }
    private static String content(byte[] buf, int lineStart, int lineEnd) {
        int contentStart = lineStart + 1;
        int contentEnd = lineEnd;
        if (contentEnd > contentStart && buf[contentEnd - 1] == LF) {
            contentEnd--;
        }
        return RawParseUtils.decode(StandardCharsets.UTF_8, buf, contentStart, contentEnd);
    }

    public static final class ChangeBlock extends ImmutablePair<List<Integer>, List<Integer>> {
        private static final long serialVersionUID = 1L;

        public ChangeBlock(List<Integer> deletedLines, List<Integer> addedLines) {
            super(deletedLines, addedLines);
        }
        public List<Integer> getDeletedLines() {
            return getLeft();
        }
        public List<Integer> getAddedLines() {
            return getRight();
        }
    }
}
