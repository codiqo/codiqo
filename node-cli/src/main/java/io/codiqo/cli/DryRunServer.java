package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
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
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.IndexedCommits;
import io.codiqo.submit.auth.CodiqoCredential;
import io.codiqo.submit.auth.CodiqoCredentials;
import io.codiqo.submit.hotspots.FixCommits;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Codiqo for a run that sends no analysis: what the run would have submitted or excluded is kept in memory for the driver
 * to report, and no project is involved. A review, when the run asks for one, is the exception to using no credential:
 * its model calls go through Codiqo's proxy with the stored browser login, and are paid for by that login's organization.
 */
@Getter
@RequiredArgsConstructor
public final class DryRunServer implements CodiqoServer {
    private static final String NOTHING_SENT = "a dry run sends nothing, so it has no answer to wait for";

    private final List<AnalysisSubmissionModel> submissions = Lists.newArrayList();
    private final Log log;

    @Override
    public void login() {}
    @Override
    public IndexedCommits indexedCommits() {
        return IndexedCommits.NONE;
    }
    @Override
    public void requireRunning() {}
    @Override
    public CommitIndexBatchResultModel indexCommits(CommitIndexBatchModel batch) {
        return new CommitIndexBatchResultModel().accepted(batch.getCommits().size());
    }
    @Override
    public List<String> missingAnalyses(String branch, int limit) {
        return List.of();
    }
    /** the outcome of the run carries the exclusion */
    @Override
    public void exclude(String commitSha, AnalysisExcludeModel exclusion) {}
    @Override
    public AnalysisAcceptedModel submit(AnalysisSubmissionModel submission, Optional<File> reviewTrace) {
        submissions.add(submission);
        return new AnalysisAcceptedModel().analysisId(UUID.randomUUID());
    }
    @Override
    public AnalysisAcceptedModel submitUncommitted(AnalysisSubmissionModel submission) {
        return submit(submission, Optional.empty());
    }
    @Override
    public AnalysisResultModel awaitCompletion(UUID analysisId, Duration deadline, Duration pollInterval) {
        throw new UnsupportedOperationException(NOTHING_SENT);
    }
    @Override
    public boolean halt(String commitSha, String reason, String detail) {
        return false;
    }
    @Override
    public boolean hidesSource() {
        return false;
    }
    @Override
    public ReviewTags projectTags() {
        return ReviewTags.NONE;
    }
    @Override
    public List<PreviousFinding> previousFindings(String commitSha) {
        return List.of();
    }
    @Override
    public FixCommits fixCommits(Instant since) {
        return FixCommits.byMessage();
    }
    @Override
    public void submitHotspots(HotspotSnapshotModel snapshot) {}
    @Override
    public ReviewEndpoint reviewEndpoint(RunArgs args) throws IOException {
        ReviewEndpoint toReturn = new ReviewEndpoint(args.getReviewBaseUrl(), null, null);
        if (toReturn.isProxiedBy(RunArgs.DEFAULT_RESOURCE_URL)) {
            CodiqoCredential member = CodiqoCredentials.resolve(null, RunArgs.DEFAULT_AUTH_URL, RunArgs.DEFAULT_RESOURCE_URL, false, log)
                    .orElseThrow(() -> new IOException("a review needs a Codiqo login, and none is stored in ~/.codiqo"));
            toReturn = new ReviewEndpoint(args.getReviewBaseUrl(), null, member);
        }
        return toReturn;
    }
}
