package io.codiqo.llm;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.google.common.collect.Lists;

import io.codiqo.client.model.BlastRadiusAnalysisModel;
import io.codiqo.client.model.BugModel;
import io.codiqo.client.model.BugsModel;
import io.codiqo.client.model.ReviewTagsModel;
import io.codiqo.client.model.RiskDimensionsModel;
import io.codiqo.client.model.SignatureChangesModel;
import io.codiqo.client.model.StaticAnalysisFindingModel;
import io.codiqo.client.model.StaticAnalysisReviewModel;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.llm.schema.LlmScoringResponse.BlastRadiusAnalysis;
import io.codiqo.llm.schema.LlmScoringResponse.BreakingChangeType;
import io.codiqo.llm.schema.LlmScoringResponse.Bug;
import io.codiqo.llm.schema.LlmScoringResponse.BugSource;
import io.codiqo.llm.schema.LlmScoringResponse.BugType;
import io.codiqo.llm.schema.LlmScoringResponse.Bugs;
import io.codiqo.llm.schema.LlmScoringResponse.Confidence;
import io.codiqo.llm.schema.LlmScoringResponse.DimensionScore;
import io.codiqo.llm.schema.LlmScoringResponse.ExternalImpact;
import io.codiqo.llm.schema.LlmScoringResponse.FindingSeverity;
import io.codiqo.llm.schema.LlmScoringResponse.ModuleType;
import io.codiqo.llm.schema.LlmScoringResponse.QualityDimensions;
import io.codiqo.llm.schema.LlmScoringResponse.RiskLevel;
import io.codiqo.llm.schema.LlmScoringResponse.SignatureChanges;
import io.codiqo.llm.schema.LlmScoringResponse.StaticAnalysisFinding;
import io.codiqo.llm.schema.LlmScoringResponse.StaticAnalysisReview;
import io.codiqo.llm.schema.LlmScoringResponse.Tags;

class LlmResponseMapperTest {

    @Test
    void bugFieldDefaultsApplyWhenEnumsOmitted() {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBugs(Bugs.builder()
                .blocking(Lists.newArrayList(List.of(Bug.builder().title("blocker").build())))
                .build());

        BugsModel bugs = LlmResponseMapper.mapBugs(response.getBugs());

        BugModel mapped = bugs.getBlocking().get(0);
        assertEquals(BugModel.TypeEnum.OTHER, mapped.getType());
        assertEquals(BugModel.ConfidenceEnum.MEDIUM, mapped.getConfidence());
        assertEquals(BugModel.SourceEnum.LLM, mapped.getSource());
        assertTrue(bugs.getHasBlockingBugs());
        assertTrue(bugs.getMajor().isEmpty(), "missing major list becomes empty");
        assertTrue(bugs.getMinor().isEmpty(), "missing minor list becomes empty");
    }

    @Test
    void emptyBugsSetHasBlockingBugsFalse() {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBugs(new Bugs());

        BugsModel bugs = LlmResponseMapper.mapBugs(response.getBugs());

        assertFalse(bugs.getHasBlockingBugs());
    }

    @Test
    void tagsWithNullSubListsBecomeEmpty() {
        LlmScoringResponse response = new LlmScoringResponse();
        Tags tags = new Tags();
        tags.setTechnical(null);
        tags.setFunctional(null);
        response.setTags(tags);

        ReviewTagsModel mapped = LlmResponseMapper.mapTags(response.getTags());

        assertTrue(mapped.getTechnical().isEmpty());
        assertTrue(mapped.getFunctional().isEmpty());
    }

    @Test
    void qualityDimensionsMapsOnlyProvidedDimensions() {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setQualityDimensions(QualityDimensions.builder()
                .architectureImpact(DimensionScore.builder().score(4).rationale("solid").qualityGateMet(true).build())
                .performance(DimensionScore.builder().score(2).rationale("ok").qualityGateMet(false).build())
                .build());

        RiskDimensionsModel mapped = LlmResponseMapper.mapQualityDimensions(response.getQualityDimensions());

        assertEquals(4, mapped.getArchitectureImpact().getScore());
        assertEquals("solid", mapped.getArchitectureImpact().getRationale());
        assertTrue(mapped.getArchitectureImpact().getQualityGateMet());
        assertEquals(2, mapped.getPerformance().getScore());
        assertNull(mapped.getConcurrencyRisk(), "dimensions not supplied stay null");
        assertNull(mapped.getSecuritySensitivity());
    }

    @Test
    void staticAnalysisReviewDefaultsAllSixListsWhenInputLacksThem() {
        LlmScoringResponse response = new LlmScoringResponse();
        StaticAnalysisReview review = new StaticAnalysisReview();
        review.setPmdInChangedLines(null);
        review.setPmdPreExisting(null);
        review.setPmdFalsePositives(null);
        review.setSpotbugsInChangedLines(null);
        review.setSpotbugsPreExisting(null);
        review.setSpotbugsFalsePositives(null);
        response.setStaticAnalysisReview(review);

        StaticAnalysisReviewModel mappedReview = LlmResponseMapper.mapStaticAnalysisReview(response.getStaticAnalysisReview());

        assertTrue(mappedReview.getPmdInChangedLines().isEmpty());
        assertTrue(mappedReview.getPmdPreExisting().isEmpty());
        assertTrue(mappedReview.getPmdFalsePositives().isEmpty());
        assertTrue(mappedReview.getSpotbugsInChangedLines().isEmpty());
        assertTrue(mappedReview.getSpotbugsPreExisting().isEmpty());
        assertTrue(mappedReview.getSpotbugsFalsePositives().isEmpty());
    }

