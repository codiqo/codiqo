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
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimaps;
import com.google.common.collect.SetMultimap;

import io.codiqo.lang.config.FileKind;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneDetail;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneLocation;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;

/**
 * The new units of a commit that copy another file's code, be it older than the commit or in a unit the commit edits
 * too: a dialog written for one application and brought to the next. Their copied lines are paid as a repeat is
 * ({@link RepeatedUnits}), and the lines the port changed or added in full. A unit the commit only edited is no port,
 * whatever twin it has elsewhere.
 *
 * <p>Read from the clones' locations, which a hidden-source submission keeps.
 */
public class PortedUnits {
    private final List<CloneDetail> clones;
    private final ListMultimap<String, CodeBlockChange> units;
    private final Map<String, FileChange> files = Maps.newHashMap();

    public PortedUnits(LlmScoringRequest request) {
        this.clones = Optional.ofNullable(request.getDuplication()).map(DuplicationInfo::getCloneDetails).orElseGet(List::of);
        this.units = Multimaps.index(CollectionUtils.emptyIfNull(request.getCodeBlockChanges()), CodeBlockChange::getFile);
        CollectionUtils.emptyIfNull(request.getFileChanges()).forEach(file -> files.put(file.getPath(), file));
    }
    /** For each ported unit ({@link VolumeScoreCalculator#blockKey}), the share of its added lines that are copied. */
    public Map<Pair<String, String>, Double> find() {
        SetMultimap<CodeBlockChange, Integer> copied = HashMultimap.create();
        for (CloneDetail clone : clones) {
            for (CloneLocation location : clone.getLocations()) {
                ported(clone, location).ifPresent(unit -> copied.putAll(unit, addedLines(location.getFile(), location.getStartLine(), location.getEndLine())));
            }
        }

        Map<Pair<String, String>, Double> toReturn = Maps.newHashMap();
        copied.asMap().forEach((unit, lines) -> {
            double written = addedLines(unit.getFile(), unit.getStartLine(), unit.getEndLine()).size();
            toReturn.put(VolumeScoreCalculator.blockKey(unit.getFile(), unit.getSignature()), lines.size() / written);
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
    public boolean isPaidAsCopy(CloneDetail clone, Collection<Set<Pair<String, String>>> repeats) {
        List<CloneLocation> unported = clone.getLocations().stream()
                .filter(CloneLocation::isIntroducedInCommit)
                .filter(location -> ported(clone, location).isEmpty())
                .toList();
        if (unported.isEmpty()) {
            return true;
        }

        Set<Pair<String, String>> written = unported.stream()
                .flatMap(location -> unitAt(location).stream())
                .map(unit -> VolumeScoreCalculator.blockKey(unit.getFile(), unit.getSignature()))
                .collect(Collectors.toSet());
        return BooleanUtils.and(new boolean[] {
                clone.getLocations().stream().allMatch(CloneLocation::isIntroducedInCommit),
                written.size() == unported.size(),
                repeats.stream().anyMatch(repeat -> repeat.containsAll(written)) });
    }
    private Optional<CodeBlockChange> ported(CloneDetail clone, CloneLocation location) {
        return unitAt(location)
                .filter(unit -> unit.getOperation() == LlmScoringRequest.Operation.NEW)
                .filter(unit -> FileKinds.of(unit.getFile()).filter(FileKind::isCopiedAcrossApplications).isPresent())
                .filter(unit -> clone.getLocations().stream()
                        .filter(other -> BooleanUtils.negate(other.getFile().equals(unit.getFile())))
                        .anyMatch(this::isOriginal));
    }
    /**
     * Whether a copy can have its original there: in code older than the commit, and in a unit the commit edited. What
     * the commit rewrote or added in such a unit is paid there, so a copy of it is paid as one. Read by its changed
     * lines, an original of which half was rewritten counted as new, and the copy made of it in the same commit was
     * paid in full too.
     */
    private boolean isOriginal(CloneLocation location) {
        boolean edited = unitAt(location).filter(unit -> unit.getOperation() == LlmScoringRequest.Operation.MODIFY).isPresent();
        return BooleanUtils.or(new boolean[] { edited, BooleanUtils.negate(location.isIntroducedInCommit()) });
    }
    /** the shortest unit around the copy: units overlap where one line declares several, and where a language reports one inside another */
    private Optional<CodeBlockChange> unitAt(CloneLocation location) {
        return units.get(location.getFile()).stream()
                .filter(unit -> unit.getStartLine() <= location.getStartLine() && location.getEndLine() <= unit.getEndLine())
                .min(Comparator.comparingInt(unit -> unit.getEndLine() - unit.getStartLine()));
    }
    private Set<Integer> addedLines(String path, int from, int to) {
        return files.get(path).diffLines().getEffectiveAdded().subMap(from, true, to, true).keySet();
    }
}
