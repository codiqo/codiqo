package io.codiqo.api.testing;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.io.filefilter.IOFileFilter;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.time.DateUtils;
import org.apache.commons.lang3.math.NumberUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;

import io.codiqo.api.logging.Log;
import lombok.experimental.UtilityClass;

/** Reads a build's JUnit XML reports into the commit's {@link TestRun}. */
@UtilityClass
public class TestRuns {
    public static final int MAX_SKIPPED_TESTS = 100;
    /**
     * The failed tests named with their output, for the review to say why they failed. Each is asked about in one prompt
     * and answered on its own, so the hundreds a broken fixture fails, which share one cause, must not all be listed.
     */
    public static final int MAX_FAILED_TESTS = 30;
    /** the characters kept of a failure's output: its start, where the exception is, and its last causes (see {@link #shortened}) */
    public static final int MAX_FAILURE_OUTPUT = 2_000;

    /**
     * The characters of a failure held from its end while its report is read, between one and two times this many, beside
     * its first {@link #MAX_FAILURE_OUTPUT}: room for the deepest stack trace the JVM prints below a root cause, 1,024
     * frames. A test that compares or dumps megabytes writes them all into its failure, which nothing else bounds.
     */
    @VisibleForTesting
    public static final int MAX_FAILURE_TAIL = 256 * 1024;

    private static final String TEST_SUITE = "testsuite";
    private static final String TEST_CASE = "testcase";
    private static final String SKIPPED = "skipped";
    /** what a test that failed holds; a rerun surefire made of it, or a flaky test's failed first run, is another element */
    private static final Set<String> FAILED = Set.of("failure", "error");
    private static final String OUTPUT_CUT = "\n[...]\n";
    private static final String CAUSED_BY = "Caused by:";
    private static final String NESTED_CAUSE = "\t" + CAUSED_BY;
    /** the frames kept below a cause's own line, the innermost, which say where it was thrown */
    private static final int CAUSE_FRAMES = 3;
    /**
     * A report's text arrives as either event: surefire writes a stack trace as CDATA, which Woodstox, on the class path
     * of the Maven plugin, reports as an event of its own, for which {@code isCharacters()} is false.
     */
    private static final Set<Integer> TEXT = Set.of(XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA);
    private static final IOFileFilter JUNIT_REPORTS = FileFilterUtils.and(
            FileFilterUtils.prefixFileFilter("TEST-"),
            FileFilterUtils.suffixFileFilter(FilenameUtils.EXTENSION_SEPARATOR_STR + "xml"));

