package io.codiqo.llm;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;

import io.codiqo.client.model.BlastRadiusAnalysisModel;
import io.codiqo.client.model.BugModel;
import io.codiqo.client.model.BugsModel;
import io.codiqo.client.model.DimensionScoreModel;
import io.codiqo.client.model.ReviewTagsModel;
import io.codiqo.client.model.RiskDimensionsModel;
import io.codiqo.client.model.SignatureChangesModel;
import io.codiqo.client.model.StaticAnalysisFindingModel;
import io.codiqo.client.model.StaticAnalysisReviewModel;
import io.codiqo.client.model.TaskTypeModel;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.api.RunArgs;
import lombok.experimental.UtilityClass;

@UtilityClass
public class LlmResponseMapper {
    public static List<TaskTypeModel> mapTaskTypes(List<LlmScoringResponse.TaskType> taskTypes) {
        return taskTypes.stream().map(LlmResponseMapper::mapTaskType).collect(Collectors.toList());
    }
    private static TaskTypeModel mapTaskType(LlmScoringResponse.TaskType taskType) {
        switch (taskType) {
            case FEATURE:
                return TaskTypeModel.FEATURE;
            case BUG_FIX:
                return TaskTypeModel.BUG_FIX;
            case REFACTOR:
                return TaskTypeModel.REFACTOR;
            case TEST:
                return TaskTypeModel.TEST;
            case DOCS:
                return TaskTypeModel.DOCS;
            case CHORE:
                return TaskTypeModel.CHORE;
            case INFRA:
                return TaskTypeModel.INFRA;
            case DEP_UPDATE:
                return TaskTypeModel.DEP_UPDATE;
            case SECURITY_PATCH:
                return TaskTypeModel.SECURITY_PATCH;
            case PERFORMANCE:
                return TaskTypeModel.PERFORMANCE;
            case DEDUPLICATION:
                return TaskTypeModel.DEDUPLICATION;
            case STYLE:
                return TaskTypeModel.STYLE;
            case DATA_MIGRATION:
                return TaskTypeModel.DATA_MIGRATION;
            default:
                throw new IllegalArgumentException("unknown task type: " + taskType);
        }
    }
    public static BugsModel mapBugs(LlmScoringResponse.Bugs bugs) {
        BugsModel toReturn = new BugsModel();
        toReturn.setBlocking(Optional.ofNullable(bugs.getBlocking())
                .map(LlmResponseMapper::mapBugList).orElse(Collections.emptyList()));
        toReturn.setMajor(Optional.ofNullable(bugs.getMajor())
                .map(LlmResponseMapper::mapBugList).orElse(Collections.emptyList()));
        toReturn.setMinor(Optional.ofNullable(bugs.getMinor())
                .map(LlmResponseMapper::mapBugList).orElse(Collections.emptyList()));
        toReturn.setHasBlockingBugs(CollectionUtils.isNotEmpty(bugs.getBlocking()));
        return toReturn;
    }
    private static List<BugModel> mapBugList(List<LlmScoringResponse.Bug> bugs) {
        return bugs.stream()
                .map(LlmResponseMapper::mapBug)
                .collect(Collectors.toList());
    }
    private static BugModel mapBug(LlmScoringResponse.Bug bug) {
        BugModel toReturn = new BugModel();
        toReturn.setType(Optional.ofNullable(bug.getType())
                .map(LlmResponseMapper::mapBugType).orElse(BugModel.TypeEnum.OTHER));
        toReturn.setTitle(bug.getTitle());
        toReturn.setDescription(bug.getDescription());
        toReturn.setFile(bug.getFile());
        toReturn.setLine(bug.getLine());
        toReturn.setSuggestedFix(bug.getSuggestedFix());
        toReturn.setSuggestedBlockCode(bug.getSuggestedBlockCode());
        toReturn.setSuggestedFileFix(bug.getSuggestedFileFix());
        toReturn.setConfidence(Optional.ofNullable(bug.getConfidence())
                .map(LlmResponseMapper::mapConfidence).orElse(BugModel.ConfidenceEnum.MEDIUM));
        toReturn.setSource(Optional.ofNullable(bug.getSource())
                .map(LlmResponseMapper::mapBugSource).orElse(BugModel.SourceEnum.LLM));
        return toReturn;
    }
    private static BugModel.TypeEnum mapBugType(LlmScoringResponse.BugType type) {
        switch (type) {
            case SECURITY:
                return BugModel.TypeEnum.SECURITY;
            case CONCURRENCY:
                return BugModel.TypeEnum.CONCURRENCY;
            case DATA_CORRUPTION:
                return BugModel.TypeEnum.DATA_CORRUPTION;
            case LOGIC:
                return BugModel.TypeEnum.LOGIC;
            case RESOURCE_LEAK:
                return BugModel.TypeEnum.RESOURCE_LEAK;
            case NULL_POINTER:
                return BugModel.TypeEnum.NULL_POINTER;
            case ARCHITECTURE:
                return BugModel.TypeEnum.ARCHITECTURE;
            case OTHER:
                return BugModel.TypeEnum.OTHER;
            default:
                throw new IllegalArgumentException("Unknown bug type: " + type);
        }
    }
    private static BugModel.ConfidenceEnum mapConfidence(LlmScoringResponse.Confidence confidence) {
        switch (confidence) {
            case HIGH:
                return BugModel.ConfidenceEnum.HIGH;
            case MEDIUM:
                return BugModel.ConfidenceEnum.MEDIUM;
            case LOW:
                return BugModel.ConfidenceEnum.LOW;
            default:
                throw new IllegalArgumentException("Unknown confidence: " + confidence);
        }
    }
    private static BugModel.SourceEnum mapBugSource(LlmScoringResponse.BugSource source) {
        switch (source) {
            case LLM:
                return BugModel.SourceEnum.LLM;
            case PMD:
                return BugModel.SourceEnum.PMD;
            case SPOTBUGS:
                return BugModel.SourceEnum.SPOTBUGS;
            default:
                throw new IllegalArgumentException("Unknown bug source: " + source);
        }
    }
    public static ReviewTagsModel mapTags(LlmScoringResponse.Tags tags) {
        ReviewTagsModel toReturn = new ReviewTagsModel();
        toReturn.setTechnical(Optional.ofNullable(tags.getTechnical()).orElse(Collections.emptyList()));
        toReturn.setFunctional(Optional.ofNullable(tags.getFunctional()).orElse(Collections.emptyList()));
        return toReturn;
    }
    public static RiskDimensionsModel mapQualityDimensions(LlmScoringResponse.QualityDimensions qualityDimensions) {
        RiskDimensionsModel toReturn = new RiskDimensionsModel();
        if (Objects.nonNull(qualityDimensions.getArchitectureImpact())) {
            toReturn.setArchitectureImpact(mapDimensionScore(qualityDimensions.getArchitectureImpact()));
        }
        if (Objects.nonNull(qualityDimensions.getConcurrencyRisk())) {
            toReturn.setConcurrencyRisk(mapDimensionScore(qualityDimensions.getConcurrencyRisk()));
        }
        if (Objects.nonNull(qualityDimensions.getIntegrationSurface())) {
            toReturn.setIntegrationSurface(mapDimensionScore(qualityDimensions.getIntegrationSurface()));
        }
        if (Objects.nonNull(qualityDimensions.getDataIntegrity())) {
            toReturn.setDataIntegrity(mapDimensionScore(qualityDimensions.getDataIntegrity()));
        }
        if (Objects.nonNull(qualityDimensions.getSecuritySensitivity())) {
            toReturn.setSecuritySensitivity(mapDimensionScore(qualityDimensions.getSecuritySensitivity()));
        }
        if (Objects.nonNull(qualityDimensions.getScalabilityImpact())) {
            toReturn.setScalabilityImpact(mapDimensionScore(qualityDimensions.getScalabilityImpact()));
        }
        if (Objects.nonNull(qualityDimensions.getObservability())) {
            toReturn.setObservability(mapDimensionScore(qualityDimensions.getObservability()));
        }
        if (Objects.nonNull(qualityDimensions.getResilience())) {
            toReturn.setResilience(mapDimensionScore(qualityDimensions.getResilience()));
        }
        if (Objects.nonNull(qualityDimensions.getPerformance())) {
            toReturn.setPerformance(mapDimensionScore(qualityDimensions.getPerformance()));
        }
        if (Objects.nonNull(qualityDimensions.getTestingCoverage())) {
            toReturn.setTestingCoverage(mapDimensionScore(qualityDimensions.getTestingCoverage()));
        }
        return toReturn;
    }
    private static DimensionScoreModel mapDimensionScore(LlmScoringResponse.DimensionScore dimensionScore) {
        DimensionScoreModel toReturn = new DimensionScoreModel();
        /** a score off the declared 0-10 scale is no judgment on it, and the server would reject the whole submission over it */
        Optional.ofNullable(dimensionScore.getScore()).filter(RunArgs.SCORE_SCALE::contains).ifPresent(toReturn::setScore);
        toReturn.setRationale(dimensionScore.getRationale());
        toReturn.setQualityGateMet(dimensionScore.isQualityGateMet());
        return toReturn;
    }
    public static StaticAnalysisReviewModel mapStaticAnalysisReview(LlmScoringResponse.StaticAnalysisReview staticAnalysisReview) {
        StaticAnalysisReviewModel toReturn = new StaticAnalysisReviewModel();
        toReturn.setPmdInChangedLines(Optional.ofNullable(staticAnalysisReview.getPmdInChangedLines())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setPmdPreExisting(Optional.ofNullable(staticAnalysisReview.getPmdPreExisting())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setPmdFalsePositives(Optional.ofNullable(staticAnalysisReview.getPmdFalsePositives())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setSpotbugsInChangedLines(Optional.ofNullable(staticAnalysisReview.getSpotbugsInChangedLines())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setSpotbugsPreExisting(Optional.ofNullable(staticAnalysisReview.getSpotbugsPreExisting())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setSpotbugsFalsePositives(Optional.ofNullable(staticAnalysisReview.getSpotbugsFalsePositives())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setErrorproneInChangedLines(Optional.ofNullable(staticAnalysisReview.getErrorproneInChangedLines())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setErrorpronePreExisting(Optional.ofNullable(staticAnalysisReview.getErrorpronePreExisting())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        toReturn.setErrorproneFalsePositives(Optional.ofNullable(staticAnalysisReview.getErrorproneFalsePositives())
                .map(LlmResponseMapper::mapFindings).orElse(Collections.emptyList()));
        return toReturn;
    }
    private static List<StaticAnalysisFindingModel> mapFindings(List<LlmScoringResponse.StaticAnalysisFinding> findings) {
        return findings.stream()
                .map(LlmResponseMapper::mapFinding)
                .collect(Collectors.toList());
    }
    private static StaticAnalysisFindingModel mapFinding(LlmScoringResponse.StaticAnalysisFinding finding) {
        StaticAnalysisFindingModel toReturn = new StaticAnalysisFindingModel();
        toReturn.setRule(finding.getRule());
        toReturn.setFile(finding.getFile());
        toReturn.setLine(finding.getLine());
        toReturn.setAssessment(finding.getAssessment());

        LlmScoringResponse.FindingSeverity reviewed = Optional.ofNullable(finding.getSeverity())
                .orElse(LlmScoringResponse.FindingSeverity.INFO);
        if (Objects.nonNull(finding.getToolSeverity())) {
            toReturn.setToolSeverity(mapToolSeverity(finding.getToolSeverity()));
            /**
             * re-review may keep or reduce the tool level, never raise it — FindingSeverity ordinals
             * order ERROR < WARNING < INFO, so a lower ordinal means a more severe level
             */
            if (reviewed.ordinal() < finding.getToolSeverity().ordinal()) {
                reviewed = finding.getToolSeverity();
            }
        }
        toReturn.setSeverity(mapFindingSeverity(reviewed));
        return toReturn;
    }
    private static StaticAnalysisFindingModel.ToolSeverityEnum mapToolSeverity(LlmScoringResponse.FindingSeverity severity) {
        switch (severity) {
            case ERROR:
                return StaticAnalysisFindingModel.ToolSeverityEnum.ERROR;
            case WARNING:
                return StaticAnalysisFindingModel.ToolSeverityEnum.WARNING;
            case INFO:
                return StaticAnalysisFindingModel.ToolSeverityEnum.INFO;
            default:
                throw new IllegalArgumentException("Unknown tool severity: " + severity);
        }
    }
    private static StaticAnalysisFindingModel.SeverityEnum mapFindingSeverity(LlmScoringResponse.FindingSeverity severity) {
        switch (severity) {
            case ERROR:
                return StaticAnalysisFindingModel.SeverityEnum.ERROR;
            case WARNING:
                return StaticAnalysisFindingModel.SeverityEnum.WARNING;
            case INFO:
                return StaticAnalysisFindingModel.SeverityEnum.INFO;
            default:
                throw new IllegalArgumentException("Unknown finding severity: " + severity);
        }
    }
    public static BlastRadiusAnalysisModel mapBlastRadiusAnalysis(LlmScoringResponse.BlastRadiusAnalysis blastRadiusAnalysis) {
        BlastRadiusAnalysisModel toReturn = new BlastRadiusAnalysisModel();
        toReturn.setTotalCallers(blastRadiusAnalysis.getTotalCallers());
        toReturn.setProductionCallers(blastRadiusAnalysis.getProductionCallers());
        toReturn.setTestCallers(blastRadiusAnalysis.getTestCallers());
        toReturn.setRiskLevel(Optional.ofNullable(blastRadiusAnalysis.getRiskLevel())
                .map(LlmResponseMapper::mapBlastRadiusRiskLevel)
                .orElse(BlastRadiusAnalysisModel.RiskLevelEnum.LOW));
        toReturn.setCriticalCallers(Optional.ofNullable(blastRadiusAnalysis.getCriticalCallers()).orElse(Collections.emptyList()));
        toReturn.setExplanation(blastRadiusAnalysis.getExplanation());
        if (Objects.nonNull(blastRadiusAnalysis.getModuleType())) {
            toReturn.setModuleType(mapModuleType(blastRadiusAnalysis.getModuleType()));
        }
        if (Objects.nonNull(blastRadiusAnalysis.getSignatureChanges())) {
            toReturn.setSignatureChanges(mapSignatureChanges(blastRadiusAnalysis.getSignatureChanges()));
        }
        if (Objects.nonNull(blastRadiusAnalysis.getExternalImpactEstimate())) {
            toReturn.setExternalImpactEstimate(mapExternalImpactEstimate(blastRadiusAnalysis.getExternalImpactEstimate()));
        }
        return toReturn;
    }
    private static BlastRadiusAnalysisModel.RiskLevelEnum mapBlastRadiusRiskLevel(LlmScoringResponse.RiskLevel riskLevel) {
        switch (riskLevel) {
            case LOW:
                return BlastRadiusAnalysisModel.RiskLevelEnum.LOW;
            case MODERATE:
                return BlastRadiusAnalysisModel.RiskLevelEnum.MODERATE;
            case HIGH:
            case VERY_HIGH:
                return BlastRadiusAnalysisModel.RiskLevelEnum.HIGH;
            case CRITICAL:
                return BlastRadiusAnalysisModel.RiskLevelEnum.CRITICAL;
            default:
                throw new IllegalArgumentException("Unknown risk level: " + riskLevel);
        }
    }
    private static BlastRadiusAnalysisModel.ModuleTypeEnum mapModuleType(LlmScoringResponse.ModuleType moduleType) {
        switch (moduleType) {
            case CORE_LIBRARY:
                return BlastRadiusAnalysisModel.ModuleTypeEnum.CORE_LIBRARY;
            case SHARED_UTILITY:
                return BlastRadiusAnalysisModel.ModuleTypeEnum.SHARED_UTILITY;
            case LEAF_APPLICATION:
                return BlastRadiusAnalysisModel.ModuleTypeEnum.LEAF_APPLICATION;
            default:
                throw new IllegalArgumentException("Unknown module type: " + moduleType);
        }
    }
    public static SignatureChangesModel mapSignatureChanges(LlmScoringResponse.SignatureChanges signatureChanges) {
        SignatureChangesModel toReturn = new SignatureChangesModel();
        toReturn.setHasBreakingChanges(signatureChanges.isHasBreakingChanges());
        toReturn.setChangedSignatures(Optional.ofNullable(signatureChanges.getChangedSignatures()).orElse(Collections.emptyList()));
        if (Objects.nonNull(signatureChanges.getBreakingChangeType())) {
            toReturn.setBreakingChangeType(mapBreakingChangeType(signatureChanges.getBreakingChangeType()));
        }
        return toReturn;
    }
    private static SignatureChangesModel.BreakingChangeTypeEnum mapBreakingChangeType(LlmScoringResponse.BreakingChangeType breakingChangeType) {
        switch (breakingChangeType) {
            case PARAMETER_ADDED:
                return SignatureChangesModel.BreakingChangeTypeEnum.PARAMETER_ADDED;
            case PARAMETER_REMOVED:
                return SignatureChangesModel.BreakingChangeTypeEnum.PARAMETER_REMOVED;
            case PARAMETER_CHANGED:
                return SignatureChangesModel.BreakingChangeTypeEnum.PARAMETER_CHANGED;
            case RETURN_TYPE_CHANGED:
                return SignatureChangesModel.BreakingChangeTypeEnum.RETURN_TYPE_CHANGED;
            case EXCEPTION_ADDED:
                return SignatureChangesModel.BreakingChangeTypeEnum.EXCEPTION_ADDED;
            default:
                throw new IllegalArgumentException("Unknown breaking change type: " + breakingChangeType);
        }
    }
    private static BlastRadiusAnalysisModel.ExternalImpactEstimateEnum mapExternalImpactEstimate(LlmScoringResponse.ExternalImpact externalImpactEstimate) {
        switch (externalImpactEstimate) {
            case NONE:
                return BlastRadiusAnalysisModel.ExternalImpactEstimateEnum.NONE;
            case LOW:
                return BlastRadiusAnalysisModel.ExternalImpactEstimateEnum.LOW;
            case MEDIUM:
                return BlastRadiusAnalysisModel.ExternalImpactEstimateEnum.MEDIUM;
            case HIGH:
                return BlastRadiusAnalysisModel.ExternalImpactEstimateEnum.HIGH;
            case UNKNOWN:
                return BlastRadiusAnalysisModel.ExternalImpactEstimateEnum.UNKNOWN;
            default:
                throw new IllegalArgumentException("Unknown external impact: " + externalImpactEstimate);
        }
    }
}
