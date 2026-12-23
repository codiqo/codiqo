package io.codiqo.api.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestRunsTest {
    @TempDir
    Path tempDir;

    @Test
    void sumsEverySuiteAndNamesTheSkippedTests() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("surefire-reports"));
        Files.writeString(reports.resolve("TEST-a.ATest.xml"), """
                <testsuite name="a.ATest" tests="3" failures="1" errors="0" skipped="1" time="1.5">
                  <testcase classname="a.ATest" name="passes" time="0.5"/>
                  <testcase classname="a.ATest" name="fails" time="1.0"><failure message="no"/></testcase>
                  <testcase classname="a.ATest" name="disabled" time="0"><skipped/></testcase>
                </testsuite>""", StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("TEST-b.BTest.xml"), """
                <testsuite name="b.BTest" tests="2" failures="0" errors="1" skipped="0" time="1,000.25">
                  <testcase classname="b.BTest" name="one" time="0.25"/>
                  <testcase classname="b.BTest" name="two" time="1000"><error message="boom"/></testcase>
                </testsuite>""", StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("not-a-report.xml"), "<testsuite tests=\"99\"/>", StandardCharsets.UTF_8);

        TestRun run = TestRuns.read(List.of(reports.toFile(), tempDir.resolve("missing").toFile()), new NoopLog());

        assertEquals(5, run.getTests());
        assertEquals(1, run.getFailures());
        assertEquals(1, run.getErrors());
        assertEquals(1, run.getSkipped());
        assertEquals(Duration.ofMillis(1001750), run.getTestTime(), "an older surefire's grouped thousands are read as one number");
        assertEquals(List.of("a.ATest#disabled"), run.getSkippedTests());
    }
    /**
     * A failure's output is its text, or its message when it has none. A test that passed on a rerun did not fail, and a
     * class whose set-up failed is named by itself.
     */
    @Test
    void namesTheFailedTestsWithTheirOutput() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-a.ATest.xml"), """
                <testsuite name="a.ATest" tests="5" failures="2" errors="2" skipped="0" time="1">
                  <testcase classname="a.ATest" name="traced"><failure message="no" type="E"><![CDATA[E: no
                	at a.ATest.traced(ATest.java:9)]]></failure><system-out>printed</system-out></testcase>
                  <testcase classname="a.ATest" name="silent"><failure message="expected 1"/></testcase>
                  <testcase classname="a.ATest" name="twice"><error message="first"/><error message="second"/></testcase>
                  <testcase classname="a.ATest" name=""><error message="set-up"/></testcase>
                  <testcase classname="a.ATest" name="flaky"><flakyFailure message="once">once</flakyFailure></testcase>
                </testsuite>""", StandardCharsets.UTF_8);

        assertEquals(List.of(
                new FailedTest("a.ATest#traced", "E: no\n\tat a.ATest.traced(ATest.java:9)"),
                new FailedTest("a.ATest#silent", "expected 1"),
                new FailedTest("a.ATest#twice", "first"),
                new FailedTest("a.ATest", "set-up")), TestRuns.read(List.of(reports.toFile()), new NoopLog()).getFailedTests());
    }
    /** wherever the root cause starts and however long its message is, the line that names it is kept */
    @Test
    void aRootCauseIsKeptWhereverItStarts() throws IOException {
        String frames = "\n at x".repeat(TestRuns.MAX_FAILURE_OUTPUT);
        for (int before = 0; before <= TestRuns.MAX_FAILURE_OUTPUT + 100; before += 20) {
            String output = outputOf("E: " + "x".repeat(before) + "\nCaused by: ROOT" + frames);
            assertEquals(TestRuns.MAX_FAILURE_OUTPUT, output.length());
            assertEquals(1, StringUtils.countMatches(output, "Caused by: ROOT"), "a root cause " + before + " characters in");
        }

        String wide = "\n" + "m".repeat(290);
        String output = outputOf("E: first" + frames + "\nCaused by: ROOT" + wide + wide + wide + wide + frames);
        assertTrue(output.contains("Caused by: ROOT\nmmm"), output);
        assertEquals(TestRuns.MAX_FAILURE_OUTPUT, output.length());
    }
    /** the JVM indents the causes of a suppressed exception, and prints one the root cause suppressed below the root cause */
    @Test
    void aSuppressedExceptionsCauseTakesNoRoomFromTheRootCause() throws IOException {
        String frames = "\n\tat x".repeat(40);
        String suppressed = "\n\tSuppressed: java.io.IOException: closing\n\t\tat y\n\tCaused by: SUPPRESSED " + "x".repeat(TestRuns.MAX_FAILURE_OUTPUT);

        String output = outputOf("E: first" + frames.repeat(10) + "\nCaused by: ROOT" + frames + suppressed);
        assertTrue(output.contains("\nCaused by: ROOT\n"), output);
        assertFalse(output.contains("SUPPRESSED"), output);

        String alone = outputOf("E: first" + frames.repeat(10) + suppressed);
        assertTrue(alone.contains("Caused by: SUPPRESSED"), "with no cause of its own, the suppressed exception's is the only one: " + alone);
    }
    /** a failure that dumps megabytes is held in memory only by its start and its end, where its root cause is */
    @Test
    void aHugeFailureIsHeldByItsStartAndItsEnd() throws IOException {
        StringBuilder held = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            TestRuns.append(held, (i == 0 ? "E: first" : StringUtils.EMPTY) + "x".repeat(TestRuns.MAX_FAILURE_TAIL));
            assertTrue(held.length() <= 2 * TestRuns.MAX_FAILURE_TAIL, "held " + held.length());
        }

        StringBuilder caused = new StringBuilder();
        TestRuns.append(caused, "E: first" + "\n at x".repeat(TestRuns.MAX_FAILURE_OUTPUT) + "\nCaused by: middle\n at x\nCaused by: ROOT expected: <");
        for (int i = 0; i < 10; i++) {
            TestRuns.append(caused, "x".repeat(TestRuns.MAX_FAILURE_TAIL));
        }
        TestRuns.append(caused, "\n\tSuppressed: E\n\tCaused by: SUPPRESSED\n\t\tat y");
        String root = outputOf(caused.toString().replace("<", "&lt;"));
        assertTrue(root.contains("\nCaused by: ROOT expected: <x"), root);
        assertFalse(root.contains("SUPPRESSED"), root);

        String huge = "x".repeat(2 * TestRuns.MAX_FAILURE_TAIL);
        for (int before = 0; before <= TestRuns.MAX_FAILURE_OUTPUT + 100; before += 5) {
            String wherever = outputOf("E: " + "x".repeat(before) + "\nCaused by: ROOT expected: " + huge);
            assertEquals(TestRuns.MAX_FAILURE_OUTPUT, wherever.length());
            assertTrue(wherever.contains("Caused by: ROOT expected: x"), "a root cause " + before + " characters in");
        }

        String nested = outputOf("E: first" + "\n at x".repeat(TestRuns.MAX_FAILURE_OUTPUT) + "\n\tSuppressed: E\n\tCaused by: SUPPRESSED\n\t\tat y\n" + huge);
        assertTrue(nested.contains("\tCaused by: SUPPRESSED"), nested);

        String output = outputOf("E: first" + "\n at x".repeat(TestRuns.MAX_FAILURE_TAIL) + "\nCaused by: ROOT");
        assertEquals(TestRuns.MAX_FAILURE_OUTPUT, output.length());
        assertTrue(output.startsWith("E: first\n at x") && output.endsWith("\nCaused by: ROOT"), output);
    }
    /**
     * Gradle's suite totals count every attempt of a retried test, also in a report that merges them (Gradle 9.9.4 with
     * test-retry 1.6.2 wrote this shape), while its test cases say which tests failed in the end.
     */
    @Test
    void aRetriedTestFailsOnceAndOnlyWhenItsLastAttemptDid() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-a.ATest.xml"), """
                <testsuite name="a.ATest" tests="5" failures="4" errors="0" skipped="0" time="1">
                  <testcase classname="a.ATest" name="broken()"><failure message="always"/><rerunFailure message="always"/><rerunFailure message="always"/></testcase>
                  <testcase classname="a.ATest" name="flaky()"><flakyFailure message="once"/></testcase>
                </testsuite>""", StandardCharsets.UTF_8);

        TestRun run = TestRuns.read(List.of(reports.toFile()), new NoopLog());
        assertEquals(List.of("a.ATest#broken()"), run.getFailedTests().stream().map(FailedTest::getName).toList());
        assertEquals(1, run.getFailedCases());
    }
    private String outputOf(String trace) throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-a.ATest.xml"),
                "<testsuite tests=\"1\" failures=\"0\" errors=\"1\" skipped=\"0\" time=\"1\"><testcase classname=\"a.ATest\" name=\"t\"><error>" + trace + "</error></testcase></testsuite>",
                StandardCharsets.UTF_8);
        return TestRuns.read(List.of(reports.toFile()), new NoopLog()).getFailedTests().getFirst().getOutput();
    }
    /** a parameterised test's cases can share a name, and so can the tests two modules report */
    @Test
    void failedTestsOfOneNameAreEachNamed() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-a.ATest.xml"), """
                <testsuite name="a.ATest" tests="2" failures="2" errors="0" skipped="0" time="1">
                  <testcase classname="a.ATest" name="same"><failure message="1"/></testcase>
                  <testcase classname="a.ATest" name="same"><failure message="2"/></testcase>
                </testsuite>""", StandardCharsets.UTF_8);
        Path other = Files.createDirectories(tempDir.resolve("other"));
        Files.writeString(other.resolve("TEST-a.ATest.xml"),
                "<testsuite tests=\"1\" failures=\"1\" errors=\"0\" skipped=\"0\" time=\"1\"><testcase classname=\"a.ATest\" name=\"same\"><failure message=\"3\"/></testcase></testsuite>",
                StandardCharsets.UTF_8);

        assertEquals(List.of("1", "2", "3"),
                TestRuns.read(List.of(reports.toFile(), other.toFile()), new NoopLog()).getFailedTests().stream().map(FailedTest::getOutput).toList());
    }
    /** the root cause's own line outlives the cut, however many of the runner's frames follow it */
    @Test
    void aCutStackTraceKeepsItsRootCause() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        String frames = "\n at x".repeat(TestRuns.MAX_FAILURE_OUTPUT);
        Files.writeString(reports.resolve("TEST-a.ATest.xml"), "<testsuite tests=\"1\" failures=\"0\" errors=\"1\" skipped=\"0\" time=\"1\"><testcase classname=\"a.ATest\" name=\"t\"><error>"
                + "E: first" + frames + "\nCaused by: middle" + frames + "\nCaused by: root\n at thrower" + frames + "</error></testcase></testsuite>", StandardCharsets.UTF_8);

        String output = TestRuns.read(List.of(reports.toFile()), new NoopLog()).getFailedTests().getFirst().getOutput();
        assertEquals(TestRuns.MAX_FAILURE_OUTPUT, output.length());
        assertTrue(output.startsWith("E: first") && output.contains("\nCaused by: middle\n"), output);
        assertTrue(output.endsWith("\nCaused by: root\n at thrower\n at x\n at x"), output);
    }
    /** a stack trace is cut in its middle, since its root cause is at its end */
    @Test
    void boundsTheFailedTestsAndTheirOutput() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        String trace = "E: first" + "\n at x".repeat(TestRuns.MAX_FAILURE_OUTPUT) + "\nCaused by: root";
        StringBuilder cases = new StringBuilder();
        for (int i = 0; i <= TestRuns.MAX_FAILED_TESTS; i++) {
            cases.append("<testcase classname=\"a.ATest\" name=\"t").append(i).append("\"><error>").append(trace).append("</error></testcase>");
        }
        Files.writeString(reports.resolve("TEST-a.ATest.xml"), "<testsuite tests=\"31\" failures=\"0\" errors=\"31\" skipped=\"0\" time=\"1\">" + cases + "</testsuite>", StandardCharsets.UTF_8);

        TestRun run = TestRuns.read(List.of(reports.toFile()), new NoopLog());

        assertEquals(TestRuns.MAX_FAILED_TESTS, run.getFailedTests().size());
        assertEquals(TestRuns.MAX_FAILED_TESTS + 1, run.getFailedCases());
        String output = run.getFailedTests().getFirst().getOutput();
        assertEquals(TestRuns.MAX_FAILURE_OUTPUT, output.length());
        assertTrue(output.startsWith("E: first") && output.endsWith("Caused by: root"), output);
    }
    /** a runner that wraps its suites in testsuites counts each suite once, not again through the wrapper */
    @Test
    void countsNestedSuitesOnce() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-all.xml"), """
                <testsuites>
                  <testsuite name="outer" tests="4" failures="0" errors="0" skipped="0" time="2">
                    <testsuite name="inner" tests="4" failures="0" errors="0" skipped="0" time="2"/>
                  </testsuite>
                </testsuites>""", StandardCharsets.UTF_8);

        assertEquals(4, TestRuns.read(List.of(reports.toFile()), new NoopLog()).getTests());
    }
    /** a report truncated by a killed test JVM is left out; the whole ones still count */
    @Test
    void leavesOutAReportThatCannotBeRead() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-whole.xml"), "<testsuite tests=\"2\" failures=\"0\" errors=\"0\" skipped=\"0\" time=\"1\"/>", StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("TEST-cut.xml"), "<testsuite tests=\"7\" failures=\"0\" errors", StandardCharsets.UTF_8);

        assertEquals(2, TestRuns.read(List.of(reports.toFile()), new NoopLog()).getTests());
    }
    /** reports are output of the analysed project's build, so an external entity is never resolved */
    @Test
    void resolvesNoExternalEntity() throws IOException {
        File secret = Files.writeString(tempDir.resolve("secret.txt"), "s3cret", StandardCharsets.UTF_8).toFile();
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-xxe.xml"), """
                <?xml version="1.0"?>
                <!DOCTYPE t [<!ENTITY x SYSTEM "%s">]>
                <testsuite tests="1" failures="0" errors="0" skipped="1" time="0">
                  <testcase classname="&x;" name="n"><skipped/></testcase>
                </testsuite>""".formatted(secret.toURI()), StandardCharsets.UTF_8);

        TestRun run = TestRuns.read(List.of(reports.toFile()), new NoopLog());

        assertTrue(run.getSkippedTests().stream().noneMatch(test -> test.contains("s3cret")), run.getSkippedTests().toString());
    }
    /** a report cut after its suite's start tag has already been counted when the read fails, and must not count */
    @Test
    void leavesOutTheCountsOfAReportCutAfterItsSuiteStarted() throws IOException {
        Path reports = Files.createDirectories(tempDir.resolve("reports"));
        Files.writeString(reports.resolve("TEST-whole.xml"), "<testsuite tests=\"10\" failures=\"0\" errors=\"0\" skipped=\"0\" time=\"1\"/>", StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("TEST-killed.xml"), """
                <testsuite tests="30" failures="30" errors="0" skipped="1" time="1">
                  <testcase classname="a.ATest" name="disabled"><skipped/></testcase>
                  <testcase classname="a.ATest" name="cut""", StandardCharsets.UTF_8);

        TestRun run = TestRuns.read(List.of(reports.toFile()), new NoopLog());

        assertEquals(10, run.getTests());
        assertEquals(0, run.getFailures());
        assertEquals(List.of(), run.getSkippedTests());
    }
    @Test
    void mostTestsFailingHoldsTheScore() {
        TestRun run = TestRun.builder().tests(40).failures(25).errors(5).skipped(0).testTime(Duration.ZERO).build();

        Optional<String> reason = TestRuns.heldReason(run, 0.75, 20);
        assertTrue(reason.isPresent());
        assertTrue(reason.get().contains("30 of 40"), reason.get());
    }
    /** a project whose tests need a database or Docker the CI lacks turns the check off with a share of 1 or more */
    @Test
    void aShareOfOneOrMoreTurnsTheCheckOff() {
        TestRun allFailed = TestRun.builder().tests(40).failures(40).errors(0).skipped(0).testTime(Duration.ZERO).build();

        assertEquals(Optional.empty(), TestRuns.heldReason(allFailed, 1.0, 20));
        assertTrue(TestRuns.heldReason(allFailed, 0.99, 20).isPresent());
    }
    @Test
    void aFewFailuresOrTooFewTestsAreHealthy() {
        TestRun someFailed = TestRun.builder().tests(40).failures(10).errors(0).skipped(0).testTime(Duration.ZERO).build();
        TestRun tooFew = TestRun.builder().tests(10).failures(10).errors(0).skipped(0).testTime(Duration.ZERO).build();
        TestRun mostlySkipped = TestRun.builder().tests(100).failures(15).errors(0).skipped(90).testTime(Duration.ZERO).build();

        assertEquals(Optional.empty(), TestRuns.heldReason(someFailed, 0.75, 20));
        assertEquals(Optional.empty(), TestRuns.heldReason(tooFew, 0.75, 20), "ten tests prove nothing about the environment");
        assertEquals(Optional.empty(), TestRuns.heldReason(mostlySkipped, 0.75, 20), "the share is of executed tests, and only ten executed");
    }
}
