package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;

import io.codiqo.api.testing.FailedTest;
import io.codiqo.api.testing.TestRun;
import io.codiqo.api.testing.TestRuns;

class JestResultsTest {
    @TempDir
    private Path directory;

    @Test
    void everyPackagesTestsAreCountedAndNamedByTheirFile() throws Exception {
        TestRun run = read("""
                {"testResults":[{"name":"/clone/app/a.test.ts","status":"failed","startTime":1000,"endTime":1500.4,"assertionResults":[
                  {"fullName":"cart adds","status":"passed"},
                  {"fullName":"cart removes","status":"failed","failureMessages":["expected 1","\\n    at a.test.ts:4"]},
                  {"fullName":"cart sorts","status":"pending"},
                  {"fullName":"cart filters","status":"todo"}]}]}
                """, """
                {"testResults":[{"name":"/clone/ui/b.test.ts","status":"passed","startTime":2000,"endTime":2250,"assertionResults":[
                  {"fullName":"renders","status":"passed"}]}]}
                """);

        assertEquals(TestRun.builder().tests(5).failures(1).errors(0).skipped(2).failedCases(1).testTime(Duration.ofMillis(750))
                .skippedTests(List.of("app/a.test.ts#cart sorts", "app/a.test.ts#cart filters"))
                .failedTests(List.of(new FailedTest("app/a.test.ts#cart removes", "expected 1\n    at a.test.ts:4")))
                .build(), run);
    }
    @Test
    void aFileThatDoesNotLoadIsAnErrorAndNotAFileWithoutTests() throws Exception {
        TestRun run = read("{\"testResults\":[{\"name\":\"/clone/app/a.test.ts\",\"status\":\"failed\",\"message\":\"no such import\",\"assertionResults\":[]}]}");

        assertEquals(1, run.getTests());
        assertEquals(1, run.getErrors());
        assertEquals(0, run.getFailures());
        assertEquals(List.of(new FailedTest("app/a.test.ts#outside its tests", "no such import")), run.getFailedTests());
    }
    @Test
    void aSetUpThatFailsIsAnErrorBesideTheTestsItSkipped() throws Exception {
        TestRun run = read("""
                {"testResults":[{"name":"/clone/app/a.test.ts","status":"failed","message":"no server","assertionResults":[
                  {"fullName":"starts","status":"skipped"}]}]}
                """);

        assertEquals(1, run.getErrors());
        assertEquals(1, run.getSkipped());
        assertEquals(List.of(new FailedTest("app/a.test.ts#outside its tests", "no server")), run.getFailedTests());
    }
    @Test
    void aTestOfAnOldJestGoesByItsTitle() throws Exception {
        TestRun run = read("""
                {"testResults":[{"name":"/clone/a.test.js","status":"failed","assertionResults":[
                  {"title":"adds","status":"passed","failureMessages":null},
                  {"title":"removes","status":"failed","failureMessages":["expected 1"]}]}]}
                """);

        assertEquals(2, run.getTests());
        assertEquals(List.of(new FailedTest("a.test.js#removes", "expected 1")), run.getFailedTests());
    }
    /** a NUL would be refused by the server's database, and the review reads the output */
    @Test
    void coloursAndControlCharactersAreLeftOutAndANameIsOneLine() throws Exception {
        String escape = Character.toString(Character.codePointOf("ESCAPE"));
        String title = "opens" + CharUtils.NUL + "\n    and closes";
        String message = escape + "[31mexpected" + escape + "[39m\n1";

        TestRun run = read("""
                {"testResults":[{"name":"/clone/a.test.ts","status":"failed","assertionResults":[
                  {"fullName":"%s","status":"failed","failureMessages":["%s"]}]}]}
                """.formatted(StringEscapeUtils.escapeJson(title), StringEscapeUtils.escapeJson(message)));

        assertEquals(List.of(new FailedTest("a.test.ts#opens and closes", "expected\n1")), run.getFailedTests());
    }
    @Test
    void aLongFailureIsCutLikeAnyBuilds() throws Exception {
        TestRun run = read("{\"testResults\":[{\"name\":\"/clone/a.test.ts\",\"status\":\"failed\",\"message\":\"" + StringUtils.repeat('x', 10_000) + "\",\"assertionResults\":[]}]}");

        assertEquals(TestRuns.MAX_FAILURE_OUTPUT, run.getFailedTests().iterator().next().getOutput().length());
    }
    private TestRun read(String... results) throws IOException {
        List<File> reports = Lists.newArrayList();
        for (String result : results) {
            reports.add(Files.writeString(directory.resolve("results-" + reports.size() + ".json"), result).toFile());
        }
        return JestResults.read(new File("/clone"), reports);
    }
}
