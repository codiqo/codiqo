package io.codiqo.llm.review;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.testing.FailedTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** The failed tests turn's answer ({@link AnswerTool#TESTS}): one cause per failed test it was listed, by the test's id. */
public class TestFailuresAnswerKind implements AnswerKind<TestFailures> {
    private static final String FAILURES = "failures";

    private final Map<String, FailedTest> listed;

    public TestFailuresAnswerKind(Collection<FailedTest> failed) {
        this.listed = listed(failed);
    }
    @Override
    public AnswerTool getTool() {
        return AnswerTool.TESTS;
    }
    /**
     * One entry per listed test, as the prompt asks. Refused: no list, a null entry, a cause that is not one of the
     * three (read as null, since unknown enum values are read leniently), an id that was never listed or is judged
     * twice, and a listed test left out.
     */
    @Override
    public TestFailures read(JsonNode arguments) {
        AnswerKinds.requireList(arguments, FAILURES);
        TestFailures toReturn = AnswerKinds.read(arguments, TestFailures.class);

        List<String> problems = Lists.newArrayList();
        Set<String> unjudged = Sets.newLinkedHashSet(listed.keySet());
        for (int i = 0; i < toReturn.getFailures().size(); i++) {
            TestFailures.TestFailure failure = toReturn.getFailures().get(i);
            String entry = AnswerKinds.entry(FAILURES, i);
            if (Objects.isNull(failure)) {
                problems.add(entry + ": null; every entry is an object");
            } else if (unjudged.remove(failure.getId())) {
                failure.setTest(listed.get(failure.getId()).getName());
                if (Objects.isNull(failure.getCause())) {
                    problems.add(entry + ".cause: " + failure.getId() + " has no known cause");
                }
            } else {
                problems.add(entry + ".id: " + failure.getId() + " is not a listed id, or is judged twice");
            }
        }
        for (String id : unjudged) {
            problems.add(FAILURES + ": " + id + " has no entry");
        }
        AnswerKinds.refuseProblems(problems);
        return toReturn;
    }
    /** the failed tests under the ids the prompt lists them by and the answer names them by, {@code T1} first */
    public static Map<String, FailedTest> listed(Collection<FailedTest> failed) {
        Map<String, FailedTest> toReturn = Maps.newLinkedHashMap();
        for (FailedTest test : failed) {
            toReturn.put("T" + (toReturn.size() + 1), test);
        }
        return toReturn;
    }
    public static ObjectNode schema() {
        ObjectNode failure = AnswerKinds.object();
        ObjectNode failureProperties = failure.putObject("properties");
        failureProperties.set("id", AnswerKinds.string());
        failureProperties.set("cause", AnswerKinds.lowercaseEnumOf(TestFailures.Cause.values()));
        failureProperties.set("reason", AnswerKinds.string());
        AnswerKinds.required(failure, "id", "cause", "reason");

        ObjectNode toReturn = AnswerKinds.object();
        toReturn.putObject("properties").set(FAILURES, AnswerKinds.arrayOf(failure));
        AnswerKinds.required(toReturn, FAILURES);
        return toReturn;
    }
}
