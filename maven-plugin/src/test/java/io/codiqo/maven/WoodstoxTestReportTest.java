package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.xml.stream.XMLInputFactory;

import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.testing.FailedTest;
import io.codiqo.api.testing.TestRuns;
import io.codiqo.maven.logging.MavenMessageReporter;

/**
 * Reads a report with the StAX parser of the plugin's own class path, Woodstox, which reports a CDATA section, where
 * surefire writes a stack trace, as an event of its own; the JDK's parser, which the api module's tests run on, does not.
 */
class WoodstoxTestReportTest {
    @TempDir
    Path reports;

    @Test
    void aStackTraceInACdataSectionIsRead() throws Exception {
        assertTrue(XMLInputFactory.newFactory().getClass().getName().contains("stax.WstxInputFactory"), XMLInputFactory.newFactory().getClass().getName());
        Files.writeString(reports.resolve("TEST-a.ATest.xml"), """
                <testsuite tests="1" failures="1" errors="0" skipped="0" time="1">
                  <testcase classname="a.ATest" name="traced"><failure message="no"><![CDATA[E: no
                 at a.ATest.traced(ATest.java:9)]]></failure></testcase>
                </testsuite>""");

        assertEquals(List.of(new FailedTest("a.ATest#traced", "E: no\n at a.ATest.traced(ATest.java:9)")),
                TestRuns.read(List.of(reports.toFile()), new MavenMessageReporter(new SystemStreamLog())).getFailedTests());
    }
    /** Woodstox fails on text it cannot read with an unchecked exception, which would halt the project over one report */
    @Test
    void aReportCutInsideAStackTraceIsLeftOut() throws Exception {
        Files.writeString(reports.resolve("TEST-whole.xml"), "<testsuite tests=\"2\" failures=\"0\" errors=\"0\" skipped=\"0\" time=\"1\"/>");
        Files.writeString(reports.resolve("TEST-cut.xml"),
                "<testsuite tests=\"1\" failures=\"1\" errors=\"0\" skipped=\"0\"><testcase classname=\"a.A\" name=\"t\"><failure message=\"no\"><![CDATA[E: no\n at a");

        assertEquals(2, TestRuns.read(List.of(reports.toFile()), new MavenMessageReporter(new SystemStreamLog())).getTests());
    }
}
