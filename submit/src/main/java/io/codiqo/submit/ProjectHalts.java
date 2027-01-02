package io.codiqo.submit;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.ApiException;
import io.codiqo.client.api.CommitIndexApi;
import io.codiqo.client.model.MissingAnalysesModel;
import io.codiqo.client.model.ProjectHaltRequestModel;
import io.codiqo.llm.SecretRedaction;
import io.codiqo.llm.review.ReviewTrace;
import io.codiqo.util.DownloadFailedException;
import io.codiqo.util.Interrupts;
import lombok.experimental.UtilityClass;

/**
 * The circuit breaker of scheduled analysis. A run that fails on codiqo's side submits nothing, so the next scheduled
 * run lists the same commit as missing and starts its paid local review again, every hour, for as long as nobody looks.
 * A failed run therefore halts the project on the server, and every later run refuses to start until an administrator
 * resumes it in codiqo-web.
 */
@UtilityClass
public class ProjectHalts {
    /** the request model's limits; a longer reason or detail would make the server refuse the halt itself */
    private static final int REASON_LIMIT = 2000;
    private static final int DETAIL_LIMIT = 64 * 1024;
    private static final String SEPARATOR = "; ";
    /** the shortest length {@link StringUtils#abbreviate(String, int)} accepts: room for one character and its ellipsis */
    private static final int MIN_ABBREVIATION = 4;

    /** where the failed commit's review trace is, for the run's watcher; the run's log when no review left one */
    public String traceOf(RunArgs args, String commitSha) {
        File trace = ReviewTrace.file(args, commitSha);
        return trace.isFile() ? "review trace " + trace.getAbsolutePath() : "no review trace; see the commit's analysis log";
    }
    /**
     * Whether a failed run leaves the project running. A run that was stopped is not a failure of codiqo's
     * ({@link Interrupts#stopped}). A build the author broke with
     * skipOnBuildFailure off is the author's failure ({@link CommitBuildFailedException}). A tool that could not be
     * downloaded is the download host's ({@link DownloadFailedException}): it heals on its own, and halting on it held
     * thirteen projects until an administrator resumed each one after download.eclipse.org went down.
     */
    public boolean haltsNothing(Throwable err) {
        return BooleanUtils.or(new boolean[] {
                Interrupts.stopped(err),
                ExceptionUtils.indexOfThrowable(err, CommitBuildFailedException.class) >= 0,
                ExceptionUtils.indexOfThrowable(err, DownloadFailedException.class) >= 0 });
    }
    /** throws {@link ProjectHaltedException} when the server holds the project's runs */
    public void requireRunning(Log log, CommitIndexApi client, String apiUrl, String projectId) throws ApiException {
        missingAnalyses(log, client, apiUrl, projectId, null, 1);
    }
    /** the listing carries the project's halt, so it throws {@link ProjectHaltedException} while the server holds the runs */
    public List<String> missingAnalyses(Log log, CommitIndexApi client, String apiUrl, String projectId, String branch, int limit) throws ApiException {
        MissingAnalysesModel response = ApiRetry.call(log, "listMissingAnalyses", apiUrl, () -> client.listMissingAnalyses(projectId, branch, limit));
        if (Objects.nonNull(response.getHalt())) {
            throw new ProjectHaltedException(projectId, response.getHalt());
        }
        return Optional.ofNullable(response.getCommitShas()).orElse(Collections.emptyList());
    }
    /**
     * Records the failure as the project's halt, and says whether it was recorded. A halt that cannot be recorded is
     * logged as an error and the caller still fails with the original cause: losing that cause to the halt's own failure
     * would leave nothing to investigate. A failure known by its exception halts with {@link #reasonOf} and its stack
     * trace; one known only by its description is a run killed from outside, which left no exception. The
     * result matters to {@code halt-project}, whose whole job is the halt: a goal that succeeded without recording it
     * would hide from the GitHub Action that the next scheduled run will pay for the same commit's review again.
     */
    public boolean halt(Log log, CommitIndexApi client, String apiUrl, String projectId, String commitSha, String reason, String detail, boolean sourceHidden) {
        /**
         * The detail can be the tail of the run's log, written before the GitHub Action redacts its logs, and a test or
         * a transport trace there may echo a credential; administrators read the halt on the server. Scrubbed as the
         * review trace is before it is sent.
         */
        Map<String, String> environment = SecretRedaction.environment();
        ProjectHaltRequestModel request = new ProjectHaltRequestModel()
                .commitSha(commitSha)
                .reason(StringUtils.abbreviate(SecretRedaction.redactText(reason, environment), REASON_LIMIT))
                .detail(StringUtils.abbreviate(SecretRedaction.redactText(detail, environment), DETAIL_LIMIT));
        /**
         * A hidden-source run's halt keeps its reason without names and drops the detail, a log quoting the build. It
         * needs no key, so a halt whose key could not be read is still recorded: a lost halt makes the next scheduled run
         * pay for the same review again.
         */
        if (sourceHidden) {
            request.setSourceHidden(true);
            request.setReason(SourceHiding.reason(request.getReason()));
            request.setDetail(null);
        }
        try {
            ApiRetry.call(log, "haltProject", apiUrl, () -> {
                client.haltProject(projectId, request);
                return null;
            });
            log.error("project %s halted: scheduled runs stop until it is resumed in codiqo-web (commit %s: %s)", projectId, commitSha, request.getReason());
            return true;
        } catch (Exception err) {
            log.error(err, "project %s could not be halted after commit %s failed; the next scheduled run will try it again", projectId, commitSha);
            return false;
        }
    }
    /**
     * The end of a killed run's log, where its last words are: a build log runs to hundreds of megabytes, and no more than
     * a halt's detail is read. It starts with a whole line, since half a secret is none that the redaction recognises. When
     * the last line alone is longer than that, such as a command that names hundreds of files, it starts with a whole word
     * of it: the halt would otherwise say nothing of what ran last.
     */
    public String tailOf(File log) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(log, "r")) {
            long start = Math.max(0L, file.length() - DETAIL_LIMIT);
            byte[] tail = new byte[Math.toIntExact(file.length() - start)];
            file.seek(start);
            file.readFully(tail);
            String text = new String(tail, StandardCharsets.UTF_8);
            if (start == 0) {
                return text;
            }
            String lines = StringUtils.substringAfter(text, StringUtils.LF);
            return StringUtils.isBlank(lines) ? StringUtils.substringAfter(text, StringUtils.SPACE) : lines;
        }
    }
    /**
     * The root cause names the failure of a run that failed by an exception. A review that failed on the model provider
     * halts with the review verdict's own reason instead ({@link #reason}), whose provider answers the root cause does
     * not carry: nine projects once halted with "session ... finished without an answer" while the provider answered
     * 429 for eight hours, and only the detail said so, which the halt banner in codiqo-web does not show.
     */
    public String reasonOf(Throwable cause) {
        return ExceptionUtils.getRootCauseMessage(cause);
    }
    /** the failure followed by the provider's failed answers, the failure shortened so the answers fit the reason's limit */
    public String reason(String failure, String providerSummary) {
        String summary = SEPARATOR + providerSummary;
        return StringUtils.abbreviate(failure, Math.max(MIN_ABBREVIATION, REASON_LIMIT - summary.length())) + summary;
    }
    /** as above, for a failure the provider's answers may not have accompanied */
    public String reason(String failure, Optional<String> providerSummary) {
        return providerSummary.map(summary -> reason(failure, summary)).orElse(failure);
    }
}