    @Test
    void staticAnalysisFindingNullSeverityFallsBackToInfo() {
        LlmScoringResponse response = new LlmScoringResponse();
        StaticAnalysisReview review = new StaticAnalysisReview();
        review.setPmdInChangedLines(Lists.newArrayList(List.of(
                StaticAnalysisFinding.builder().rule("R1").file("F.java").line(10).assessment("tp").build())));
        response.setStaticAnalysisReview(review);

        StaticAnalysisReviewModel mappedReview = LlmResponseMapper.mapStaticAnalysisReview(response.getStaticAnalysisReview());

        StaticAnalysisFindingModel finding = mappedReview.getPmdInChangedLines().get(0);
        assertEquals("R1", finding.getRule());
        assertEquals("F.java", finding.getFile());
        assertEquals(10, finding.getLine());
        assertEquals(StaticAnalysisFindingModel.SeverityEnum.INFO, finding.getSeverity());
    }

    @Test
    void staticAnalysisFindingReducedSeverityIsPreserved() {
        LlmScoringResponse response = new LlmScoringResponse();
        StaticAnalysisReview review = new StaticAnalysisReview();
        review.setPmdInChangedLines(Lists.newArrayList(List.of(
                StaticAnalysisFinding.builder().rule("MethodNamingConventions")
                        .severity(FindingSeverity.INFO).toolSeverity(FindingSeverity.ERROR).build())));
        response.setStaticAnalysisReview(review);

        StaticAnalysisReviewModel mappedReview = LlmResponseMapper.mapStaticAnalysisReview(response.getStaticAnalysisReview());

        StaticAnalysisFindingModel finding = mappedReview.getPmdInChangedLines().iterator().next();
        assertEquals(StaticAnalysisFindingModel.SeverityEnum.INFO, finding.getSeverity());
        assertEquals(StaticAnalysisFindingModel.ToolSeverityEnum.ERROR, finding.getToolSeverity());
    }

    @Test
    void staticAnalysisFindingRaisedSeverityIsClampedToToolSeverity() {
        LlmScoringResponse response = new LlmScoringResponse();
        StaticAnalysisReview review = new StaticAnalysisReview();
        review.setPmdInChangedLines(Lists.newArrayList(List.of(
                StaticAnalysisFinding.builder().rule("R1")
                        .severity(FindingSeverity.ERROR).toolSeverity(FindingSeverity.WARNING).build())));
        response.setStaticAnalysisReview(review);

        StaticAnalysisReviewModel mappedReview = LlmResponseMapper.mapStaticAnalysisReview(response.getStaticAnalysisReview());

        StaticAnalysisFindingModel finding = mappedReview.getPmdInChangedLines().iterator().next();
        assertEquals(StaticAnalysisFindingModel.SeverityEnum.WARNING, finding.getSeverity(),
                "re-review must never raise severity above the tool-reported level");
        assertEquals(StaticAnalysisFindingModel.ToolSeverityEnum.WARNING, finding.getToolSeverity());
    }

    @Test
    void staticAnalysisFindingWithoutToolSeverityKeepsReviewedSeverity() {
        LlmScoringResponse response = new LlmScoringResponse();
        StaticAnalysisReview review = new StaticAnalysisReview();
        review.setPmdInChangedLines(Lists.newArrayList(List.of(
                StaticAnalysisFinding.builder().rule("R1").severity(FindingSeverity.ERROR).build())));
        response.setStaticAnalysisReview(review);

        StaticAnalysisReviewModel mappedReview = LlmResponseMapper.mapStaticAnalysisReview(response.getStaticAnalysisReview());

        StaticAnalysisFindingModel finding = mappedReview.getPmdInChangedLines().iterator().next();
        assertEquals(StaticAnalysisFindingModel.SeverityEnum.ERROR, finding.getSeverity());
        assertNull(finding.getToolSeverity());
    }

    @Test
    void blastRadiusVeryHighCollapsesToHigh() {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlastRadiusAnalysis(BlastRadiusAnalysis.builder()
                .totalCallers(12)
                .productionCallers(9)
                .testCallers(3)
                .riskLevel(RiskLevel.VERY_HIGH)
                .build());

        BlastRadiusAnalysisModel blastRadius = LlmResponseMapper.mapBlastRadiusAnalysis(response.getBlastRadiusAnalysis());

        assertEquals(BlastRadiusAnalysisModel.RiskLevelEnum.HIGH, blastRadius.getRiskLevel(),
                "VERY_HIGH collapses into HIGH for the public blast-radius enum");
    }

