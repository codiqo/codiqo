package io.codiqo.submit;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.client.ApiException;
import io.codiqo.client.model.AnalysisAcceptedModel;
import io.codiqo.client.model.AnalysisExcludeModel;
import io.codiqo.client.model.AnalysisResultModel;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.CommitIndexBatchModel;
import io.codiqo.client.model.CommitIndexBatchResultModel;
import io.codiqo.client.model.HotspotSnapshotModel;
import io.codiqo.client.model.ProjectHaltModel;
import io.codiqo.llm.review.PreviousFinding;
import io.codiqo.llm.review.ReviewEndpoint;
import io.codiqo.llm.review.ReviewTags;
import io.codiqo.submit.hotspots.FixCommits;
import io.netty.handler.codec.http.HttpResponseStatus;

/** Codiqo as one run sees it, kept in memory: what the run sent is recorded for the test to read */
public final class InMemoryCodiqoServer implements CodiqoServer {
    public final Map<String, AnalysisExcludeModel> exclusions = Maps.newLinkedHashMap();
    public final List<AnalysisSubmissionModel> submissions = Lists.newArrayList();
    /** the review trace sent with each submission */
    public final List<Optional<File>> traces = Lists.newArrayList();
    /** each recorded halt: the commit and the banner's reason */
    public final List<Pair<String, String>> halts = Lists.newArrayList();
    public boolean halted;
    /** commits the server never indexed, which an exclusion answers with a 404 */
    public final Set<String> unknown = Sets.newHashSet();
    /** commits the project indexed, as a merge's line is looked up in it; indexing a batch adds nothing here */
    public final Set<String> indexed = Sets.newHashSet();
    /** each commit-index batch, in the order it was sent */
    public final List<CommitIndexBatchModel> batches = Lists.newArrayList();
    /** the commits the missing-analyses listing names, less those excluded since unless {@link #keepsListingExcluded} */
    public final List<String> missing = Lists.newArrayList();
    /** the branch and limit of each listing */
    public final List<Pair<String, Integer>> listings = Lists.newArrayList();
    public boolean keepsListingExcluded;
    public int exclusionCalls;
    public final List<AnalysisSubmissionModel> uncommitted = Lists.newArrayList();
    /** how scoring the uncommitted changes stands when the run stops waiting for it */
    public AnalysisResultModel.StatusEnum scoring = AnalysisResultModel.StatusEnum.COMPLETED;
    public boolean hidesSource;
    /** the steps an uncommitted run asks of the server, for a test that reads them beside its other fakes' */
    private final List<String> steps;

    public InMemoryCodiqoServer() {
        this(Lists.newArrayList());
    }
    public InMemoryCodiqoServer(List<String> steps) {
        this.steps = steps;
    }
    @Override
    public void login() {
        steps.add("login");
    }
    @Override
    public IndexedCommits indexedCommits() {
        return indexed::contains;
    }
    @Override
    public void requireRunning() {
        if (halted) {
            throw new ProjectHaltedException("com.example:app", new ProjectHaltModel().reason("an earlier run failed on Codiqo's side"));
        }
    }
    @Override
    public CommitIndexBatchResultModel indexCommits(CommitIndexBatchModel batch) {
        batches.add(batch);
        return new CommitIndexBatchResultModel().accepted(batch.getCommits().size());
    }
    @Override
    public List<String> missingAnalyses(String branch, int limit) {
        requireRunning();
        listings.add(Pair.of(branch, limit));
        return missing.stream().filter(sha -> keepsListingExcluded || BooleanUtils.negate(exclusions.containsKey(sha))).limit(limit).toList();
    }
    @Override
    public void exclude(String commitSha, AnalysisExcludeModel exclusion) throws ApiException {
        exclusionCalls++;
        if (unknown.contains(commitSha)) {
            throw new ApiException(HttpResponseStatus.NOT_FOUND.code(), "analysis not found: " + commitSha);
        }
        exclusions.put(commitSha, exclusion);
    }
    @Override
    public AnalysisAcceptedModel submit(AnalysisSubmissionModel submission, Optional<File> reviewTrace) {
        submissions.add(submission);
        traces.add(reviewTrace);
        return new AnalysisAcceptedModel().analysisId(UUID.randomUUID());
    }
    @Override
    public AnalysisAcceptedModel submitUncommitted(AnalysisSubmissionModel submission) {
        steps.add("submit");
        uncommitted.add(submission);
        return new AnalysisAcceptedModel().analysisId(UUID.randomUUID());
    }
    @Override
    public AnalysisResultModel awaitCompletion(UUID analysisId, Duration deadline, Duration pollInterval) {
        return new AnalysisResultModel().status(scoring);
    }
    @Override
    public boolean halt(String commitSha, String reason, String detail) {
        halts.add(Pair.of(commitSha, reason));
        return true;
    }
    @Override
    public ReviewTags projectTags() {
        return ReviewTags.NONE;
    }
    @Override
    public boolean hidesSource() {
        return hidesSource;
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
    public void submitHotspots(HotspotSnapshotModel snapshot) {
    }
    @Override
    public ReviewEndpoint reviewEndpoint(RunArgs args) {
        return new ReviewEndpoint(args.getReviewBaseUrl(), null, null);
    }
}
