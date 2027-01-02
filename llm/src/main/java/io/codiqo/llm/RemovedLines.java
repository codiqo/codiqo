package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multiset;

import io.codiqo.api.diff.DiffLines.ChangeBlock;
import io.codiqo.api.diff.DiffLines;
import io.codiqo.api.diff.Spacing;
import io.codiqo.lang.config.FileKind;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringResponse.DiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.FileDiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.LinePair;
import lombok.experimental.UtilityClass;

/**
 * How many lines each file of a language with code outside its units lost for good. The classification's pure deletions
 * are not that number in two cases, and the deletion reward would pay for work nobody did:
 * <ul>
 * <li>{@link MovedLineDetector} leaves lines of fewer than three words alone, since most of them stand in many places. A
 * type is made of such lines, so an interface moved to another file reads as removed here and written there. A removed
 * line that the commit also writes, read without its spacing, is therefore no removal, each written line standing for
 * one. A line without a word, such as a closing bracket, says nothing by its text, since unrelated new code is full of
 * them: of these, a file lost the same share as of its lines with words, moved ones included.</li>
 * <li>A block too long for {@link ReflowedLines} keeps the surplus of its longer side as removed, which for a formatter
 * that joins lines is most of the block. There, no more lines are removed than the words the block lost make up: a
 * formatter keeps them all, while a few lines written in place of a long table hold few of its words.</li>
 * </ul>
 */
@UtilityClass
public class RemovedLines {
    public Map<String, Integer> count(LlmScoringRequest request, DiffClassification classification) {
        Map<String, FileChange> changes = Maps.newHashMap();
        for (FileChange change : CollectionUtils.emptyIfNull(request.getFileChanges())) {
            if (BooleanUtils.and(new boolean[] { change.isLinesJustificationRequired(), StringUtils.isNotBlank(change.getDiff()),
                    FileKinds.of(change.getPath()).filter(FileKind::isCodeOutsideUnits).isPresent() })) {
                changes.put(change.getPath(), change);
            }
        }

        Map<String, FileDiffClassification> files = Maps.newLinkedHashMap();
        classification.getPerFile().stream().filter(entry -> changes.containsKey(entry.getFile())).forEach(entry -> files.put(entry.getFile(), entry));

        Multiset<String> written = HashMultiset.create();
        List<String> replaced = Lists.newArrayList();
        List<DeletedBlock> blocks = Lists.newArrayList();
        files.forEach((path, entry) -> {
            DiffLines lines = changes.get(path).diffLines();
            Stream.concat(entry.getPureAdd().stream(), entry.getTrueModifyPairs().stream().map(LinePair::getAdded))
                    .forEach(line -> written.add(Spacing.withoutSpacing(lines.getEffectiveAdded().get(line))));
            entry.getTrueModifyPairs().forEach(pair -> replaced.add(Spacing.withoutSpacing(lines.getEffectiveDeleted().get(pair.getDeleted()))));

            Set<Integer> pureDelete = Set.copyOf(entry.getPureDelete());
            Set<Integer> moved = Set.copyOf(entry.getMovedDeleted());
            Set<Integer> movedIn = Set.copyOf(entry.getMovedAdded());
            for (ChangeBlock block : lines.getBlocks()) {
                blocks.add(new DeletedBlock(path,
                        withWords(block.getDeletedLines().stream().filter(pureDelete::contains).toList(), lines.getEffectiveDeleted()),
                        mostRemoved(
                                block.getDeletedLines().stream().filter(not(moved::contains)).map(lines.getEffectiveDeleted()::get).toList(),
                                block.getAddedLines().stream().filter(not(movedIn::contains)).map(lines.getEffectiveAdded()::get).toList())));
            }
        });

        /** rows renumbered in one file write the values they replace again, which are no move out of another file */
        replaced.forEach(written::remove);

        /** the blocks with a limit keep few removals anyway, so the written lines go to the others first */
        Map<String, Integer> removedWithWords = Maps.newHashMap();
        blocks.sort(Comparator.comparing(block -> block.getLimit().isPresent()));
        for (DeletedBlock block : blocks) {
            int unwritten = (int) block.getWithWords().stream().filter(line -> BooleanUtils.negate(written.remove(Spacing.withoutSpacing(line)))).count();
            removedWithWords.merge(block.getFile(), Math.min(unwritten, block.getLimit().orElse(unwritten)), Integer::sum);
        }

        Map<String, Integer> toReturn = Maps.newHashMap();
        files.forEach((path, entry) -> {
            Map<Integer, String> deleted = changes.get(path).diffLines().getEffectiveDeleted();
            int removed = removedWithWords.getOrDefault(path, 0);
            long withWords = withWords(entry.getPureDelete(), deleted).size();
            double share = removed / (double) Math.max(1, withWords + withWords(entry.getMovedDeleted(), deleted).size());
            toReturn.put(path, removed + (int) Math.round((entry.getPureDelete().size() - withWords) * share));
        });
        return toReturn;
    }
    /** how many of a block's lines with words can be gone for good, if it is too long for its lines to tell */
    private static OptionalInt mostRemoved(List<String> deleted, List<String> added) {
        OptionalInt toReturn = OptionalInt.empty();
        if (ReflowedLines.isTooLong(deleted, added)) {
            double kept = words(added) / (double) Math.max(1, words(deleted));
            toReturn = OptionalInt.of((int) Math.round(deleted.stream().filter(line -> ReflowedLines.words(line) > 0).count() * Math.max(0.0, 1.0 - kept)));
        }
        return toReturn;
    }
    private static long words(List<String> lines) {
        return lines.stream().mapToLong(ReflowedLines::words).sum();
    }
    private static List<String> withWords(Collection<Integer> lines, Map<Integer, String> contentByLine) {
        return lines.stream().map(contentByLine::get).filter(line -> ReflowedLines.words(line) > 0).toList();
    }

    /** the removed lines of a block that hold a word, and how many of them can be gone for good when that is limited */
    private static final class DeletedBlock extends ImmutableTriple<String, List<String>, OptionalInt> {
        private static final long serialVersionUID = 1L;

        private DeletedBlock(String file, List<String> withWords, OptionalInt limit) {
            super(file, withWords, limit);
        }
        private String getFile() {
            return getLeft();
        }
        private List<String> getWithWords() {
            return getMiddle();
        }
        private OptionalInt getLimit() {
            return getRight();
        }
    }
}
