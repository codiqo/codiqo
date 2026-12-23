package io.codiqo.llm.review;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Lists;

import lombok.Data;
import lombok.NoArgsConstructor;

/** The failed tests turn's answer: for each failed test it was listed, whether the commit made it fail. */
@Data
@NoArgsConstructor
public class TestFailures {
    private List<TestFailure> failures = Lists.newArrayList();

    @JsonIgnore
    private SessionUsage usage;

    @Data
    @NoArgsConstructor
    public static class TestFailure {
        private String id;
        private Cause cause;
        private String reason;

        /** the test the id stands for, as class#method; {@link TestFailuresAnswerKind} fills it in, it is never part of the answer */
        @JsonIgnore
        private String test;
    }

    public enum Cause {
        COMMIT,
        OTHER,
        UNCLEAR
    }
}
