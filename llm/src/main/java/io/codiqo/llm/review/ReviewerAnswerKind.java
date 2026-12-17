package io.codiqo.llm.review;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.google.common.collect.Lists;

import io.codiqo.llm.schema.LlmScoringResponse;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** A reviewer's review of its paths ({@link AnswerTool#REVIEW}): its bugs, its unit labels, its observations and what it could not check. */
public class ReviewerAnswerKind implements AnswerKind<ReviewerAnswerKind.ReviewerAnswer> {
    private static final String UNIT_LABELS = "unitLabels";

    @Override
    public AnswerTool getTool() {
        return AnswerTool.REVIEW;
    }
    /**
     * An answer without "unitLabels" is refused, not read as one that labels nothing: a reviewer with no units sends [],
     * and a production reviewer once answered with a single finding object, which read as no labels at all and silently
     * dropped its judgement of its units.
     */
    @Override
    public ReviewerAnswer read(JsonNode arguments) {
        AnswerKinds.requireList(arguments, UNIT_LABELS);
        ReviewerFields fields = AnswerKinds.read(arguments, ReviewerFields.class);

        List<String> problems = Lists.newArrayList();
        for (int i = 0; i < fields.getUnitLabels().size(); i++) {
            if (Objects.isNull(fields.getUnitLabels().get(i))) {
                problems.add(AnswerKinds.entry(UNIT_LABELS, i) + ": null; every entry is a label object");
            }
        }
        AnswerKinds.refuseProblems(problems);

        return new ReviewerAnswer(
                AnswerKinds.readBugs(arguments),
                List.copyOf(fields.getUnitLabels()),
                CollectionUtils.emptyIfNull(fields.getObservations()).stream().toList(),
                CollectionUtils.emptyIfNull(fields.getNotChecked()).stream().toList());
    }
    public static ObjectNode schema() {
        ObjectNode toReturn = AnswerKinds.object();
        ObjectNode properties = toReturn.putObject("properties");
        AnswerKinds.addBugLists(properties);

        ObjectNode label = AnswerKinds.object();
        ObjectNode labelProperties = label.putObject("properties");
        labelProperties.set("file", AnswerKinds.string());
        labelProperties.set("signature", AnswerKinds.string());
        labelProperties.set("category", AnswerKinds.enumOf(LlmScoringResponse.CodeBlockCategory.values()));
        labelProperties.set("reason", AnswerKinds.string());
        AnswerKinds.required(label, "file", "signature", "category");
        properties.set(UNIT_LABELS, AnswerKinds.arrayOf(label));

        properties.set("observations", AnswerKinds.arrayOf(AnswerKinds.string()));
        properties.set("notChecked", AnswerKinds.arrayOf(AnswerKinds.string()));
        AnswerKinds.required(toReturn, "blocking", "major", "minor", UNIT_LABELS, "observations", "notChecked");
        return toReturn;
    }

    /** a reviewer's review as the review takes it */
    @Value
    public static class ReviewerAnswer {
        LlmScoringResponse.Bugs bugs;
        List<LlmScoringResponse.CodeBlockCategoryView> labels;
        List<String> observations;
        List<String> notChecked;

        /** whether the review reports any bug, which only the coordinator's answer carries into the review */
        public boolean hasBugs() {
            return Stream.of(bugs.getBlocking(), bugs.getMajor(), bugs.getMinor()).anyMatch(CollectionUtils::isNotEmpty);
        }
    }

    /**
     * The fields of a reviewer's answer beside its bugs. The labels are {@code unitLabels}, not the scoring response's
     * {@code blockCategories}: reviewers read that name as the topics of their review and filled it with sentences.
     */
    @Data
    @NoArgsConstructor
    public static class ReviewerFields {
        /** strict: an entry written as a sentence fails the read and is refused */
        private List<LlmScoringResponse.CodeBlockCategoryView> unitLabels;

        /** a lone observation written as a string, not a one-item list, says the same thing and is read as one */
        @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
        private List<String> observations = Lists.newArrayList();

        @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
        private List<String> notChecked = Lists.newArrayList();
    }
}
