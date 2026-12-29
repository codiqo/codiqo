package io.codiqo.cli;

import java.util.List;
import java.util.Objects;

import org.apache.commons.collections4.CollectionUtils;

import com.google.common.collect.Lists;

import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.BugModel;
import io.codiqo.client.model.CodeUnitModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.client.model.LocalAssessmentModel;
import io.codiqo.llm.schema.LlmScoringResponse;
import lombok.experimental.UtilityClass;
import tools.jackson.databind.json.JsonMapper;

/**
 * The review's judgment in the shape the scorer reads, holding what decides a score: the units' labels, the dimensions
 * with their quality gates, the architecture findings, and the bugs. The server reads the same from what it stored of the submission.
 */
@UtilityClass
public class ReviewedAssessment {
    public LlmScoringResponse assessment(AnalysisSubmissionModel submission) {
        LlmScoringResponse toReturn = new LlmScoringResponse();
        toReturn.setBlockCategories(labels(submission));

        if (Objects.nonNull(submission.getLocalReview())) {
            LocalAssessmentModel judged = submission.getLocalReview().getAssessment();
            toReturn.setQualityMultiplier(LlmScoringResponse.QualityMultiplier.builder()
                    .architectureAnalysis(LlmScoringResponse.ArchitectureAnalysis.builder()
                            .solidViolations(Lists.newArrayList(CollectionUtils.emptyIfNull(judged.getSolidViolations())))
                            .architectureIssues(Lists.newArrayList(CollectionUtils.emptyIfNull(judged.getArchitectureIssues())))
                            .build())
                    .build());
            if (Objects.nonNull(judged.getQualityDimensions())) {
                /** both sides name every dimension alike, the submission's being mapped from the scorer's */
                toReturn.setQualityDimensions(JsonMapper.shared().convertValue(judged.getQualityDimensions(), LlmScoringResponse.QualityDimensions.class));
            }
        }
        return toReturn;
    }
    public LlmScoringResponse.Bugs bugs(AnalysisSubmissionModel submission) {
        LlmScoringResponse.Bugs toReturn = LlmScoringResponse.Bugs.builder().build();
        if (Objects.nonNull(submission.getLocalReview())) {
            toReturn.getBlocking().addAll(views(submission.getLocalReview().getBugs().getBlocking()));
            toReturn.getMajor().addAll(views(submission.getLocalReview().getBugs().getMajor()));
            toReturn.getMinor().addAll(views(submission.getLocalReview().getBugs().getMinor()));
        }
        return toReturn;
    }
    private List<LlmScoringResponse.CodeBlockCategoryView> labels(AnalysisSubmissionModel submission) {
        List<LlmScoringResponse.CodeBlockCategoryView> toReturn = Lists.newArrayList();
        for (FileChangeModel file : submission.getFiles()) {
            for (CodeUnitModel unit : CollectionUtils.emptyIfNull(file.getCodeUnits())) {
                if (Objects.nonNull(unit.getCategory())) {
                    toReturn.add(LlmScoringResponse.CodeBlockCategoryView.builder()
                            .file(file.getPath())
                            .signature(unit.getSignature())
                            .category(LlmScoringResponse.CodeBlockCategory.valueOf(unit.getCategory().getValue()))
                            .build());
                }
            }
        }
        return toReturn;
    }
    private List<LlmScoringResponse.Bug> views(List<BugModel> bugs) {
        return bugs.stream().map(bug -> LlmScoringResponse.Bug.builder().title(bug.getTitle()).file(bug.getFile()).line(bug.getLine()).build()).toList();
    }
}
