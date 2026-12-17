package io.codiqo.submit.outcome;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.testing.TestRun;
import io.codiqo.client.model.AnalysisExcludeCategory;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Value;

/**
 * How one step of a commit's build ended. A failure is the author's, the environment's (a dependency that could not be
 * resolved, a plugin download that failed) or a timeout; a failure on Codiqo's side, a compiler crash or a module whose
 * tests ran without the coverage agent, is no verdict on the commit: the build throws it, and the run halts.
 */
public sealed interface BuildVerdict permits BuildVerdict.Passed, BuildVerdict.Failed {
    static BuildVerdict passed(Optional<Duration> took) {
        return passed(took, List.of());
    }
    static BuildVerdict passed(Optional<Duration> took, List<CompilerFinding> compilerFindings) {
        return new Passed(Optional.empty(), took, compilerFindings);
    }
    static BuildVerdict tested(TestRun testRun, Optional<Duration> took) {
        return tested(testRun, took, List.of());
    }
    static BuildVerdict tested(TestRun testRun, Optional<Duration> took, List<CompilerFinding> compilerFindings) {
        return new Passed(Optional.of(testRun), took, compilerFindings);
    }

    /**
     * The test run the step produced, read only when the run measures coverage, how long the step's build ran when the
     * build tool timed it (Gradle built the commit before the analysis started, so it times nothing), and the compiler
     * findings (Error Prone) the step's build printed. The Maven fork turns Error Prone's errors into warnings so a check
     * failing does not exclude a commit that compiles; these are those warnings, triaged like PMD and SpotBugs. Gradle
     * reads no Error Prone warnings, so its steps carry none.
     */
    final class Passed extends ImmutableTriple<Optional<TestRun>, Optional<Duration>, List<CompilerFinding>> implements BuildVerdict {
        private static final long serialVersionUID = 1L;

        private Passed(Optional<TestRun> testRun, Optional<Duration> took, List<CompilerFinding> compilerFindings) {
            super(testRun, took, compilerFindings);
        }
        public Optional<TestRun> getTestRun() {
            return getLeft();
        }
        public Optional<Duration> getTook() {
            return getMiddle();
        }
        public List<CompilerFinding> getCompilerFindings() {
            return getRight();
        }
    }

    /**
     * The reason, category, detail and compile failure are what the commit's exclusion, or its degraded submission,
     * records. The compile failure is the commit's own build attempt's, with no errors when the build tool could not read
     * them all ({@link CompileFailures}). The detail is absent when the build tool had none to give.
     */
    @Value
    @Builder
    @AllArgsConstructor
    final class Failed implements BuildVerdict {
        String reason;
        AnalysisExcludeCategory category;
        String detail;
        boolean timedOut;

        @Builder.Default
        CompileFailure compileFailure = CompileFailure.none();

        /**
         * A build the author broke, which a review scores as a degraded commit. An unresolvable dependency or a build
         * that ran out of time is the environment's, and scoring it would alert on a failure nobody made.
         */
        public boolean isAuthors() {
            return BooleanUtils.and(new boolean[] { AnalysisExcludeCategory.BUILD_FAILURE == category, BooleanUtils.negate(timedOut) });
        }
    }
}
