package io.codiqo.llm;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategorySource;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategoryView;
import io.codiqo.llm.schema.LlmScoringResponse.DimensionScore;
import io.codiqo.llm.schema.LlmScoringResponse.QualityDimensions;
import lombok.experimental.UtilityClass;

/**
 * Puts the local review's assessment on an empty scoring response, before the score is computed from it. Only what the
 * agents judged from reading the commit is taken: testing coverage needs the build's coverage, the caller counts are
 * the server's, and what a finding costs is computed by the rules, so none of these is copied from the review.
 */
@UtilityClass
public class LocalAssessment {
    private static final List<Dimension> DIMENSIONS = List.of(
            new Dimension(QualityDimensions::getArchitectureImpact, QualityDimensions::setArchitectureImpact),
            new Dimension(QualityDimensions::getConcurrencyRisk, QualityDimensions::setConcurrencyRisk),
            new Dimension(QualityDimensions::getIntegrationSurface, QualityDimensions::setIntegrationSurface),
            new Dimension(QualityDimensions::getDataIntegrity, QualityDimensions::setDataIntegrity),
            new Dimension(QualityDimensions::getSecuritySensitivity, QualityDimensions::setSecuritySensitivity),
            new Dimension(QualityDimensions::getScalabilityImpact, QualityDimensions::setScalabilityImpact),
            new Dimension(QualityDimensions::getObservability, QualityDimensions::setObservability),
            new Dimension(QualityDimensions::getResilience, QualityDimensions::setResilience),
            new Dimension(QualityDimensions::getPerformance, QualityDimensions::setPerformance));

    public void overlay(LlmScoringResponse target, LlmScoringResponse local) {
        if (StringUtils.isNotBlank(local.getSummary())) {
            target.setSummary(local.getSummary());
        }
        if (Objects.nonNull(local.getTags())) {
            target.setTags(local.getTags());
        }
        List<LlmScoringResponse.TaskType> taskTypes = CollectionUtils.emptyIfNull(local.getTaskTypes()).stream().filter(Objects::nonNull).toList();
        if (CollectionUtils.isNotEmpty(taskTypes)) {
            target.setTaskTypes(taskTypes);
        }
        if (Objects.nonNull(local.getTaskComplexity())) {
            target.setTaskComplexity(local.getTaskComplexity());
            target.setTaskComplexityRationale(local.getTaskComplexityRationale());
            target.setTaskComplexityNew(local.getTaskComplexityNew());
            target.setTaskComplexityModified(local.getTaskComplexityModified());
        }
        if (Objects.nonNull(local.getQualityDimensions())) {
            target.setQualityDimensions(dimensions(local.getQualityDimensions()));
        }
        target.setBlockCategories(blockCategories(local.getBlockCategories()));
        if (Objects.nonNull(local.getQualityMultiplier()) && Objects.nonNull(local.getQualityMultiplier().getArchitectureAnalysis())) {
            target.setQualityMultiplier(architecture(local.getQualityMultiplier().getArchitectureAnalysis()));
        }
        if (Objects.nonNull(local.getBlastRadiusAnalysis())) {
            target.setBlastRadiusAnalysis(blastRadius(local.getBlastRadiusAnalysis()));
        }
        /** the triage's verdicts on the tool findings; the rules add every finding it did not judge */
        if (Objects.nonNull(local.getStaticAnalysisReview())) {
            target.setStaticAnalysisReview(local.getStaticAnalysisReview());
        }
        target.setRequiresSeniorReview(local.getRequiresSeniorReview());
        target.setSeniorReviewReasons(Lists.newArrayList(CollectionUtils.emptyIfNull(local.getSeniorReviewReasons())));
    }
    /**
     * One label per unit, the last one the review gave for it: the scoring ({@code FinalScoreCalculator.buildPerBlockCoeff})
     * and the server's {@code persistBlockCategories} both keep the last of repeated labels, so keeping the first here
     * would store one category for a unit and price it with another. A unit the review left out has no label and is
     * scored as MECHANICAL.
     *
     * <p>Each label is marked as the review's, since the server records a label without a source as a prompt's.
     */
    private static List<CodeBlockCategoryView> blockCategories(List<CodeBlockCategoryView> reviewed) {
        Map<Pair<String, String>, CodeBlockCategoryView> labels = Maps.newLinkedHashMap();
        for (CodeBlockCategoryView view : CollectionUtils.emptyIfNull(reviewed)) {
            if (Objects.nonNull(view.getCategory())) {
                labels.put(VolumeScoreCalculator.blockKey(view.getFile(), view.getSignature()), view.toBuilder().source(CodeBlockCategorySource.LOCAL_REVIEW).build());
            }
        }
        return Lists.newArrayList(labels.values());
    }
    private static LlmScoringResponse.QualityMultiplier architecture(LlmScoringResponse.ArchitectureAnalysis local) {
        return LlmScoringResponse.QualityMultiplier.builder()
                .architectureAnalysis(LlmScoringResponse.ArchitectureAnalysis.builder()
                        .solidViolations(Lists.newArrayList(CollectionUtils.emptyIfNull(local.getSolidViolations())))
                        .architectureIssues(Lists.newArrayList(CollectionUtils.emptyIfNull(local.getArchitectureIssues())))
                        .build())
                .build();
    }
    private static LlmScoringResponse.BlastRadiusAnalysis blastRadius(LlmScoringResponse.BlastRadiusAnalysis local) {
        LlmScoringResponse.BlastRadiusAnalysis toReturn = new LlmScoringResponse.BlastRadiusAnalysis();
        toReturn.setModuleType(local.getModuleType());
        toReturn.setSignatureChanges(local.getSignatureChanges());
        if (StringUtils.isNotBlank(local.getExplanation())) {
            toReturn.setExplanation(local.getExplanation());
        }
        return toReturn;
    }
    private static QualityDimensions dimensions(QualityDimensions local) {
        QualityDimensions toReturn = new QualityDimensions();
        for (Dimension dimension : DIMENSIONS) {
            DimensionScore judged = dimension.get(local);
            if (Objects.nonNull(judged) && Objects.nonNull(judged.getScore())) {
                dimension.set(toReturn, new DimensionScore(judged.getScore(), judged.getRationale(), judged.isQualityGateMet()));
            }
        }
        return toReturn;
    }

    private static final class Dimension extends ImmutablePair<Function<QualityDimensions, DimensionScore>, BiConsumer<QualityDimensions, DimensionScore>> {
        private Dimension(Function<QualityDimensions, DimensionScore> getter, BiConsumer<QualityDimensions, DimensionScore> setter) {
            super(getter, setter);
        }
        private DimensionScore get(QualityDimensions dimensions) {
            return getLeft().apply(dimensions);
        }
        private void set(QualityDimensions dimensions, DimensionScore score) {
            getRight().accept(dimensions, score);
        }
    }
}
