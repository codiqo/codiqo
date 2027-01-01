package io.codiqo.llm;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;

import com.google.common.collect.ListMultimap;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Sets;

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
 * application and copied into the others, or one guard added to the same action of each. The units must share their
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
        ListMultimap<String, CodeBlockChange> units = Multimaps.index(CollectionUtils.emptyIfNull(request.getCodeBlockChanges()), CodeBlockChange::getFile);
        Map<Triple<String, List<String>, List<String>>, Set<Pair<String, String>>> byChange = Maps.newLinkedHashMap();
        for (FileChange file : CollectionUtils.emptyIfNull(request.getFileChanges())) {
            boolean copied = FileKinds.of(file.getPath()).filter(FileKind::isCopiedAcrossApplications).isPresent();
            if (BooleanUtils.and(new boolean[] { copied, StringUtils.isNotBlank(file.getDiff()) })) {
                NavigableMap<Integer, String> added = file.diffLines().getEffectiveAdded();
                NavigableMap<Integer, List<String>> deleted = file.diffLines().effectiveDeletedByAnchor();
                for (CodeBlockChange unit : units.get(file.getPath())) {
                    int from = unit.getStartLine();
                    int to = unit.getEndLine();
                    List<String> wrote = ReflowedLines.tokensOf(List.copyOf(added.subMap(from, true, to, true).values()));
                    List<String> removed = ReflowedLines.tokensOf(deleted.subMap(from, true, to, true).values().stream().flatMap(List::stream).toList());
                    boolean changed = BooleanUtils.or(new boolean[] { CollectionUtils.isNotEmpty(wrote), CollectionUtils.isNotEmpty(removed) });
                    if (BooleanUtils.and(new boolean[] { changed, StringUtils.isNotBlank(unit.getSignature()) })) {
                        byChange.computeIfAbsent(Triple.of(unit.getSignature(), wrote, removed), _ -> Sets.newLinkedHashSet())
                                .add(VolumeScoreCalculator.blockKey(unit.getFile(), unit.getSignature()));
                    }
                }
            }
        }

        return byChange.values();
    }
}
