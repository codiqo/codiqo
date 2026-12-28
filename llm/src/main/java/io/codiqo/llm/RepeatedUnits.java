package io.codiqo.llm;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.diff.DiffLines;
import io.codiqo.lang.config.FileKind;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.VolumeScoreCalculator.CodeBlockEffort;
import io.codiqo.llm.VolumeScoreCalculator.PreComputedScores;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import lombok.experimental.UtilityClass;

/**
 * The units of a commit that repeat a change made to a unit of the same name in another file: a queue written for one
 * application and copied into three more, or one guard added to the same action of eight. The units must share their
 * name and the tokens the change added and removed, so two functions that merely look alike are never repeats.
 *
 * <p>Read from the diff, not from the units' bodies or the clones: a hidden-source submission carries neither, and its
 * diff keeps equal words equal, so it finds the same repeats.
 */
@UtilityClass
public class RepeatedUnits {
    /**
     * The keys ({@link VolumeScoreCalculator#blockKey}) of every repeat but the one worth most, by its effort and its
     * label's coefficient: the labels of equal units can differ, and the work is worth what its best copy says.
     */
    public Set<Pair<String, String>> find(LlmScoringRequest request, PreComputedScores preComputed, Map<Pair<String, String>, Double> perBlockCoeff) {
        Map<Pair<String, String>, Double> worth = Maps.newHashMap();
        for (CodeBlockEffort effort : CollectionUtils.emptyIfNull(preComputed.getCodeBlockEfforts())) {
            Pair<String, String> key = VolumeScoreCalculator.blockKey(effort.getFile(), effort.getSignature());
            worth.put(key, effort.getEffort() * perBlockCoeff.getOrDefault(key, 1.0));
        }

        Set<Pair<String, String>> toReturn = Sets.newHashSet();
        for (Set<Pair<String, String>> units : groups(request)) {
            units.stream().filter(worth::containsKey).sorted(Comparator.comparing(worth::get, Comparator.reverseOrder())).skip(1).forEach(toReturn::add);
        }
        return toReturn;
    }
    /** The keys of the units that make one and the same change, a set for each change. */
    public Collection<Set<Pair<String, String>>> groups(LlmScoringRequest request) {
        Map<String, DiffLines> diffs = Maps.newHashMap();
        for (FileChange file : CollectionUtils.emptyIfNull(request.getFileChanges())) {
            boolean copied = FileKinds.of(file.getPath()).filter(FileKind::isCopiedAcrossApplications).isPresent();
            if (BooleanUtils.and(new boolean[] { copied, StringUtils.isNotBlank(file.getDiff()) })) {
                diffs.put(file.getPath(), file.diffLines());
            }
        }

        Map<Triple<String, List<String>, List<String>>, Set<Pair<String, String>>> byChange = Maps.newLinkedHashMap();
        for (CodeBlockChange unit : CollectionUtils.emptyIfNull(request.getCodeBlockChanges())) {
            Pair<String, String> key = VolumeScoreCalculator.blockKey(unit.getFile(), unit.getSignature());
            DiffLines diff = diffs.get(unit.getFile());
            if (BooleanUtils.and(new boolean[] { diffs.containsKey(unit.getFile()), StringUtils.isNotBlank(unit.getSignature()) })) {
                List<String> added = ReflowedLines.tokensOf(addedIn(diff, unit));
                List<String> deleted = ReflowedLines.tokensOf(deletedIn(diff, unit));
                if (BooleanUtils.or(new boolean[] { CollectionUtils.isNotEmpty(added), CollectionUtils.isNotEmpty(deleted) })) {
                    byChange.computeIfAbsent(Triple.of(unit.getSignature(), added, deleted), _ -> Sets.newLinkedHashSet()).add(key);
                }
            }
        }

        return byChange.values();
    }
    private static List<String> addedIn(DiffLines diff, CodeBlockChange unit) {
        List<String> toReturn = Lists.newArrayList();
        diff.getEffectiveAdded().forEach((line, content) -> {
            if (holds(unit, line)) {
                toReturn.add(content);
            }
        });
        return toReturn;
    }
    private static List<String> deletedIn(DiffLines diff, CodeBlockChange unit) {
        List<String> toReturn = Lists.newArrayList();
        diff.getEffectiveDeleted().forEach((line, content) -> {
            if (holds(unit, diff.getDeletedAnchors().get(line))) {
                toReturn.add(content);
            }
        });
        return toReturn;
    }
    private static boolean holds(CodeBlockChange unit, int line) {
        return unit.getStartLine() <= line && line <= unit.getEndLine();
    }
}
