package io.codiqo.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.OffsetDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.CodeUnitModel;
import io.codiqo.client.model.CommitModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.client.model.LocationModel;
import io.codiqo.client.model.MetricsModel;
import io.codiqo.client.model.ProjectMetricsModel;
import io.codiqo.client.model.ProjectModel;
import io.codiqo.client.model.ProjectQualityModel;
import io.codiqo.client.model.SymbolKindModel;
import io.codiqo.llm.NoopLog;
import io.codiqo.llm.VolumeScoreCalculator.PreComputedScores;
import io.codiqo.llm.schema.LlmScoringResponse;

class LocalAssessmentScorerTest {
    private final RunArgs args = new RunArgs();
    private final LocalAssessmentScorer scorer = new LocalAssessmentScorer(args, NoopLog.INSTANCE);

    @Test
    void scoresTheLocalAssessmentByRules() {
        LocalAssessmentScorer.Result result = scorer.score(covered(85.0), assessment(4), LlmScoringResponse.Bugs.builder().build());

        LlmScoringResponse response = result.getResponse();
        assertEquals("moves the retry policy into the client", response.getSummary());
        assertEquals(4, response.getArchitectureEffortBonus().getArchitectureImpactScore());
        assertEquals(0.95 * 3.5 / 4, response.getArchitectureEffortBonus().getQualityFactor(), 1e-3);
        double clean = result.getPreComputedScores().getCpdRecommendedImpact() + result.getPreComputedScores().getStaticAnalysisRecommendedImpact();
        assertEquals(1.0 + clean + args.getCoverageGoodBonus(), response.getQualityMultiplier().getFinalMultiplier(), 1e-9);
        assertNotNull(response.getRiskAssessment());
        assertNull(response.getBugs(), "the review's bugs are stored with the submission, never again from the response");
    }
    @Test
    void aBlockingReviewBugCutsTheBonus() {
        LlmScoringResponse.Bugs bugs = LlmScoringResponse.Bugs.builder()
                .blocking(Lists.newArrayList(List.of(LlmScoringResponse.Bug.builder().title("lost update").build())))
                .build();
        LocalAssessmentScorer.Result result = scorer.score(covered(85.0), assessment(6), bugs);

        assertEquals(0.4 * 5.5 / 6, result.getResponse().getArchitectureEffortBonus().getQualityFactor(), 1e-3);
    }
    /** the review names the finding, the rules price it; its senior-review verdict and blast-radius judgment are recorded */
    @Test
    void theReviewsArchitectureFindingsArePricedByRules() {
        LlmScoringResponse assessment = assessment(4);
        assessment.setQualityMultiplier(LlmScoringResponse.QualityMultiplier.builder()
                .architectureAnalysis(LlmScoringResponse.ArchitectureAnalysis.builder().solidViolations(List.of("SRP: the client also parses config")).build())
                .build());
        assessment.setBlastRadiusAnalysis(LlmScoringResponse.BlastRadiusAnalysis.builder().moduleType(LlmScoringResponse.ModuleType.CORE_LIBRARY).build());
        assessment.setRequiresSeniorReview(5);
        assessment.setSeniorReviewReasons(List.of("changes the retry contract"));

        LlmScoringResponse clean = scorer.score(covered(85.0), assessment(4), LlmScoringResponse.Bugs.builder().build()).getResponse();
        LlmScoringResponse response = scorer.score(covered(85.0), assessment, LlmScoringResponse.Bugs.builder().build()).getResponse();

        assertEquals(args.getArchitectureSolidPenalty(), response.getQualityMultiplier().getArchitectureAnalysis().getPenaltyImpact(), 1e-9);
        assertEquals(clean.getQualityMultiplier().getFinalMultiplier() + args.getArchitectureSolidPenalty(), response.getQualityMultiplier().getFinalMultiplier(), 1e-9);
        assertEquals(LlmScoringResponse.ModuleType.CORE_LIBRARY, response.getBlastRadiusAnalysis().getModuleType());
        assertEquals(5, response.getRequiresSeniorReview());
    }
    @Test
    void aSubmissionIsScoredWithTheSizeOfItsProject() {
        AnalysisSubmissionModel submission = submission().projectMetrics(new ProjectMetricsModel().totalStatements(8_000).totalMethods(900)
                .methodCapQuantileProd(31).methodCapQuantileTest(15).constructorCapQuantileProd(7).constructorCapQuantileTest(3));
        PreComputedScores scores = scorer.score(submission, assessment(4), LlmScoringResponse.Bugs.builder().build()).getPreComputedScores();

        assertEquals(8_000, scores.getProjectTotalStatements());
        assertEquals(900, scores.getProjectTotalMethods());
        assertEquals(31, scores.getMethodCapQuantileProd());
        assertEquals(15, scores.getMethodCapQuantileTest());
        assertEquals(7, scores.getConstructorCapQuantileProd());
        assertEquals(3, scores.getConstructorCapQuantileTest());
        assertTrue(scores.getSizeFactor() > 0);
    }
    @Test
    void aSubmissionWithoutProjectMetricsIsScoredAsOneOfAProjectOfSizeZero() {
        LocalAssessmentScorer.Result result = scorer.score(submission(), assessment(4), LlmScoringResponse.Bugs.builder().build());

        assertEquals(0, result.getPreComputedScores().getProjectTotalStatements());
        assertEquals(0.0, result.getPreComputedScores().getSizeFactor());
        assertFalse(result.getPreComputedScores().isGlobalCapApplied());
        assertTrue(result.getPreComputedScores().getBaseEffort() > 0, "the build descriptor is scored by its lines, which need no project size");
    }
    private static AnalysisSubmissionModel submission() {
        FileChangeModel pom = new FileChangeModel().path("pom.xml").changeType(FileChangeModel.ChangeTypeEnum.MODIFY).diff("""
                diff --git a/pom.xml b/pom.xml
                --- a/pom.xml
                +++ b/pom.xml
                @@ -1,3 +1,3 @@
                 <project>
                -    <version>1.2.0</version>
                +    <version>1.3.0</version>
                 </project>
                """);
        return new AnalysisSubmissionModel()
                .project(new ProjectModel().code("org.example:service").name("service"))
                .commit(new CommitModel().sha("0123456789abcdef0123456789abcdef01234567").message("bump the version").author("Jane")
                        .timestamp(OffsetDateTime.parse("2026-10-01T10:00:00Z")))
                .files(Lists.newArrayList(List.of(pom)));
    }
    /** a commit with a changed method, since one that changes only build files gets no architecture bonus */
    private static AnalysisSubmissionModel covered(double coverage) {
        FileChangeModel service = new FileChangeModel().path("src/main/java/io/example/Service.java").changeType(FileChangeModel.ChangeTypeEnum.MODIFY)
                .diff("""
                        diff --git a/src/main/java/io/example/Service.java b/src/main/java/io/example/Service.java
                        --- a/src/main/java/io/example/Service.java
                        +++ b/src/main/java/io/example/Service.java
                        @@ -4,3 +4,3 @@
                             void handle() {
                        -        send();
                        +        retry(this::send);
                             }
                        """)
                .codeUnits(Lists.newArrayList(List.of(new CodeUnitModel()
                        .signature("io/example/Service.handle()V")
                        .kind(SymbolKindModel.METHOD)
                        .operation(CodeUnitModel.OperationEnum.MODIFY)
                        .location(new LocationModel().startLine(4).endLine(6))
                        .metrics(new MetricsModel().cyclomaticComplexity(1).cognitiveComplexity(0).codeLines(3).nonCommentCodeLines(3).nonCommentCodeStatements(2)
                                .directInvocationCount(2).parameterCount(0).fanOut(0).npath(1L).commentLines(0)))));
        return submission().files(Lists.newArrayList(List.of(service))).projectQuality(new ProjectQualityModel().changedLineCoverage(coverage));
    }
    private static LlmScoringResponse assessment(int architectureImpact) {
        return LlmScoringResponse.builder()
                .summary("moves the retry policy into the client")
                .qualityDimensions(LlmScoringResponse.QualityDimensions.builder()
                        .architectureImpact(LlmScoringResponse.DimensionScore.builder().score(architectureImpact).build())
                        .build())
                .build();
    }
}
