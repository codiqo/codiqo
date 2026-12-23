package io.codiqo.submit.outcome;

import io.codiqo.client.model.AnalysisAcceptedModel;
import io.codiqo.client.model.AnalysisResultModel;
import io.codiqo.llm.review.ReviewVerdict;
import lombok.Value;

/**
 * What an uncommitted run did with the developer's changes ({@code GLOSSARY.md}). Only a review or a scoring that failed
 * fails the build tool's run; a failure of any other kind is thrown, never an outcome.
 */
public sealed interface UncommittedOutcome {
    @Value
    final class Scored implements UncommittedOutcome {
        AnalysisResultModel result;
    }

    /** accepted, and not scored within the wait: the server goes on scoring, and the log names where to read the result */
    @Value
    final class StillScoring implements UncommittedOutcome {
        AnalysisAcceptedModel accepted;
    }

    /** analysed and written out by a run that submits nothing */
    @Value
    final class KeptLocal implements UncommittedOutcome {
    }

    /** no change, or none to a file the analysis reads */
    @Value
    final class NothingToSubmit implements UncommittedOutcome {
        String reason;
    }

    /** the review failed, which leaves the changes unjudged, so nothing was sent */
    @Value
    final class ReviewFailed implements UncommittedOutcome {
        ReviewVerdict.Failed verdict;
    }

    /** the server accepted the submission and could not score it */
    @Value
    final class ScoringFailed implements UncommittedOutcome {
        AnalysisAcceptedModel accepted;
    }
}
