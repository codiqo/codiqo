package io.codiqo.llm.client;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.llm.FinalScoreCalculator;
import io.codiqo.llm.LocalAssessment;
import io.codiqo.llm.SubmissionToRequestMapper;
import io.codiqo.llm.VolumeScoreCalculator;
import io.codiqo.llm.VolumeScoreCalculator.PreComputedScores;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringResponse;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import com.google.common.annotations.VisibleForTesting;

/**
 * Scores a commit from its local assessment alone, with no model call: the labels, dimensions
 * and findings are the local review's, and the volume, diff classification, quality multiplier, bonus and risk follow
 * from them by rules ({@link FinalScoreCalculator#applyRules}). The review's own tokens were spent, and recorded,
 * through the LLM proxy.
 */
public class LocalAssessmentScorer {
    /** the model name an analysis scored this way records */
    public static final String MODEL = "local-assessment";

    private final SubmissionToRequestMapper requestMapper;
    private final VolumeScoreCalculator volumeCalculator;
    private final FinalScoreCalculator finalScoreCalculator;
    private final Log log;

    public LocalAssessmentScorer(RunArgs args, Log log) {
        this.log = Objects.requireNonNull(log);
        this.requestMapper = new SubmissionToRequestMapper(args);
        this.volumeCalculator = new VolumeScoreCalculator(args);
        this.finalScoreCalculator = new FinalScoreCalculator(args, log);
    }
    /**
     * The size of the project the commit belongs to is read from the submission's project metrics. A submission without
     * them is scored as one of a project of size zero, with no size cap.
     *
     * @param localAssessment the review's judgment, given beside the submission because the server stores it apart: the
     *                        submission it rebuilds to score a commit again carries no local review
     * @param reviewBugs      the local review's bugs, stored with the submission and therefore left off the response;
     *                        they decide the architecture quality factor
     */
    public Result score(AnalysisSubmissionModel submission, LlmScoringResponse localAssessment, LlmScoringResponse.Bugs reviewBugs) {
        LlmScoringRequest request = requestMapper.apply(submission);
        PreComputedScores preComputedScores = volumeCalculator.calculate(request);

        LlmScoringResponse response = new LlmScoringResponse();
        LocalAssessment.overlay(response, localAssessment);
        finalScoreCalculator.applyRules(response, preComputedScores, request, reviewBugs);
        removeTestCodeEstimates(response, request);
        log.info(String.format(Locale.ROOT, "scored from the local assessment by rules: %.2f", response.getScore()));

        return new Result(response, preComputedScores);
    }
    /** an estimate of how much a test unit's change matters is the production code's business; the review gives none for tests */
    @VisibleForTesting
    public static void removeTestCodeEstimates(LlmScoringResponse response, LlmScoringRequest request) {
        List<LlmScoringResponse.ModifyImpactEstimate> estimates = response.getModifyImpactEstimates();
        if (CollectionUtils.isNotEmpty(estimates)) {
            Set<String> testCodeSignatures = request.getCodeBlockChanges().stream()
                    .filter(LlmScoringRequest.CodeBlockChange::isTest)
                    .map(LlmScoringRequest.CodeBlockChange::getSignature)
                    .collect(Collectors.toSet());

            estimates.removeIf(estimate -> testCodeSignatures.contains(estimate.getSignature()));
        }
    }

    /** the scored response, and the volume and impact figures the rules computed it from */
    public static final class Result extends ImmutablePair<LlmScoringResponse, PreComputedScores> {
        public Result(LlmScoringResponse response, PreComputedScores preComputedScores) {
            super(response, preComputedScores);
        }
        public LlmScoringResponse getResponse() {
            return getLeft();
        }
        public PreComputedScores getPreComputedScores() {
            return getRight();
        }
    }
}
