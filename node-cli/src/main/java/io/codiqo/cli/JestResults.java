package io.codiqo.cli;

import java.io.File;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import com.google.common.collect.Lists;

import io.codiqo.api.testing.FailedTest;
import io.codiqo.api.testing.TestRun;
import io.codiqo.api.testing.TestRuns;
import lombok.experimental.UtilityClass;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the JSON results of Jest, which Vitest writes in the same shape, into the commit's {@link TestRun}. */
@UtilityClass
public class JestResults {
    /**
     * The colours an assertion's difference is printed with, and every other control character but a tab and a line
     * break. A test's title can hold any of them, and the server stores names in a database whose text has no NUL.
     */
    private static final Pattern UNPRINTABLE = Pattern.compile("\\x1B\\[[;\\d]*m|[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]");

    public TestRun read(File workTree, Collection<File> reports) {
        List<JsonNode> files = reports.stream().flatMap(report -> JsonMapper.shared().readTree(report).path("testResults").valueStream()).toList();
        List<FailedTest> failed = Lists.newArrayList();
        List<String> skipped = Lists.newArrayList();
        int passed = 0;
        int errors = 0;
        for (JsonNode file : files) {
            String path = Strings.CS.removeStart(file.path("name").asString(), workTree.getPath() + File.separator);
            JsonNode tests = file.path("assertionResults");
            /**
             * A file fails without a failed test when it does not load, and in Vitest when a step around its tests does:
             * the tests of a failed beforeAll are reported as skipped. Without an error of its own it would pass for healthy.
             */
            boolean testFailed = tests.valueStream().anyMatch(test -> "failed".equals(test.path("status").asString()));
            if (BooleanUtils.and(new boolean[] { "failed".equals(file.path("status").asString()), BooleanUtils.negate(testFailed) })) {
                errors++;
                failed.add(new FailedTest(name(path, "outside its tests"), output(file.path("message").asString(StringUtils.EMPTY))));
            }
            for (JsonNode test : tests) {
                String name = name(path, test.path("fullName").asString());
                switch (test.path("status").asString()) {
                    case "passed" -> passed++;
                    case "failed" -> failed.add(new FailedTest(name, output(test.path("failureMessages").valueStream().map(JsonNode::asString).collect(Collectors.joining()))));
                    default -> skipped.add(name);
                }
            }
        }

        double millis = files.stream().mapToDouble(file -> Math.max(0, file.path("endTime").asDouble(0) - file.path("startTime").asDouble(0))).sum();
        return TestRun.builder()
                .tests(passed + failed.size() + skipped.size())
                .failures(failed.size() - errors)
                .errors(errors)
                .skipped(skipped.size())
                .failedCases(failed.size())
                .testTime(Duration.ofMillis(Math.round(millis)))
                .skippedTests(skipped.stream().limit(TestRuns.MAX_SKIPPED_TESTS).toList())
                .failedTests(failed.stream().limit(TestRuns.MAX_FAILED_TESTS).toList())
                .build();
    }
    /** on one line, since the names are listed one to a line and a title may be written over several */
    private static String name(String path, String test) {
        return StringUtils.normalizeSpace(UNPRINTABLE.matcher(path + "#" + test).replaceAll(StringUtils.EMPTY));
    }
    private static String output(String message) {
        return TestRuns.shortened(UNPRINTABLE.matcher(message).replaceAll(StringUtils.EMPTY).strip());
    }
}
