package io.codiqo.submit;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;

import io.codiqo.client.model.AnalysisBuildFailureModel;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.submit.outcome.CompileFailure;
import lombok.experimental.UtilityClass;

/**
 * The populator sequence every submission runs, in one place. The project model comes first, since the metrics are
 * computed over its modules; a build tool contributes only what it resolved the modules' dependencies to.
 */
@UtilityClass
public class SubmissionAssembly {
    /**
     * Grep marker for the one transition that silently changes the scoring regime. It is written into the persisted
     * build-failure detail as well as the log, because a log line outlives nothing: retention is finite, and the
     * question of why an analysis scored the way it did outlives it.
     */
    public static final String DIFF_ONLY_FALLBACK_MARKER = "[codiqo] source-only degraded index failed";

    /** a fully indexed submission: coverage, static analysis and duplication were all captured. */
    public void full(SubmissionContext ctx, ModuleDependencies dependencies) {
        full(ctx, dependencies, _ -> { });
    }
    /** as {@link #full(SubmissionContext, ModuleDependencies)}, with a hook between the populators and {@link #finish}. */
    public void full(SubmissionContext ctx, ModuleDependencies dependencies, Consumer<SubmissionContext> afterPopulators) {
        new ProjectModelPopulator(dependencies).accept(ctx);
        new CommitModelPopulator().accept(ctx);
        new ModuleLevelMetricsPopulator().accept(ctx);
        new FileAnalysisPopulator().accept(ctx);
        new EffectiveChangePopulator().accept(ctx);
        new IndexModelPopulator().accept(ctx);

        new DuplicationReportPopulator().accept(ctx);
        new MetricsAggregator().accept(ctx);
        new ExcludedCoverageClassPopulator().accept(ctx);

        afterPopulators.accept(ctx);
        finish(ctx);
    }
    /**
     * the source-only degraded submission for a failed build. Only the driver-score statistics are populated, so the
     * quality and coverage aggregates stay absent rather than being fabricated as zeros.
     */
    public void degraded(SubmissionContext ctx, ModuleDependencies dependencies) {
        new ProjectModelPopulator(dependencies).accept(ctx);
        new CommitModelPopulator().accept(ctx);
        new ModuleLevelMetricsPopulator().accept(ctx);
        new FileAnalysisPopulator().accept(ctx);
        new EffectiveChangePopulator().accept(ctx);

        MetricsAggregator.populateDriverMetrics(ctx);

        finish(ctx);
    }
    /** git diff and commit metadata only: no modules, so no dependencies, no code units, no coverage, no project-level metrics. */
    public void diffOnly(SubmissionContext ctx) {
        new ProjectModelPopulator(_ -> List.of()).accept(ctx);
        new CommitModelPopulator().accept(ctx);
        new FileAnalysisPopulator().accept(ctx);

        finish(ctx);
    }
    /** the failed build a degraded submission carries, built the same way by both build tools */
    public AnalysisBuildFailureModel buildFailure(String reason, AnalysisExcludeCategory category, String detail, CompileFailure compileFailure) {
        AnalysisBuildFailureModel toReturn = new AnalysisBuildFailureModel();
        toReturn.setReason(reason);
        toReturn.setCategory(category);
        toReturn.setDetail(detail);
        toReturn.setCompileErrors(compileFailure.getErrors());
        toReturn.setChangesCompiled(compileFailure.isChangesCompiled());
        return toReturn;
    }
    /**
     * Records why a degraded analysis fell back to {@link #diffOnly}, in the build-failure detail every degraded row
     * already persists. A diff-only submission carries no project metrics, so blocks are priced on raw line counts
     * instead of the project's own distribution, and with a zero baseline the global cap cannot bind either: a
     * materially different scoring regime from a source-only degraded run, which both build tools must record alike.
     */
    public String diffOnlyFallbackDetail(String detail, IOException err) {
        String note = String.format("%s (%s) — scored diff-only: no project metrics, so driver scores are raw line counts and the global cap does not bind",
                DIFF_ONLY_FALLBACK_MARKER,
                ExceptionUtils.getRootCauseMessage(err));
        if (StringUtils.isBlank(detail)) {
            return note;
        }
        return detail + StringUtils.repeat(CharUtils.LF, 2) + note;
    }
    /**
     * an excluded commit, submitted as an exclusion rather than scored. Deliberately does not call {@link #finish}:
     * nothing scores this submission.
     */
    public void excluded(SubmissionContext ctx) {
        new FileAnalysisPopulator().accept(ctx);
    }
    /** Scoring runs server-side, so the effective config travels with the submission. */
    private void finish(SubmissionContext ctx) {
        ctx.getSubmissionModel().setScoringConfig(ScoringConfigs.map(ctx.getArgs()));
    }
}
