package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Maps;
import com.google.common.collect.Multiset;
import com.google.common.collect.Sets;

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
 * type is made of such lines, so an interface moved to another file reads as removed here and written there. Such a line
 * is no removal when the commit also writes it, read without its spacing, either as the only line of that text or beside
 * the same neighbour; the text alone would let the closing braces of unrelated new code cancel a real removal. Each
 * written line stands for one.</li>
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
        Multiset<String> texts = HashMultiset.create();
        Set<Pair<String, String>> writtenNeighbours = Sets.newHashSet();
        files.forEach((path, entry) -> {
            DiffLines lines = changes.get(path).diffLines();
            Stream.concat(entry.getPureAdd().stream(), entry.getTrueModifyPairs().stream().map(LinePair::getAdded))
                    .forEach(line -> written.add(Spacing.withoutSpacing(lines.getEffectiveAdded().get(line))));
            Stream.of(lines.getEffectiveAdded(), lines.getEffectiveDeleted())
                    .forEach(side -> side.values().forEach(text -> texts.add(Spacing.withoutSpacing(text))));
            lines.getBlocks().forEach(block -> writtenNeighbours.addAll(neighbours(texts(block.getAddedLines(), lines.getEffectiveAdded()))));
        });

        Map<String, Integer> toReturn = Maps.newHashMap();
        files.forEach((path, entry) -> {
            DiffLines lines = changes.get(path).diffLines();
            Set<Integer> pureDelete = Set.copyOf(entry.getPureDelete());
            int removed = 0;
            for (ChangeBlock block : lines.getBlocks()) {
                List<Integer> deletedLines = List.copyOf(block.getDeletedLines());
                List<String> deleted = texts(deletedLines, lines.getEffectiveDeleted());
                int removedFromBlock = 0;
                for (int i = 0; i < deleted.size(); i++) {
                    if (pureDelete.contains(deletedLines.get(i))) {
                        String text = deleted.get(i);
                        boolean moved = BooleanUtils.or(new boolean[] { texts.count(text) == 2,
                                CollectionUtils.containsAny(writtenNeighbours, neighbours(deleted.subList(Math.max(0, i - 1), Math.min(deleted.size(), i + 2)))) });
                        if (BooleanUtils.negate(moved && written.remove(text))) {
                            removedFromBlock++;
                        }
                    }
                }
                removed += Math.min(removedFromBlock, mostRemoved(block, lines, entry));
            }
            toReturn.put(path, removed);
        });
        return toReturn;
    }
    private static int mostRemoved(ChangeBlock block, DiffLines lines, FileDiffClassification entry) {
        List<String> deleted = unmoved(block.getDeletedLines(), entry.getMovedDeleted(), lines.getEffectiveDeleted());
        List<String> added = unmoved(block.getAddedLines(), entry.getMovedAdded(), lines.getEffectiveAdded());
        int toReturn = deleted.size();
        if (ReflowedLines.isTooLong(deleted, added)) {
            double kept = words(added) / (double) Math.max(1, words(deleted));
            toReturn = (int) Math.round(deleted.size() * Math.max(0.0, 1.0 - kept));
        }
        return toReturn;
    }
    /** each line with the one below it, for the pairs that hold a word: two closing brackets stand together everywhere */
    private static Set<Pair<String, String>> neighbours(List<String> texts) {
        return IntStream.range(1, texts.size())
                .mapToObj(i -> Pair.of(texts.get(i - 1), texts.get(i)))
                .filter(pair -> words(List.of(pair.getLeft(), pair.getRight())) > 0)
                .collect(Collectors.toSet());
    }
    private static long words(List<String> texts) {
        return texts.stream().mapToLong(text -> MovedLineDetector.WORD_TOKEN.matcher(text).results().count()).sum();
    }
    private static List<String> texts(Collection<Integer> block, Map<Integer, String> contentByLine) {
        return block.stream().map(contentByLine::get).map(Spacing::withoutSpacing).toList();
    }
    private static List<String> unmoved(Collection<Integer> block, Collection<Integer> moved, Map<Integer, String> contentByLine) {
        return block.stream().filter(not(Set.copyOf(moved)::contains)).map(contentByLine::get).toList();
    }
}
