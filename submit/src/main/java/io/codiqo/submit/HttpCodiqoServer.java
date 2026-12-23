package io.codiqo.submit;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.api.CommitIndexApi;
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
import io.codiqo.submit.auth.CodiqoApiClients;
import io.codiqo.submit.auth.CodiqoCredential;
import io.codiqo.submit.hotspots.FixCommits;
import io.codiqo.submit.hotspots.HotspotSnapshots;
import io.codiqo.submit.review.LocalReviewRun;

/** Codiqo's REST API, for one project, as the member the credential names. */
public final class HttpCodiqoServer implements CodiqoServer {
    private final String apiUrl;
    private final String resourceUrl;
    private final Callable<CodiqoCredential> credentialSource;
    private final long connectTimeoutSeconds;
    private final long readTimeoutSeconds;
    private final String projectCode;
    private final SourceHiding hiding;
    private final Log log;
    /**
     * Resolved on the first call that needs it and shared by every later one. Resolved per call, a developer with no
     * stored login got one browser login from the fix-commit lookup in the middle of the analysis, while the language
     * servers held their memory, and when nobody approved it in time, a second one at the submission.
     */
    private CodiqoCredential credential;
    /**
     * One client for every call of the commit index: a pull request's merge looks up to
     * {@link RunArgs#MERGE_LINE_LOOKUP_LIMIT} commits up one by one, and a client per lookup is an HTTP client, a mapper
     * and a TLS handshake each. The client authorises each request as it is sent, so a refreshed login reaches it.
     */
    private CommitIndexApi commitIndex;

    /**
     * @param projectCode the code the REST API names the project by
     * @param hiding applied to every model sent, the review's trace dropped with it ({@link AnalysisSubmitter#submit})
     */
    public HttpCodiqoServer(
            String apiUrl,
            String resourceUrl,
            Callable<CodiqoCredential> credentialSource,
            long connectTimeoutSeconds,
            long readTimeoutSeconds,
            String projectCode,
            SourceHiding hiding,
            Log log) {
        this.apiUrl = Objects.requireNonNull(apiUrl);
        this.resourceUrl = Objects.requireNonNull(resourceUrl);
        this.credentialSource = Objects.requireNonNull(credentialSource);
        this.connectTimeoutSeconds = connectTimeoutSeconds;
        this.readTimeoutSeconds = readTimeoutSeconds;
        this.projectCode = Objects.requireNonNull(projectCode);
        this.hiding = Objects.requireNonNull(hiding);
        this.log = Objects.requireNonNull(log);
    }
    @Override
    public void login() throws Exception {
        credential();
    }
    @Override
    public IndexedCommits indexedCommits() {
        return sha -> IndexedCommits.of(log, commitIndexClient(), apiUrl, projectCode).contains(sha);
    }
    @Override
    public void requireRunning() throws Exception {
        ProjectHalts.requireRunning(log, commitIndexClient(), apiUrl, projectCode);
    }
    @Override
    public CommitIndexBatchResultModel indexCommits(CommitIndexBatchModel batch) throws Exception {
        CommitIndexApi client = commitIndexClient();
        return ApiRetry.call(log, "indexCommits", apiUrl, () -> client.indexCommits(projectCode, batch));
    }
    @Override
    public List<String> missingAnalyses(String branch, int limit) throws Exception {
        return ProjectHalts.missingAnalyses(log, commitIndexClient(), apiUrl, projectCode, branch, limit);
    }
    @Override
    public void exclude(String commitSha, AnalysisExcludeModel exclusion) throws Exception {
        AnalysisSubmitter.exclude(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, projectCode, commitSha, exclusion, hiding, log);
    }
    @Override
    public AnalysisAcceptedModel submit(AnalysisSubmissionModel submission, Optional<File> reviewTrace) throws Exception {
        if (reviewTrace.isPresent()) {
            return AnalysisSubmitter.submit(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, submission, reviewTrace.get(), hiding, log);
        }
        return AnalysisSubmitter.submit(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, submission, hiding, log);
    }
    @Override
    public AnalysisAcceptedModel submitUncommitted(AnalysisSubmissionModel submission) throws Exception {
        return AnalysisSubmitter.submitUncommitted(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, submission, hiding, log);
    }
    @Override
    public AnalysisResultModel awaitCompletion(UUID analysisId, Duration deadline, Duration pollInterval) throws Exception {
        return AnalysisSubmitter.awaitCompletion(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, analysisId, deadline, pollInterval, log);
    }
    /** a credential that cannot be resolved is logged like a refused halt: the caller still fails with its own cause */
    @Override
    public boolean halt(String commitSha, String reason, String detail) {
        CommitIndexApi client;
        try {
            client = commitIndexClient();
        } catch (Exception err) {
            keepInterrupt(err);
            log.error(err, "project %s could not be halted: %s", projectCode, err.getMessage());
            return false;
        }
        return ProjectHalts.halt(log, client, apiUrl, projectCode, commitSha, reason, detail, hiding.isHidden());
    }
    @Override
    public boolean hidesSource() {
        return hiding.isHidden();
    }
    @Override
    public ReviewTags projectTags() throws Exception {
        return ProjectTags.fetch(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, projectCode, log);
    }
    /** a credential that cannot be resolved leaves the review without the hint, as a failed fetch does */
    @Override
    public List<PreviousFinding> previousFindings(String commitSha) {
        CodiqoCredential member;
        try {
            member = credential();
        } catch (Exception err) {
            keepInterrupt(err);
            log.warn("previous findings: not fetched, no credential: %s", err.getMessage());
            return List.of();
        }
        return PreviousFindings.fetch(apiUrl, member, connectTimeoutSeconds, readTimeoutSeconds, projectCode, commitSha, hiding.isHidden(), log);
    }
    @Override
    public FixCommits fixCommits(Instant since) throws Exception {
        return FixCommits.fetch(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, projectCode, since, log);
    }
    @Override
    public void submitHotspots(HotspotSnapshotModel snapshot) throws Exception {
        HotspotSnapshots.submit(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds, projectCode, snapshot, hiding, log);
    }
    @Override
    public ReviewEndpoint reviewEndpoint(RunArgs args) throws Exception {
        return LocalReviewRun.endpoint(args, resourceUrl, projectCode, this::credential);
    }
    private synchronized CommitIndexApi commitIndexClient() throws Exception {
        if (Objects.isNull(commitIndex)) {
            commitIndex = new CommitIndexApi(CodiqoApiClients.newApiClient(apiUrl, credential(), connectTimeoutSeconds, readTimeoutSeconds));
        }
        return commitIndex;
    }
    private synchronized CodiqoCredential credential() throws Exception {
        if (Objects.isNull(credential)) {
            credential = credentialSource.call();
        }
        return credential;
    }
    /**
     * A login interrupted while it waited is the run being stopped, not a missing credential: the flag is set again, so
     * the review stops at its next wait rather than spending more of the model's budget.
     */
    private static void keepInterrupt(Exception err) {
        if (err instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }
}