    @ParameterizedTest
    @EnumSource(RiskLevel.class)
    void blastRadiusMapsEveryRiskLevelEnum(RiskLevel level) {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlastRadiusAnalysis(BlastRadiusAnalysis.builder().riskLevel(level).build());

        BlastRadiusAnalysisModel blastRadius = LlmResponseMapper.mapBlastRadiusAnalysis(response.getBlastRadiusAnalysis());

        assertNotNull(blastRadius.getRiskLevel(),
                "every input RiskLevel must map to some output enum");
    }

    @ParameterizedTest
    @EnumSource(BugType.class)
    void bugTypeIsExhaustivelyMapped(BugType input) {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBugs(Bugs.builder()
                .blocking(Lists.newArrayList(List.of(Bug.builder().type(input).build())))
                .build());

        BugsModel bugs = LlmResponseMapper.mapBugs(response.getBugs());

        assertEquals(input.name(), bugs.getBlocking().get(0).getType().name());
    }

    @ParameterizedTest
    @EnumSource(Confidence.class)
    void bugConfidenceIsExhaustivelyMapped(Confidence input) {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBugs(Bugs.builder()
                .blocking(Lists.newArrayList(List.of(Bug.builder().confidence(input).build())))
                .build());

        BugsModel bugs = LlmResponseMapper.mapBugs(response.getBugs());

        assertEquals(input.name(), bugs.getBlocking().get(0).getConfidence().name());
    }

    @ParameterizedTest
    @EnumSource(BugSource.class)
    void bugSourceIsExhaustivelyMapped(BugSource input) {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBugs(Bugs.builder()
                .blocking(Lists.newArrayList(List.of(Bug.builder().source(input).build())))
                .build());

        BugsModel bugs = LlmResponseMapper.mapBugs(response.getBugs());

        assertEquals(input.name(), bugs.getBlocking().get(0).getSource().name());
    }

    @ParameterizedTest
    @EnumSource(FindingSeverity.class)
    void findingSeverityIsExhaustivelyMapped(FindingSeverity input) {
        LlmScoringResponse response = new LlmScoringResponse();
        StaticAnalysisReview review = new StaticAnalysisReview();
        review.setPmdInChangedLines(Lists.newArrayList(List.of(
                StaticAnalysisFinding.builder().rule("R").severity(input).build())));
        response.setStaticAnalysisReview(review);

        StaticAnalysisReviewModel mappedReview = LlmResponseMapper.mapStaticAnalysisReview(response.getStaticAnalysisReview());

        assertEquals(input.name(),
                mappedReview.getPmdInChangedLines().get(0).getSeverity().name());
    }

    @ParameterizedTest
    @EnumSource(ModuleType.class)
    void moduleTypeIsExhaustivelyMapped(ModuleType input) {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlastRadiusAnalysis(BlastRadiusAnalysis.builder().moduleType(input).build());

        BlastRadiusAnalysisModel blastRadius = LlmResponseMapper.mapBlastRadiusAnalysis(response.getBlastRadiusAnalysis());

        assertEquals(input.name(), blastRadius.getModuleType().name());
    }

    @ParameterizedTest
    @EnumSource(ExternalImpact.class)
    void externalImpactIsExhaustivelyMapped(ExternalImpact input) {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlastRadiusAnalysis(BlastRadiusAnalysis.builder().externalImpactEstimate(input).build());

        BlastRadiusAnalysisModel blastRadius = LlmResponseMapper.mapBlastRadiusAnalysis(response.getBlastRadiusAnalysis());

        assertEquals(input.name(),
                blastRadius.getExternalImpactEstimate().name());
    }

    @ParameterizedTest
    @EnumSource(BreakingChangeType.class)
    void breakingChangeTypeIsExhaustivelyMapped(BreakingChangeType input) {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlastRadiusAnalysis(BlastRadiusAnalysis.builder()
                .signatureChanges(SignatureChanges.builder()
                        .hasBreakingChanges(true)
                        .breakingChangeType(input)
                        .build())
                .build());

        BlastRadiusAnalysisModel blastRadius = LlmResponseMapper.mapBlastRadiusAnalysis(response.getBlastRadiusAnalysis());

        SignatureChangesModel mapped = blastRadius.getSignatureChanges();
        assertTrue(mapped.getHasBreakingChanges());
        assertEquals(input.name(), mapped.getBreakingChangeType().name());
    }

    @Test
    void blastRadiusCollectionsDefaultToEmptyWhenNull() {
        LlmScoringResponse response = new LlmScoringResponse();
        BlastRadiusAnalysis blast = new BlastRadiusAnalysis();
        blast.setCriticalCallers(null);
        response.setBlastRadiusAnalysis(blast);

        BlastRadiusAnalysisModel blastRadius = LlmResponseMapper.mapBlastRadiusAnalysis(response.getBlastRadiusAnalysis());

        assertTrue(blastRadius.getCriticalCallers().isEmpty());
        assertEquals(BlastRadiusAnalysisModel.RiskLevelEnum.LOW, blastRadius.getRiskLevel(),
                "missing blast-radius riskLevel falls back to LOW");
    }
}
