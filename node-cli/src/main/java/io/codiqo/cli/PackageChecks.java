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

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.time.StopWatch;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;

import io.codiqo.api.logging.Log;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs one package's own tests and linter for the files the commit changed in it, with the binaries its install put in
 * place. What they write is read later, by the analysis; a tool that is missing or fails to start leaves nothing to
 * read and never fails the commit.
 */
@RequiredArgsConstructor
public class PackageChecks {
    private static final Pattern GLOB = Pattern.compile("[\\[\\](){}*?!]");
    private static final String VITEST = "vitest";
    private static final String JEST = "jest";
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
     * The package's unit tests with coverage of the changed files. Its script only tells which runner they need: the
     * options it passes, and a runner it reaches through another script, are not followed.
     *
     * @param changed relative to the package, empty when the commit only deleted files there, which leaves none to cover
     * @return false when the time ran out before the tests, and the coverage asked for, were reported in full. A runner
     *         writes both once every test ended, and one that then never exits has still run them all.
     */
    public boolean test(WorkspacePackage pkg, Collection<Path> changed) throws IOException {
        String script = pkg.getManifest().at("/scripts/test").asString(StringUtils.EMPTY);
        Optional<String> runner = Stream.of(VITEST, JEST).filter(name -> Strings.CS.contains(script, name)).findFirst();
        if (runner.isEmpty()) {
            log.info("%s runs no Vitest or Jest tests: %s", pkg.getId(), script);
            return true;
        }
        Optional<String> binary = binary(pkg, runner.get());
        if (binary.isEmpty()) {
            log.warn("%s names a test runner its install did not provide", pkg.getId());
            return true;
        }

        File results = pkg.testResults();
        List<String> command = Lists.newArrayList(binary.get());
        List<String> withCoverage = Lists.newArrayList();
        if (VITEST.equals(runner.get())) {
            command.addAll(List.of("run", "--reporter=json", "--outputFile=" + results));
            withCoverage.addAll(List.of("--coverage.enabled", "--coverage.reporter=json", "--coverage.reportsDirectory=" + pkg.coverageDirectory(), "--coverage.reportOnFailure"));
            COVERAGE_KINDS.forEach(kind -> withCoverage.add("--coverage.thresholds." + kind + "=0"));
            changed.forEach(file -> withCoverage.add("--coverage.include=" + literally(file)));
        } else {
            command.addAll(List.of("--json", "--outputFile=" + results));
            withCoverage.addAll(List.of("--coverage", "--coverageReporters=json", "--coverageDirectory=" + pkg.coverageDirectory(), "--coverageThreshold={}"));
            changed.forEach(file -> withCoverage.add("--collectCoverageFrom=" + literally(file)));
        }

        boolean covering = CollectionUtils.isNotEmpty(changed);
        int exit = run(pkg, "test", covering ? Lists.newArrayList(Iterables.concat(command, withCoverage)) : command);
        /** Vitest runs no test at all when the project has not installed a coverage provider, which its own script never asks for */
        if (BooleanUtils.and(new boolean[] { covering, BooleanUtils.negate(results.isFile()), exit != Command.TIMED_OUT })) {
            log.warn("tests of %s exited with %d and reported nothing with coverage on, so they run without it", pkg.getId(), exit);
            covering = false;
            exit = run(pkg, "test-without-coverage", command);
        }
        deleteIfCutOff(results);
        pkg.coverage().ifPresent(this::deleteIfCutOff);
        log.info("tests of %s exited with %d%s", pkg.getId(), exit, results.isFile() ? StringUtils.EMPTY : " and reported nothing, see " + pkg.getReports());
        boolean coverageReported = BooleanUtils.or(new boolean[] { BooleanUtils.negate(covering), pkg.coverage().isPresent() });
        return BooleanUtils.or(new boolean[] { exit != Command.TIMED_OUT, BooleanUtils.and(new boolean[] { results.isFile(), coverageReported }) });
    }
    public void lint(WorkspacePackage pkg, Collection<Path> changed) throws IOException {
        Optional<String> eslint = binary(pkg, "eslint");
        if (eslint.isPresent()) {
            File report = new File(pkg.getReports(), "eslint.json");
            List<String> command = Lists.newArrayList(eslint.get(), "--format", "json", "--output-file", report.toString());
            changed.forEach(file -> command.add(file.toString()));
            int exit = run(pkg, "eslint", command);
            pkg.lintReport().ifPresent(this::deleteIfCutOff);
            log.info("eslint of %s exited with %d%s", pkg.getId(), exit, report.isFile() ? StringUtils.EMPTY : " and reported nothing, see " + pkg.getReports());
        }
    }
    /**
     * Deletes a report its tool was still writing when the time limit, or the system short of memory, stopped it: whoever
     * reads the reports later takes broken JSON for a failure of codiqo's own, which halts the project. A tool that was
     * stopped after it had opened the report and before it wrote to it leaves an empty file, which reads as a missing node.
     */
    private void deleteIfCutOff(File report) {
        if (report.isFile()) {
            boolean whole = false;
            try {
                whole = BooleanUtils.negate(JsonMapper.shared().readTree(report).isMissingNode());
            } catch (JacksonException err) {
                log.warn("%s was cut off while it was written: %s", report, err.getOriginalMessage());
            }
            if (BooleanUtils.negate(whole)) {
                FileUtils.deleteQuietly(report);
            }
        }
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
    /**
     * The path as a pattern that matches only itself: both runners read a coverage path as a glob, where the brackets of
     * a Next.js route ({@code app/[id]/(group)/page.tsx}) match something else and leave its coverage out unnoticed.
     */
    @VisibleForTesting
    public static String literally(Path file) {
        return GLOB.matcher(file.toString()).replaceAll("\\\\$0");
    }
}
