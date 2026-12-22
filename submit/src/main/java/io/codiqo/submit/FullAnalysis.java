package io.codiqo.submit;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.apache.commons.lang3.function.FailableSupplier;
import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.collect.Lists;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.client.model.TestRunModel;
import io.codiqo.core.JGitDeltaAnalyzer;
import io.codiqo.submit.CommitExclusions.Exclusion;
import io.codiqo.submit.outcome.AnalysedProject;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.ToString;
import lombok.Value;

/**
 * The analysis of a commit's code once its build passed, or of the uncommitted changes, from loading the language
 * servers to the submission it writes. It ends in that submission, or in an exclusion found in the commit's diff, which
 * the caller records. A commit's run ({@link io.codiqo.submit.outcome.CommitRun}) and an uncommitted run
 * ({@link io.codiqo.submit.outcome.UncommittedRun}) both run it, so the code is analysed by the same steps whichever of
 * them asked; what differs between them is handed in.
 */
@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public final class FullAnalysis {
    private final RunArgs args;
    private final ModuleSet modules;
    private final LanguageProcessors languages;
    private final LogFactory logFactory;
    private final AnalysedProject project;
    private final Consumer<SubmissionContext> projectModel;
    private final Consumer<SubmissionContext> summary;
    private final Consumer<SubmissionContext> output;

    /**
     * Readies the work tree for the language servers while they load, and gives it back when closed: a commit's run sets
     * aside, in its clone, what the import cannot read. Nothing is readied by default.
     */
    @Builder.Default
    private final FailableSupplier<AutoCloseable, Exception> importable = () -> () -> { };

    /**
     * A branch the analysed commit is on although no branch references it, added to the branches git found right after
     * the delta. The uncommitted changes' commit object is referenced by nothing, so git finds no branch for it, while the
     * changes are on the branch checked out.
     */
    @Builder.Default
    private final Optional<String> checkedOutBranch = Optional.empty();

    @Builder.Default
    private final Consumer<Step> afterStep = _ -> { };

    @Builder.Default
    private final Optional<TestRunModel> testRun = Optional.empty();

    /** the compiler findings of the runs of the commit's build that passed; the uncommitted changes are built by no run */
    @Builder.Default
    private final List<CompilerFinding> compilerFindings = Lists.newArrayList();

    public Result run() throws Exception {
        try (AutoCloseable _ = importable.get()) {
            languages.load(modules);
        }
        afterStep.accept(Step.LOADED);

        CommitAnalysis analysis = new JGitDeltaAnalyzer(logFactory, args, modules).analyze();
        checkedOutBranch.ifPresent(analysis.getBranches()::add);

        Optional<Exclusion> excluded = CommitExclusions.afterDelta(analysis, languages.extensions());
        if (excluded.isPresent()) {
            return new Excluded(analysis, excluded.get());
        }

        IndexingSummary index = languages.index(modules, analysis);
        afterStep.accept(Step.INDEXED);
        languages.identifyAffectedSymbols(index, analysis);
        afterStep.accept(Step.IDENTIFIED);
        languages.collectAndCapture(index, analysis);
        afterStep.accept(Step.CAPTURED);

        SubmissionContext ctx = SubmissionContext.create(
                args,
                modules,
                index,
                analysis,
                args.getGit().getWorkTree().toPath().normalize(),
                logFactory,
                project.getCode(),
                project.getName(),
                project.getClientInfo(),
                compilerFindings);
        projectModel.accept(ctx);
        SubmissionAssembly.full(ctx, summary);
        testRun.ifPresent(ctx.getSubmissionModel()::setTestRun);
        output.accept(ctx);
        return new Analysed(ctx);
    }

    /**
     * The steps a caller is told of as each ends. A commit's run and an uncommitted run log the process's memory
     * after different ones of them, each under its own checkpoint names.
     */
    public enum Step {
        LOADED,
        INDEXED,
        IDENTIFIED,
        CAPTURED
    }

    /** how a full analysis ended: the submission it wrote, or the exclusion its commit's diff called for */
    public sealed interface Result permits Analysed, Excluded {
    }

    /** the assembled submission, written to the output and not yet sent */
    @Value
    public static final class Analysed implements Result {
        @ToString.Exclude
        SubmissionContext context;
    }

    /** the exclusion, with the commit's delta, so the caller records the excluded commit's per-file changes */
    public static final class Excluded extends ImmutablePair<CommitAnalysis, Exclusion> implements Result {
        private static final long serialVersionUID = 1L;

        public Excluded(CommitAnalysis analysis, Exclusion exclusion) {
            super(analysis, exclusion);
        }
        public CommitAnalysis getAnalysis() {
            return getLeft();
        }
        public Exclusion getExclusion() {
            return getRight();
        }
    }
}
