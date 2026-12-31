package io.codiqo.llm;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.Maps;
import com.google.common.collect.SetMultimap;

import io.codiqo.lang.config.FileKind;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneDetail;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneLocation;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import lombok.experimental.UtilityClass;

/**
 * The new units of a commit whose code another file already held before it: a dialog written for one application and
 * brought to the next. Their copied lines are paid as a repeat is ({@link RepeatedUnits}), and the lines the port
 * changed or added in full. A unit the commit only edited is no port, whatever twin it has elsewhere.
 *
 * <p>Read from the clones' locations, which a hidden-source submission keeps.
 */
@UtilityClass
public class PortedUnits {
    /** For each ported unit ({@link VolumeScoreCalculator#blockKey}), the share of its added lines that are copied. */
    public Map<Pair<String, String>, Double> find(LlmScoringRequest request) {
        SetMultimap<CodeBlockChange, Integer> copied = HashMultimap.create();
        Map<String, Set<Integer>> added = Maps.newHashMap();
        for (CloneDetail clone : clones(request)) {
            for (CloneLocation location : clone.getLocations()) {
                Optional<CodeBlockChange> ported = ported(request, clone, location);
                if (ported.isPresent()) {
                    Set<Integer> lines = added.computeIfAbsent(location.getFile(), path -> addedLines(request, path));
                    lines.stream().filter(line -> location.getStartLine() <= line && line <= location.getEndLine()).forEach(line -> copied.put(ported.get(), line));
                }
            }
        }

        Map<Pair<String, String>, Double> toReturn = Maps.newHashMap();
        copied.asMap().forEach((unit, lines) -> {
            long written = added.get(unit.getFile()).stream().filter(line -> unit.getStartLine() <= line && line <= unit.getEndLine()).count();
            toReturn.put(VolumeScoreCalculator.blockKey(unit.getFile(), unit.getSignature()), lines.size() / (double) written);
        });
        return toReturn;
    }
    /**
     * Whether the author is paid less already for everything the commit copied in this clone, so that it must not lower
     * the quality multiplier too: each place it wrote is ported code, or they are the repeats of one change, the first of
     * which is the original.
     *
     * @param repeats the commit's repeated changes ({@link RepeatedUnits#groups})
     */
    public boolean isPaidAsCopy(LlmScoringRequest request, CloneDetail clone, Collection<Set<Pair<String, String>>> repeats) {
        List<CloneLocation> unported = clone.getLocations().stream()
                .filter(CloneLocation::isIntroducedInCommit)
                .filter(location -> ported(request, clone, location).isEmpty())
                .toList();
        if (unported.isEmpty()) {
            return true;
        }

        Set<Pair<String, String>> units = unported.stream()
                .flatMap(location -> unitAt(request, location).stream())
                .map(unit -> VolumeScoreCalculator.blockKey(unit.getFile(), unit.getSignature()))
                .collect(Collectors.toSet());
        return BooleanUtils.and(new boolean[] {
                clone.getLocations().stream().allMatch(CloneLocation::isIntroducedInCommit),
                units.size() == unported.size(),
                repeats.stream().anyMatch(repeat -> repeat.containsAll(units)) });
    }
    private static Optional<CodeBlockChange> ported(LlmScoringRequest request, CloneDetail clone, CloneLocation location) {
        boolean heldElsewhere = clone.getLocations().stream()
                .anyMatch(other -> BooleanUtils.and(new boolean[] { BooleanUtils.negate(other.isIntroducedInCommit()), BooleanUtils.negate(other.getFile().equals(location.getFile())) }));
        boolean copiedKind = FileKinds.of(location.getFile()).filter(FileKind::isCopiedAcrossApplications).isPresent();
        if (BooleanUtils.and(new boolean[] { location.isIntroducedInCommit(), heldElsewhere, copiedKind })) {
            return unitAt(request, location).filter(unit -> unit.getOperation() == LlmScoringRequest.Operation.NEW);
        }
        return Optional.empty();
    }
    /** the shortest unit around the copy: units overlap where one line declares several, and where a language reports one inside another */
    private static Optional<CodeBlockChange> unitAt(LlmScoringRequest request, CloneLocation location) {
        return CollectionUtils.emptyIfNull(request.getCodeBlockChanges()).stream()
                .filter(unit -> unit.getFile().equals(location.getFile()))
                .filter(unit -> unit.getStartLine() <= location.getStartLine() && location.getEndLine() <= unit.getEndLine())
                .min(Comparator.comparingInt(unit -> unit.getEndLine() - unit.getStartLine()));
    }
    private static Set<Integer> addedLines(LlmScoringRequest request, String path) {
        return request.getFileChanges().stream().filter(file -> file.getPath().equals(path)).findFirst().map(FileChange::diffLines).orElseThrow().getEffectiveAdded().keySet();
    }
    private static List<CloneDetail> clones(LlmScoringRequest request) {
        return Optional.ofNullable(request.getDuplication()).map(DuplicationInfo::getCloneDetails).orElseGet(List::of);
    }
}
