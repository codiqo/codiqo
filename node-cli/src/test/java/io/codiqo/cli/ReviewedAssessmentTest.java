package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.DimensionScoreModel;
import io.codiqo.client.model.LocalAssessmentModel;
import io.codiqo.client.model.LocalReviewModel;
import io.codiqo.client.model.RiskDimensionsModel;
import io.codiqo.llm.schema.LlmScoringResponse;

class ReviewedAssessmentTest {
    /** each lowers the score, and one left out reads as a gate that was met or a finding nobody made */
    @Test
    void everyGateAndArchitectureFindingReachesTheScorer() {
        LocalAssessmentModel judged = new LocalAssessmentModel()
                .solidViolations(List.of("one class does everything"))
                .architectureIssues(List.of("a cycle between two packages"))
                .qualityDimensions(new RiskDimensionsModel()
                        .architectureImpact(new DimensionScoreModel().score(4).qualityGateMet(true))
                        .concurrencyRisk(new DimensionScoreModel().score(5).rationale("no test races the two saves").qualityGateMet(false)));

        LlmScoringResponse response = ReviewedAssessment.assessment(new AnalysisSubmissionModel().localReview(new LocalReviewModel().assessment(judged)));

        assertEquals(4, response.getQualityDimensions().getArchitectureImpact().getScore());
        assertEquals(5, response.getQualityDimensions().getConcurrencyRisk().getScore());
        assertEquals("no test races the two saves", response.getQualityDimensions().getConcurrencyRisk().getRationale());
        assertFalse(response.getQualityDimensions().getConcurrencyRisk().isQualityGateMet());
        assertNull(response.getQualityDimensions().getResilience());
        assertEquals(judged.getSolidViolations(), response.getQualityMultiplier().getArchitectureAnalysis().getSolidViolations());
        assertEquals(judged.getArchitectureIssues(), response.getQualityMultiplier().getArchitectureAnalysis().getArchitectureIssues());
    }
}
