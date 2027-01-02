package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;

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
 * type is made of such lines, so an interface moved to another file reads as removed here and written there. A removed
 * line that the commit also adds, read without its spacing, is therefore no removal, each added line standing for
 * one.</li>
 * <li>A block too long for {@link ReflowedLines} keeps the surplus of its longer side as removed, which for a formatter
 * that joins lines is most of the block. Nothing tells a removal from a new layout there, so none is counted.</li>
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
        files.forEach((path, entry) -> {
            Map<Integer, String> added = changes.get(path).diffLines().getEffectiveAdded();
            Stream.concat(entry.getPureAdd().stream(), entry.getTrueModifyPairs().stream().map(LinePair::getAdded))
                    .forEach(line -> written.add(Spacing.withoutSpacing(added.get(line))));
        });

        Map<String, Integer> toReturn = Maps.newHashMap();
        files.forEach((path, entry) -> {
            DiffLines lines = changes.get(path).diffLines();
            Set<Integer> uncompared = uncomparedLines(lines, entry);
            toReturn.put(path, (int) entry.getPureDelete().stream()
                    .filter(not(uncompared::contains))
                    .filter(line -> BooleanUtils.negate(written.remove(Spacing.withoutSpacing(lines.getEffectiveDeleted().get(line)))))
                    .count());
        });
        return toReturn;
    }
    private static Set<Integer> uncomparedLines(DiffLines lines, FileDiffClassification entry) {
        Set<Integer> removed = Sets.newHashSet(entry.getPureDelete());
        Set<Integer> toReturn = Sets.newHashSet();
        for (ChangeBlock block : lines.getBlocks()) {
            if (CollectionUtils.containsAny(removed, block.getDeletedLines())) {
                List<String> deleted = unmoved(block.getDeletedLines(), entry.getMovedDeleted(), lines.getEffectiveDeleted());
                List<String> added = unmoved(block.getAddedLines(), entry.getMovedAdded(), lines.getEffectiveAdded());
                if (ReflowedLines.isTooLong(deleted, added)) {
                    toReturn.addAll(block.getDeletedLines());
                }
            }
        }
        return toReturn;
    }
    private static List<String> unmoved(Collection<Integer> block, Collection<Integer> moved, Map<Integer, String> contentByLine) {
        return block.stream().filter(not(Set.copyOf(moved)::contains)).map(contentByLine::get).toList();
    }
}
