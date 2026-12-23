package io.codiqo.api.testing;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import com.google.common.collect.Lists;

import lombok.Builder;
import lombok.Value;

/**
 * The commit's test run in the analysis build, summed over every JUnit XML report the build tool wrote. A report is
 * written by any JUnit-reporting runner, so the same reading serves Maven's surefire and failsafe and Gradle's test task.
 */
@Value
@Builder(toBuilder = true)
public class TestRun {
    int tests;
    int failures;
    int errors;
    int skipped;
    /**
     * the test cases that failed or errored. The failures and errors above are the suites' own totals, in which Gradle
     * counts every attempt of a retried test, one that passed in the end included
     */
    int failedCases;
    /** the sum of the suites' own times, which leaves out JVM start-up and the build's other work */
    Duration testTime;
    /** the skipped tests as class#method, in report order, at most {@link TestRuns#MAX_SKIPPED_TESTS} */
    @Builder.Default
    List<String> skippedTests = Lists.newArrayList();
    /** the tests that failed or errored, in report order, at most {@link TestRuns#MAX_FAILED_TESTS} */
    @Builder.Default
    List<FailedTest> failedTests = Lists.newArrayList();
    /** why the counts and coverage cover only part of the tests: a test JVM ended before its tests finished ({@link TestRecords}) */
    @Builder.Default
    Optional<String> cutOff = Optional.empty();

    /** the share of executed tests that failed or errored; 0 when nothing executed */
    public double failedShare() {
        int executed = tests - skipped;
        return executed > 0 ? (double) (failures + errors) / executed : 0.0;
    }
}
