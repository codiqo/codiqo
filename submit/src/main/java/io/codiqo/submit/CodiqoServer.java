package io.codiqo.submit;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.codiqo.api.RunArgs;
import io.codiqo.client.model.AnalysisAcceptedModel;
import io.codiqo.client.model.AnalysisExcludeModel;
import io.codiqo.client.model.AnalysisResultModel;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.CommitIndexBatchModel;
import io.codiqo.client.model.CommitIndexBatchResultModel;
import io.codiqo.client.model.HotspotSnapshotModel;
import io.codiqo.llm.review.PreviousFinding;
import io.codiqo.llm.review.ReviewEndpoint;
import io.codiqo.llm.review.ReviewTags;
import io.codiqo.submit.hotspots.FixCommits;

/**
 * Everything one run of the analysis asks of Codiqo, for one project. Both build tools reach Codiqo through it, so a send
 * path cannot skip source hiding or resolve a login of its own: {@link HttpCodiqoServer} hides the source of every model
 * it sends and resolves the member's credential once, on the first call that needs it.
 */
public interface CodiqoServer {
    /**
     * Resolves the member's credential now rather than on the first call that needs it, for a run whose developer is at
     * the terminal: the browser login it may open is answered there, before anything long starts.
     */
    void login() throws Exception;
    /** the commits the project indexed, asked about only for a merge ({@link CommitExclusions#mergeExclusion}) */
    IndexedCommits indexedCommits();
    /** throws {@link ProjectHaltedException} while an administrator has the project halted */
    void requireRunning() throws Exception;
    /** one batch of the commit index ({@link CommitIndexRun}), with the project's details or without */
    CommitIndexBatchResultModel indexCommits(CommitIndexBatchModel batch) throws Exception;
    /**
     * The branch's indexed commits that still lack an analysis, at most {@code limit} of them; throws
     * {@link ProjectHaltedException} while an administrator has the project halted, as {@link #requireRunning} does.
     */
    List<String> missingAnalyses(String branch, int limit) throws Exception;
    void exclude(String commitSha, AnalysisExcludeModel exclusion) throws Exception;
    /** with the local review's trace when the commit was reviewed: the trace goes with the review it explains, never alone */
    AnalysisAcceptedModel submit(AnalysisSubmissionModel submission, Optional<File> reviewTrace) throws Exception;
    AnalysisAcceptedModel submitUncommitted(AnalysisSubmissionModel submission) throws Exception;
    AnalysisResultModel awaitCompletion(UUID analysisId, Duration deadline, Duration pollInterval) throws Exception;
    /**
     * Records the failure as the project's halt, and says whether it was recorded; it never throws, so the run still
     * fails with its own cause ({@link ProjectHalts#halt}).
     *
     * @param reason what the halt banner shows ({@link ProjectHalts#reasonOf} for a failure known by its exception)
     * @param detail what an administrator reads behind it, the failure's stack trace for one
     */
    boolean halt(String commitSha, String reason, String detail);
    /** whether the project hides its source, whose submissions carry none of the text a review writes */
    boolean hidesSource();
    ReviewTags projectTags() throws Exception;
    /** best-effort: none when they cannot be fetched, or when the project hides its source ({@link PreviousFindings}) */
    List<PreviousFinding> previousFindings(String commitSha);
    FixCommits fixCommits(Instant since) throws Exception;
    void submitHotspots(HotspotSnapshotModel snapshot) throws Exception;
    /** the end point the local review calls its models at ({@link io.codiqo.submit.review.LocalReviewRun#endpoint}) */
    ReviewEndpoint reviewEndpoint(RunArgs args) throws Exception;
}
