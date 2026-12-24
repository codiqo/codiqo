package io.codiqo.api.testing;

import org.apache.commons.lang3.tuple.ImmutablePair;

/** A test that failed or errored, as its JUnit report has it: its name as class#method and what the runner recorded of the failure. */
public final class FailedTest extends ImmutablePair<String, String> {
    private static final long serialVersionUID = 1L;

    public FailedTest(String name, String output) {
        super(name, output);
    }
    public String getName() {
        return getLeft();
    }
    /** the exception with its stack trace, or the failure's message when the report has no more, cut to {@link TestRuns#MAX_FAILURE_OUTPUT} */
    public String getOutput() {
        return getRight();
    }
}