    /** every report in the directories; a directory that does not exist holds none */
    public TestRun read(Collection<File> reportDirectories, Log log) {
        return read(reportDirectories, List.of(), log);
    }
    /** every report in the report directories, and whether a test JVM ended before its tests finished ({@link TestRecords}) */
    public TestRun read(Collection<File> reportDirectories, Collection<File> recordDirectories, Log log) {
        Totals totals = new Totals();
        for (File dir : reportDirectories) {
            if (dir.isDirectory()) {
                for (File report : FileUtils.listFiles(dir, JUNIT_REPORTS, null)) {
                    read(report, log).ifPresent(totals::merge);
                }
            }
        }
        return TestRun.builder()
                .tests(totals.tests)
                .failures(totals.failures)
                .errors(totals.errors)
                .skipped(totals.skipped)
                .failedCases(totals.failedCases)
                .testTime(Duration.ofMillis(Math.round(totals.seconds * DateUtils.MILLIS_PER_SECOND)))
                .skippedTests(totals.skippedTests)
                .failedTests(totals.failedTests)
                .cutOff(TestRecords.cutOff(recordDirectories, log))
                .build();
    }
    /**
     * The run with the reason the build gave for stopping it before its tests finished (the build's deadline), ahead of
     * what any test JVM's record says, so the held reason says both what cut the run short and where the tests were.
     */
    public TestRun cutShort(TestRun run, String reason) {
        String cutOff = run.getCutOff()
                .map(records -> reason + ". " + records)
                .orElse(reason + ", so the test counts and coverage cover only the tests that completed");
        return run.toBuilder().cutOff(Optional.of(cutOff)).build();
    }
    /**
     * Why the commit's score is held, when most executed tests failed. Such a run cannot tell a commit that broke a
     * shared test fixture from an environment the analysis could not rebuild, so the commit is reviewed and scored as
     * usual and the server holds the score out of every figure until someone accepts it. Holding, not halting: a halt
     * stopped every later commit of the project on one commit's own defect.
     */
    public Optional<String> heldReason(TestRun run, double holdShare, int minTests) {
        int executed = run.getTests() - run.getSkipped();
        /** a share of 1 or more turns the check off: a project whose tests need a database or Docker CI lacks would hold every commit */
        if (BooleanUtils.and(new boolean[] { holdShare < 1.0, executed >= minTests, run.failedShare() >= holdShare })) {
            return Optional.of(String.format(Locale.ROOT,
                    "%d of %d executed tests failed (%.0f%%, the hold threshold is %.0f%%): either the commit broke what most tests share or the analysis could not rebuild their environment",
                    run.getFailures() + run.getErrors(),
                    executed,
                    run.failedShare() * 100,
                    holdShare * 100));
        }
        return Optional.empty();
    }
    /**
     * A report that cannot be read is left out with a warning: one truncated file, from a test JVM killed mid-write,
     * must not fail the analysis of a commit whose other reports are whole. Its counts are kept apart until the whole
     * file has been read: a report cut after its suite's start tag has already given its totals, and a killed JVM's
     * {@code tests="30" failures="30"} merged on its own would halt the project as an unhealthy test run.
     */
    private static Optional<Totals> read(File report, Log log) {
        Totals totals = new Totals();
        try (InputStream in = Files.newInputStream(report.toPath())) {
            XMLStreamReader xml = factory().createXMLStreamReader(in);
            int suiteDepth = 0;
            String testCase = null;
            String failure = null;
            /** a test's second failure, one of its clean-up, is left out */
            boolean failed = false;
            StringBuilder output = new StringBuilder();
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String element = xml.getLocalName();
                    if (TEST_SUITE.equals(element)) {
                        /** only the outermost suite carries the totals; a nested suite repeats a share of them */
                        if (suiteDepth == 0) {
                            totals.add(xml);
                        }
                        suiteDepth++;
                    } else if (TEST_CASE.equals(element)) {
                        testCase = xml.getAttributeValue(null, "classname") + "#" + xml.getAttributeValue(null, "name");
                        failed = false;
                    } else if (SKIPPED.equals(element)) {
                        totals.skipped(testCase);
                    } else if (BooleanUtils.and(new boolean[] { FAILED.contains(element), BooleanUtils.negate(failed) })) {
                        failure = StringUtils.defaultString(xml.getAttributeValue(null, "message"));
                        output.setLength(0);
                    }
                } else if (BooleanUtils.and(new boolean[] { TEXT.contains(event), Objects.nonNull(failure) })) {
                    append(output, text(xml));
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String element = xml.getLocalName();
                    if (TEST_SUITE.equals(element)) {
                        suiteDepth--;
                    } else if (TEST_CASE.equals(element)) {
                        testCase = null;
                    } else if (BooleanUtils.and(new boolean[] { FAILED.contains(element), Objects.nonNull(failure) })) {
                        totals.failed(testCase, StringUtils.defaultIfBlank(output.toString(), failure).strip());
                        failure = null;
                        failed = true;
                    }
                }
            }
            xml.close();
            return Optional.of(totals);
        } catch (IOException | XMLStreamException err) {
            log.warn("test report %s left out of the test run: %s", report, err.getMessage());
            return Optional.empty();
        }
    }
    /**
     * Adds to a failure's output and drops its middle once it has grown past what {@link #shortened} can need of it. The
     * last cause before the tail keeps its start, since a root cause with a message longer than the tail, or with as much
     * suppressed below it, would otherwise be gone before {@link #shortened} looks for it; one that starts in the head
     * moves the cut behind it instead. A suppressed exception's cause, which the JVM indents with a tab, is kept only
     * when no other came before the tail, as {@link #shortened} shows one only in a trace that has no other.
     */
    @VisibleForTesting
    public static void append(StringBuilder output, String text) {
        output.append(text);
        if (output.length() > 2 * MAX_FAILURE_TAIL) {
            int tail = output.length() - MAX_FAILURE_TAIL;
            int cause = output.lastIndexOf(StringUtils.LF + CAUSED_BY, tail);
            if (cause < 0) {
                cause = output.lastIndexOf(NESTED_CAUSE, tail);
            }

            int causeEnd = cause + MAX_FAILURE_OUTPUT / 2;
            if (cause < MAX_FAILURE_OUTPUT) {
                output.replace(Math.max(MAX_FAILURE_OUTPUT, causeEnd), tail, OUTPUT_CUT);
            } else {
                output.replace(MAX_FAILURE_OUTPUT, tail, OUTPUT_CUT + output.substring(cause, causeEnd) + OUTPUT_CUT);
            }
        }
    }
    /**
     * The text of the event the parser is at. Woodstox reads it only here and wraps what is wrong with it, a CDATA
     * section cut by a killed test JVM or a character XML does not allow, in an unchecked exception of its own. Left
     * unchecked, it would pass the handling of an unreadable report and halt the project over one truncated file.
     */
    private static String text(XMLStreamReader xml) throws XMLStreamException {
        try {
            return xml.getText();
        } catch (RuntimeException err) {
            throw new XMLStreamException(err.getMessage(), err);
        }
    }
    /**
     * A failure's output within {@link #MAX_FAILURE_OUTPUT}: its start, and below it the causes the cut would lose, the
     * last of them first in line for the room, since a wrapped exception's root cause is the one that explains it. A
     * cut through the middle alone kept the root cause's last frames, the runner's, and lost the line that names it. A
     * root cause too long for the room is cut to it rather than left out. The JVM indents the causes of a suppressed
     * exception and prints one the root cause suppressed below the root cause, so an indented cause counts only in a
     * trace that has no other: taken for the root, a long one left the real root cause out.
     */
    private static String shortened(String output) {
        if (output.length() <= MAX_FAILURE_OUTPUT) {
            return output;
        }

        int room = MAX_FAILURE_OUTPUT / 2;
        List<String> lines = Splitter.on(CharUtils.LF).splitToList(output);
        boolean nested = lines.stream().noneMatch(line -> line.startsWith(CAUSED_BY));
        int start = output.length() + 1;
        String causes = StringUtils.EMPTY;
        for (int i = lines.size() - 1; i >= 0; i--) {
            start -= lines.get(i).length() + 1;
            if ((nested ? lines.get(i).strip() : lines.get(i)).startsWith(CAUSED_BY)) {
                String cause = Joiner.on(StringUtils.LF).join(lines.subList(i, Math.min(lines.size(), i + 1 + CAUSE_FRAMES)));
                boolean shownByTheStart = start + cause.length() <= MAX_FAILURE_OUTPUT - Math.max(causes.length(), OUTPUT_CUT.length());
                if (BooleanUtils.and(new boolean[] { shownByTheStart, causes.isEmpty() })) {
                    return output.substring(0, MAX_FAILURE_OUTPUT - OUTPUT_CUT.length()) + OUTPUT_CUT;
                }
                if (causes.isEmpty()) {
                    cause = StringUtils.abbreviate(cause, room - OUTPUT_CUT.length());
                }
                if (BooleanUtils.or(new boolean[] { shownByTheStart, OUTPUT_CUT.length() + cause.length() + causes.length() > room })) {
                    break;
                }
                causes = OUTPUT_CUT + cause + causes;
            }
        }
        if (causes.isEmpty()) {
            return StringUtils.abbreviateMiddle(output, OUTPUT_CUT, MAX_FAILURE_OUTPUT);
        }
        return output.substring(0, MAX_FAILURE_OUTPUT - causes.length()) + causes;
    }
    /** reports are build output the analysed project controls, so they get no DTD and no external entities */
    private static XMLInputFactory factory() {
        XMLInputFactory toReturn = XMLInputFactory.newFactory();
        toReturn.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        toReturn.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return toReturn;
    }
    private static final class Totals {
        private final List<String> skippedTests = Lists.newArrayList();
        private final List<FailedTest> failedTests = Lists.newArrayList();
        private int tests;
        private int failures;
        private int errors;
        private int skipped;
        private int failedCases;
        private double seconds;

        private void add(XMLStreamReader suite) {
            tests += count(suite, "tests");
            failures += count(suite, "failures");
            errors += count(suite, "errors");
            skipped += count(suite, SKIPPED);
            seconds += time(suite.getAttributeValue(null, "time"));
        }
        private void merge(Totals other) {
            tests += other.tests;
            failures += other.failures;
            errors += other.errors;
            skipped += other.skipped;
            failedCases += other.failedCases;
            seconds += other.seconds;
            other.skippedTests.forEach(this::skipped);
            other.failedTests.stream().limit(MAX_FAILED_TESTS - failedTests.size()).forEach(failedTests::add);
        }
        /** surefire names a failed class set-up with no method */
        private void failed(String testCase, String output) {
            failedCases++;
            if (StringUtils.isNotEmpty(testCase) && failedTests.size() < MAX_FAILED_TESTS) {
                failedTests.add(new FailedTest(Strings.CS.removeEnd(testCase, "#"), shortened(output)));
            }
        }
        private void skipped(String testCase) {
            if (StringUtils.isNotEmpty(testCase) && skippedTests.size() < MAX_SKIPPED_TESTS) {
                skippedTests.add(testCase);
            }
        }
        private static int count(XMLStreamReader suite, String attribute) {
            return NumberUtils.toInt(suite.getAttributeValue(null, attribute), 0);
        }
        /** older surefire versions group thousands, "1,234.5", in the time they write */
        private static double time(String value) {
            return NumberUtils.toDouble(StringUtils.remove(value, ','), 0.0);
        }
    }
}
