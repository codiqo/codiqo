package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.api.RunArgs;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategory;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategorySource;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategoryView;
import io.codiqo.llm.schema.LlmScoringResponse.DimensionScore;
import io.codiqo.llm.schema.LlmScoringResponse.QualityDimensions;
import io.codiqo.llm.schema.LlmScoringResponse.TaskType;

/** What scoring takes from the local review's assessment, and what it leaves to the build and the rules. */
class LocalAssessmentTest {
    @Test
    void theReviewsJudgmentIsTaken() {
        LlmScoringResponse scored = overlaid(review());

        assertEquals("review summary", scored.getSummary());
        assertEquals(List.of("pubsub"), scored.getTags().getTechnical());
        assertEquals(List.of(TaskType.FEATURE, TaskType.TEST), scored.getTaskTypes());
        assertEquals(5, scored.getTaskComplexity());
        assertEquals(4, scored.getTaskComplexityNew());
        assertEquals(6, scored.getQualityDimensions().getIntegrationSurface().getScore());
        assertEquals("adds a topic", scored.getQualityDimensions().getIntegrationSurface().getRationale());
        assertFalse(scored.getQualityDimensions().getIntegrationSurface().isQualityGateMet());
        assertNull(scored.getQualityDimensions().getPerformance(), "a dimension the review did not score stays unjudged");
        assertEquals(List.of(reviewed(block(CodeBlockCategory.SUBSTANTIVE))), scored.getBlockCategories());
        assertEquals(5, scored.getRequiresSeniorReview());
        assertEquals(List.of("changes the retry contract"), scored.getSeniorReviewReasons());
    }
    /** the review cannot see coverage, so its opinion of it is not scored */
    @Test
    void testingCoverageIsNotTakenFromTheReview() {
        LlmScoringResponse local = review();
        local.getQualityDimensions().setTestingCoverage(new DimensionScore(9, "looks covered", true));

        assertNull(overlaid(local).getQualityDimensions().getTestingCoverage());
    }
    @Test
    void anEmptyAssessmentLeavesTheResponseEmpty() {
        assertEquals(new LlmScoringResponse(), overlaid(new LlmScoringResponse()));
    }
    /** the scoring and the server both keep a repeated unit's last label, so the first must not be passed on */
    @Test
    void aRepeatedLabelKeepsItsLastCategoryAsTheScoringDoes() {
        LlmScoringResponse local = new LlmScoringResponse();
        local.setBlockCategories(List.of(block(CodeBlockCategory.MECHANICAL), block(CodeBlockCategory.INTRICATE)));

        LlmScoringResponse scored = overlaid(local);

        assertEquals(List.of(reviewed(block(CodeBlockCategory.INTRICATE))), scored.getBlockCategories());
        assertEquals(scoreOf(new RunArgs(), local), scoreOf(new RunArgs(), scored), 0.001);
    }
    @Test
    void theTriagedStaticAnalysisReviewIsTaken() {
        LlmScoringResponse triaged = new LlmScoringResponse();
        triaged.setStaticAnalysisReview(LlmScoringResponse.StaticAnalysisReview.builder()
                .pmdFalsePositives(List.of(LlmScoringResponse.StaticAnalysisFinding.builder().rule("GodClass").build()))
                .build());

        assertEquals("GodClass", overlaid(triaged).getStaticAnalysisReview().getPmdFalsePositives().getFirst().getRule());
    }
    /** the review names the findings and judges the module; the server's caller counts and the findings' price are not its */
    @Test
    void theFindingsPriceAndTheCallerCountsAreNotTakenFromTheReview() {
        LlmScoringResponse local = new LlmScoringResponse();
        local.setQualityMultiplier(LlmScoringResponse.QualityMultiplier.builder()
                .architectureAnalysis(LlmScoringResponse.ArchitectureAnalysis.builder().solidViolations(List.of("SRP: the mapper also sends mail")).penaltyImpact(-0.05).build())
                .build());
        local.setBlastRadiusAnalysis(LlmScoringResponse.BlastRadiusAnalysis.builder()
                .totalCallers(42)
                .productionCallers(30)
                .moduleType(LlmScoringResponse.ModuleType.CORE_LIBRARY)
                .signatureChanges(LlmScoringResponse.SignatureChanges.builder().hasBreakingChanges(true).changedSignatures(List.of("Api.send(String)")).build())
                .explanation("the client library's send() gained a parameter")
                .build());

        LlmScoringResponse scored = overlaid(local);

        assertEquals(List.of("SRP: the mapper also sends mail"), scored.getQualityMultiplier().getArchitectureAnalysis().getSolidViolations());
        assertEquals(0.0, scored.getQualityMultiplier().getArchitectureAnalysis().getPenaltyImpact(), "the price is computed from the findings, never copied");
        assertEquals(LlmScoringResponse.ModuleType.CORE_LIBRARY, scored.getBlastRadiusAnalysis().getModuleType());
        assertTrue(scored.getBlastRadiusAnalysis().getSignatureChanges().isHasBreakingChanges());
        assertEquals("the client library's send() gained a parameter", scored.getBlastRadiusAnalysis().getExplanation());
        assertEquals(0, scored.getBlastRadiusAnalysis().getTotalCallers());
        assertEquals(0, scored.getBlastRadiusAnalysis().getProductionCallers());
    }
    /** the labels drive the score: a block the review calls SUBSTANTIVE scores higher than one it left unlabelled */
    @Test
    void theReviewsLabelsAreWhatTheScoreIsComputedFrom() {
        RunArgs args = new RunArgs();
        LlmScoringResponse unlabelled = review();
        unlabelled.setBlockCategories(List.of());

        double score = scoreOf(args, overlaid(review()));

        assertEquals(Math.round(Math.pow(100.0 * args.getCategorySubstantiveCoeff(), args.getVolumeExponent())), score, 0.001);
        assertTrue(score > scoreOf(args, overlaid(unlabelled)));
    }
    private static LlmScoringResponse overlaid(LlmScoringResponse local) {
        LlmScoringResponse toReturn = new LlmScoringResponse();
        LocalAssessment.overlay(toReturn, local);
        return toReturn;
    }
    /** the score the labels alone give, with none of the dimensions, whose gates and bonus would move it */
    private static double scoreOf(RunArgs args, LlmScoringResponse labelled) {
        LlmScoringResponse toReturn = new LlmScoringResponse();
        toReturn.setBlockCategories(labelled.getBlockCategories());
        new FinalScoreCalculator(args, NoopLog.INSTANCE).applyRules(toReturn, FinalScoreCalculatorTest.scoresWithFileEffort("Foo.java", 100.0), LlmScoringRequest.builder().build(), LlmScoringResponse.Bugs.builder().build());
        return toReturn.getScore();
    }
    private static LlmScoringResponse review() {
        LlmScoringResponse toReturn = new LlmScoringResponse();
        toReturn.setSummary("review summary");
        toReturn.setTags(new LlmScoringResponse.Tags(List.of("pubsub"), List.of("promotions")));
        toReturn.setTaskTypes(List.of(TaskType.FEATURE, TaskType.TEST));
        toReturn.setTaskComplexity(5);
        toReturn.setTaskComplexityNew(4);
        QualityDimensions dims = new QualityDimensions();
        dims.setIntegrationSurface(new DimensionScore(6, "adds a topic", false));
        toReturn.setQualityDimensions(dims);
        toReturn.setBlockCategories(List.of(block(CodeBlockCategory.SUBSTANTIVE)));
        toReturn.setRequiresSeniorReview(5);
        toReturn.setSeniorReviewReasons(List.of("changes the retry contract"));
        return toReturn;
    }
    private static CodeBlockCategoryView reviewed(CodeBlockCategoryView view) {
        return view.toBuilder().source(CodeBlockCategorySource.LOCAL_REVIEW).build();
    }
    private static CodeBlockCategoryView block(CodeBlockCategory category) {
        return CodeBlockCategoryView.builder().file("Foo.java").signature("doStuff()").category(category).build();
    }
}
