package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.time.DateUtils;
import org.apache.commons.lang3.time.StopWatch;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;

import io.codiqo.api.logging.Log;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs one package's own tests and linter for the files the commit changed in it, with the binaries its install put in
 * place. What they write is read later, by the analysis; a tool that is missing or fails to start leaves nothing to
 * read and never fails the commit.
 */
@RequiredArgsConstructor
public class PackageChecks {
    private static final Pattern GLOB = Pattern.compile("[\\[\\](){}*?!]");
    private static final String RESULTS = "results.json";
    private static final List<String> COVERAGE_KINDS = List.of("lines", "functions", "branches", "statements");

    private final File workTree;
    private final Toolchain toolchain;
    /** for everything run here together, counted from the start */
    private final Duration allowed;
    private final Log log;
    private final StopWatch stopWatch = StopWatch.createStarted();

    /**
     * Builds the workspace packages the given ones depend on. A package may publish its compiled output only, which a
     * checkout does not hold, and every test file that reaches such an import then fails to load, so its code reads as
     * not covered.
     */
    public void buildDependencies(Collection<WorkspacePackage> packages, File output) throws IOException {
        if ("pnpm".equals(toolchain.getPackageManager())) {
            List<String> command = Lists.newArrayList(toolchain.getPackageManagerCommand());
            packages.forEach(pkg -> command.addAll(List.of("--filter", pkg.getName() + "^...")));
            command.addAll(List.of("--no-bail", "run", "--if-present", "build"));
            int exit = run(workTree, output, command);
            log.info("building the dependencies of %d packages exited with %d, see %s", packages.size(), exit, output);
        } else {
            log.warn("the workspace's packages are built with pnpm only, so tests that import a compiled one fail to load");
        }
    }
    /** one of the package's own scripts, run before its tests; a package without it needs none */
    public void prepare(WorkspacePackage pkg, String script) throws IOException {
        if (pkg.getManifest().path("scripts").has(script)) {
            List<String> command = Lists.newArrayList(toolchain.getPackageManagerCommand());
            command.addAll(List.of("run", script));
            log.info("%s of %s exited with %d", script, pkg.getId(), run(pkg, "prepare", command));
        }
    }
    /**
     * The package's unit tests with coverage of the changed files; the JUnit report they are counted by goes beside it.
     *
     * @return false when the time ran out before the tests and their coverage were reported in full. A runner writes both
     *         once every test ended, and one that then never exits has still run them all.
     */
    public boolean test(WorkspacePackage pkg, Collection<Path> changed) throws IOException {
        String script = pkg.getManifest().at("/scripts/test").asString(StringUtils.EMPTY);
        File results = new File(pkg.getReports(), RESULTS);
        List<String> command = Lists.newArrayList();
        List<String> withCoverage = Lists.newArrayList();
        if (Strings.CS.contains(script, "vitest")) {
            command.addAll(List.of("run", "--reporter=json", "--outputFile=" + results));
            withCoverage.addAll(List.of("--coverage.enabled", "--coverage.reporter=json", "--coverage.reportsDirectory=" + pkg.coverageDirectory(), "--coverage.reportOnFailure"));
            COVERAGE_KINDS.forEach(kind -> withCoverage.add("--coverage.thresholds." + kind + "=0"));
            changed.forEach(file -> withCoverage.add("--coverage.include=" + literally(file)));
            command.addFirst(binary(pkg, "vitest").orElse(StringUtils.EMPTY));
        } else if (Strings.CS.contains(script, "jest")) {
            command.addAll(List.of("--json", "--outputFile=" + results));
            withCoverage.addAll(List.of("--coverage", "--coverageReporters=json", "--coverageDirectory=" + pkg.coverageDirectory(), "--coverageThreshold={}"));
            changed.forEach(file -> withCoverage.add("--collectCoverageFrom=" + literally(file)));
            command.addFirst(binary(pkg, "jest").orElse(StringUtils.EMPTY));
        } else {
            log.info("%s runs no Vitest or Jest tests: %s", pkg.getId(), script);
            return true;
        }
        if (command.getFirst().isEmpty()) {
            log.warn("%s names a test runner its install did not provide", pkg.getId());
            return true;
        }

        int exit = run(pkg, "test", Lists.newArrayList(Iterables.concat(command, withCoverage)));
        /** Vitest runs no test at all when the project has not installed a coverage provider, which its own script never asks for */
        if (BooleanUtils.and(new boolean[] { BooleanUtils.negate(results.isFile()), exit != Command.TIMED_OUT })) {
            log.warn("tests of %s exited with %d and reported nothing with coverage on, so they run without it", pkg.getId(), exit);
            exit = run(pkg, "test-without-coverage", command);
        }
        boolean finished = true;
        if (exit == Command.TIMED_OUT) {
            finished = BooleanUtils.and(new boolean[] { isWhole(results), isWhole(new File(pkg.coverageDirectory(), "coverage-final.json")) });
        }
        if (results.isFile()) {
            writeJunit(workTree, JsonMapper.shared().readTree(results), new File(pkg.getReports(), "TEST-" + pkg.getReports().getName() + ".xml"));
        }
        log.info("tests of %s exited with %d%s", pkg.getId(), exit, results.isFile() ? StringUtils.EMPTY : " and reported nothing, see " + pkg.getReports());
        return finished;
    }
    public void lint(WorkspacePackage pkg, Collection<Path> changed) throws IOException {
        Optional<String> eslint = binary(pkg, "eslint");
        if (eslint.isPresent()) {
            File report = new File(pkg.getReports(), "eslint.json");
            List<String> command = Lists.newArrayList(eslint.get(), "--format", "json", "--output-file", report.toString());
            changed.forEach(file -> command.add(file.toString()));
            int exit = run(pkg, "eslint", command);
            if (exit == Command.TIMED_OUT) {
                isWhole(report);
            }
            log.info("eslint of %s exited with %d%s", pkg.getId(), exit, report.isFile() ? StringUtils.EMPTY : " and reported nothing, see " + pkg.getReports());
        }
    }
    /**
     * Whether a tool stopped at the time limit had written its report to the end. One it was still writing is deleted:
     * whoever reads the reports later takes broken JSON for a failure of codiqo's own, which halts the project.
     */
    private boolean isWhole(File report) {
        boolean toReturn = false;
        if (report.isFile()) {
            try {
                /** a file opened and not yet written is empty, which reads as a missing node */
                toReturn = BooleanUtils.negate(JsonMapper.shared().readTree(report).isMissingNode());
            } catch (JacksonException err) {
                log.warn("%s was cut off while it was written: %s", report, err.getOriginalMessage());
            }
            if (BooleanUtils.negate(toReturn)) {
                FileUtils.deleteQuietly(report);
            }
        }
        return toReturn;
    }
    private int run(WorkspacePackage pkg, String name, List<String> command) throws IOException {
        log.info("%s: %s", pkg.getId(), Joiner.on(StringUtils.SPACE).join(command));
        return run(pkg.getBaseDirectory(), new File(pkg.getReports(), name + ".log"), command);
    }
    private int run(File directory, File output, List<String> command) throws IOException {
        Duration left = allowed.minus(stopWatch.getDuration());
        if (left.isPositive()) {
            return Command.run(directory, toolchain.getEnvironment(), left, output, command);
        }
        log.warn("the build's time ran out before %s", output);
        return Command.TIMED_OUT;
    }
    /** the package's own copy of a tool, else the one its workspace installed at the root */
    private Optional<String> binary(WorkspacePackage pkg, String name) {
        return Stream.of(pkg.getBaseDirectory(), workTree)
                .map(directory -> FileUtils.getFile(directory, "node_modules", ".bin", name))
                .filter(File::isFile)
                .map(File::getPath)
                .findFirst();
    }
    /** Jest's JSON results, which Vitest writes in the same shape, as the JUnit report every build's tests are read from */
    @VisibleForTesting
    public static void writeJunit(File workTree, JsonNode results, File report) throws IOException {
        try (var out = FileUtils.openOutputStream(report)) {
            XMLStreamWriter xml = XMLOutputFactory.newInstance().createXMLStreamWriter(out, "UTF-8");
            xml.writeStartDocument("UTF-8", "1.0");
            xml.writeStartElement("testsuite");
            xml.writeAttribute("name", report.getName());
            xml.writeAttribute("tests", String.valueOf(results.path("numTotalTests").asInt(0) + unloaded(results)));
            xml.writeAttribute("failures", results.path("numFailedTests").asString("0"));
            xml.writeAttribute("errors", String.valueOf(unloaded(results)));
            xml.writeAttribute("skipped", String.valueOf(results.path("numPendingTests").asInt(0) + results.path("numTodoTests").asInt(0)));
            xml.writeAttribute("time", String.valueOf(seconds(results)));
            for (JsonNode file : results.path("testResults")) {
                /** a file that failed before its first test names none, and left out it would pass for a file with no tests */
                if (BooleanUtils.and(new boolean[] { "failed".equals(file.path("status").asString()), file.path("assertionResults").isEmpty() })) {
                    xml.writeStartElement("testcase");
                    xml.writeAttribute("classname", printable(Strings.CS.removeStart(file.path("name").asString(), workTree.getPath() + File.separator)));
                    xml.writeAttribute("name", "loading the file");
                    xml.writeStartElement("error");
                    xml.writeCharacters(printable(file.path("message").asString(StringUtils.EMPTY)));
                    xml.writeEndElement();
                    xml.writeEndElement();
                }
                for (JsonNode test : file.path("assertionResults")) {
                    xml.writeStartElement("testcase");
                    xml.writeAttribute("classname", printable(Strings.CS.removeStart(file.path("name").asString(), workTree.getPath() + File.separator)));
                    xml.writeAttribute("name", printable(test.path("fullName").asString()));
                    switch (test.path("status").asString()) {
                        case "failed" -> {
                            xml.writeStartElement("failure");
                            for (JsonNode message : test.path("failureMessages")) {
                                xml.writeCharacters(printable(message.asString()));
                            }
                            xml.writeEndElement();
                        }
                        case "passed" -> { }
                        default -> xml.writeEmptyElement("skipped");
                    }
                    xml.writeEndElement();
                }
            }
            xml.writeEndDocument();
            xml.close();
        } catch (XMLStreamException err) {
            throw new IOException("could not write " + report, err);
        }
    }
    /**
     * The path as a pattern that matches only itself: both runners read a coverage path as a glob, where the brackets of
     * a Next.js route ({@code app/[id]/(group)/page.tsx}) match something else and leave its coverage out unnoticed.
     */
    @VisibleForTesting
    public static String literally(Path file) {
        return GLOB.matcher(file.toString()).replaceAll("\\\\$0");
    }
    private static long unloaded(JsonNode results) {
        return results.path("testResults").valueStream()
                .filter(file -> "failed".equals(file.path("status").asString()))
                .filter(file -> file.path("assertionResults").isEmpty())
                .count();
    }
    private static double seconds(JsonNode results) {
        double toReturn = 0;
        for (JsonNode file : results.path("testResults")) {
            toReturn += Math.max(0, file.path("endTime").asDouble(0) - file.path("startTime").asDouble(0));
        }
        return toReturn / DateUtils.MILLIS_PER_SECOND;
    }
    /** XML has no form for the escape character a coloured assertion diff is written with */
    private static String printable(String message) {
        return message.replaceAll("\u001B\\[[0-9;]*m", StringUtils.EMPTY).replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", StringUtils.EMPTY);
    }
}
