package io.codiqo.llm.review;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.llm.schema.LlmScoringResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** The labelling turn's answer ({@link AnswerTool#LABELS}): one label per unit it was listed, by the unit's id. */
public class LabelsAnswerKind implements AnswerKind<UnitLabels> {
    private static final String LABELS = "labels";

    private final List<ReviewUnit> listed;

    public LabelsAnswerKind(List<ReviewUnit> listed) {
        this.listed = List.copyOf(listed);
    }
    @Override
    public AnswerTool getTool() {
        return AnswerTool.LABELS;
    }
    /**
     * One label per listed unit, as the prompt asks. Refused: no list, a null entry, a category that is not one of the
     * four (read as null, since unknown enum values are read leniently), an id that was never listed or is labelled
     * twice, and a listed unit left without a label.
     */
    @Override
    public UnitLabels read(JsonNode arguments) {
        AnswerKinds.requireList(arguments, LABELS);
        UnitLabels toReturn = AnswerKinds.read(arguments, UnitLabels.class);

        List<String> problems = Lists.newArrayList();
        Set<String> unlabelled = listed.stream().map(ReviewUnit::getId).collect(Collectors.toCollection(Sets::newLinkedHashSet));
        Set<String> seen = Sets.newHashSet();
        for (int i = 0; i < toReturn.getLabels().size(); i++) {
            UnitLabels.UnitLabel label = toReturn.getLabels().get(i);
            String entry = AnswerKinds.entry(LABELS, i);
            if (Objects.isNull(label)) {
                problems.add(entry + ": null; every entry is a label object");
            } else if (seen.add(label.getId())) {
                if (unlabelled.remove(label.getId())) {
                    if (Objects.isNull(label.getCategory())) {
                        problems.add(entry + ".category: " + label.getId() + " has no known category");
                    }
                } else {
                    problems.add(entry + ".id: " + label.getId() + " is not a listed id");
                }
            } else {
                problems.add(entry + ".id: " + label.getId() + " is labelled twice");
            }
        }
        for (String id : unlabelled) {
            problems.add(LABELS + ": " + id + " has no label");
        }
        AnswerKinds.refuseProblems(problems);
        return toReturn;
    }
    public static ObjectNode schema() {
        ObjectNode label = AnswerKinds.object();
        ObjectNode labelProperties = label.putObject("properties");
        labelProperties.set("id", AnswerKinds.string());
        labelProperties.set("category", AnswerKinds.enumOf(LlmScoringResponse.CodeBlockCategory.values()));
        labelProperties.set("reason", AnswerKinds.string());
        AnswerKinds.required(label, "id", "category");

        ObjectNode toReturn = AnswerKinds.object();
        toReturn.putObject("properties").set(LABELS, AnswerKinds.arrayOf(label));
        AnswerKinds.required(toReturn, LABELS);
        return toReturn;
    }
}
