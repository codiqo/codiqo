package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Streams;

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
    /** what a pattern may give a meaning to: every ASCII sign but {@code -}, {@code _} and a dot on its own */
    private static final Pattern SIGN = Pattern.compile("[\\p{Punct}&&[^-_.]]|\\.{2,}");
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
            /** a workspace's root often has no name, and pnpm finds it by its directory then */
            packages.forEach(pkg -> command.addAll(List.of("--filter", pkg.getManifest().path("name").asString("{" + pkg.getId() + "}") + "^...")));
            command.addAll(List.of("--no-bail", "run", "--if-present", "build"));
            int exit = run(workTree, output, command, allowed);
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
            log.info("%s of %s exited with %d", script, pkg.getId(), run(pkg, "prepare", command, allowed));
        }
    }
    /**
     * The unit tests of a package that has a {@link WorkspacePackage#testRunner}, with coverage of the changed files.
     *
     * @param changed relative to the package, empty when the commit only deleted files there, which leaves none to cover
     * @return false when the time ran out before the tests, and the coverage asked for, were reported in full. A runner
     *         writes both once every test ended, and one that then never exits has still run them all.
     */
    public boolean test(WorkspacePackage pkg, Collection<Path> changed) throws IOException {
        String runner = pkg.testRunner().orElseThrow();
        Optional<String> binary = binary(pkg, runner);
        if (binary.isEmpty()) {
            log.warn("%s names a test runner its install did not provide", pkg.getId());
            return true;
        }

        File results = pkg.testResults();
        List<String> command = Lists.newArrayList(binary.get());
        List<String> withCoverage = Lists.newArrayList();
        if (WorkspacePackage.VITEST.equals(runner)) {
            command.addAll(List.of("run", "--reporter=json", "--outputFile=" + results));
            withCoverage.addAll(List.of("--coverage.enabled", "--coverage.reporter=json", "--coverage.reportsDirectory=" + pkg.coverageDirectory(), "--coverage.reportOnFailure"));
            COVERAGE_KINDS.forEach(kind -> withCoverage.add("--coverage.thresholds." + kind + "=0"));
            patterns(pkg, changed).forEach(pattern -> withCoverage.add("--coverage.include=" + pattern));
        } else {
            command.addAll(List.of("--json", "--outputFile=" + results));
            /** no threshold of the project's own; Jest 20 fails after the tests, before it reports them, when the global ones are missing altogether */
            withCoverage.addAll(List.of("--coverage", "--coverageReporters=json", "--coverageDirectory=" + pkg.coverageDirectory(), "--coverageThreshold={\"global\":{}}"));
            patterns(pkg, changed).forEach(pattern -> withCoverage.add("--collectCoverageFrom=" + pattern));
        }

        boolean covering = CollectionUtils.isNotEmpty(changed);
        int exit = run(pkg, "test", covering ? Lists.newArrayList(Iterables.concat(command, withCoverage)) : command, allowed);
        /** Vitest runs no test at all when the project has not installed a coverage provider, which its own script never asks for */
        if (BooleanUtils.and(new boolean[] { covering, BooleanUtils.negate(results.isFile()), exit != Command.TIMED_OUT })) {
            log.warn("tests of %s exited with %d and reported nothing with coverage on, so they run without it", pkg.getId(), exit);
            covering = false;
            exit = run(pkg, "test-without-coverage", command, allowed);
        }
        deleteIfCutOff(results);
        pkg.coverage().ifPresent(this::deleteIfCutOff);
        log.info("tests of %s exited with %d%s", pkg.getId(), exit, results.isFile() ? StringUtils.EMPTY : " and reported nothing, see " + pkg.getReports());
        boolean coverageReported = BooleanUtils.or(new boolean[] { BooleanUtils.negate(covering), pkg.coverage().isPresent() });
        return BooleanUtils.or(new boolean[] { exit != Command.TIMED_OUT, BooleanUtils.and(new boolean[] { results.isFile(), coverageReported }) });
    }
    /**
     * The packages' linter, to be run before their tests: tests that use up the time are reported as cut short, while a
     * linter that never ran reads as one that found nothing. One that hangs is stopped halfway through the time left,
     * since the score of a commit whose tests did not finish does not count until somebody accepts it.
     *
     * @param changed the files of each package, relative to it
     */
    public void lint(Map<WorkspacePackage, Set<Path>> changed) throws IOException {
        Duration end = allowed.plus(stopWatch.getDuration()).dividedBy(2);
        for (Map.Entry<WorkspacePackage, Set<Path>> files : changed.entrySet()) {
            if (CollectionUtils.isNotEmpty(files.getValue())) {
                lint(files.getKey(), files.getValue(), end);
            }
        }
    }
    private void lint(WorkspacePackage pkg, Set<Path> changed, Duration end) throws IOException {
        Optional<String> eslint = binary(pkg, "eslint");
        if (eslint.isPresent()) {
            File report = new File(pkg.getReports(), "eslint.json");
            List<String> command = Lists.newArrayList(eslint.get(), "--format", "json", "--output-file", report.toString());
            changed.forEach(file -> command.add(file.toString()));
            int exit = run(pkg, "eslint", command, end);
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
    private int run(WorkspacePackage pkg, String name, List<String> command, Duration end) throws IOException {
        log.info("%s: %s", pkg.getId(), Joiner.on(StringUtils.SPACE).join(command));
        return run(pkg.getBaseDirectory(), new File(pkg.getReports(), name + ".log"), command, end);
    }
    /** @param end when the command is stopped, counted from the start as {@link #allowed} is */
    private int run(File directory, File output, List<String> command, Duration end) throws IOException {
        Duration left = end.minus(stopWatch.getDuration());
        if (left.isPositive()) {
            return Command.run(directory, toolchain.getEnvironment(), left, output, command);
        }
        log.warn("the time ran out before %s", output);
        return Command.TIMED_OUT;
    }
    private Stream<String> patterns(WorkspacePackage pkg, Collection<Path> changed) {
        return changed.stream().map(file -> pattern(workTree.toPath().relativize(pkg.getBaseDirectory().toPath().resolve(file))));
    }
    /** the package's own copy of a tool, else the one installed nearest around it, up to the workspace's root */
    private Optional<String> binary(WorkspacePackage pkg, String name) {
        return Stream.iterate(pkg.getBaseDirectory(), directory -> directory.toPath().startsWith(workTree.toPath()), File::getParentFile)
                .map(directory -> FileUtils.getFile(directory, "node_modules", ".bin", name))
                .filter(File::isFile)
                .map(File::getPath)
                .findFirst();
    }
    /**
     * One file as a pattern for either runner. Both match a pattern with a file's path from their own root, which the
     * project's configuration can move from the package to a directory inside or above it, so every directory may be
     * missing at the start: {@code {{ui/,}src/,}a.ts} is {@code ui/src/a.ts} as seen from the work tree, from {@code ui}
     * and from {@code ui/src}. A pattern that misses its file goes unnoticed: a file no test loads is then left out of the
     * report, as if it had no lines to cover.
     * <p>
     * A sign that means something in a pattern, as the brackets of a Next.js route ({@code app/[id]/(group)/page.tsx})
     * do, becomes {@code ?}, which stands for any character. Escaped inside braces, it makes some releases of both
     * runners miss the file.
     *
     * @param file from the root of the work tree
     */
    @VisibleForTesting
    public static String pattern(Path file) {
        return Streams.stream(file)
                .map(step -> SIGN.matcher(step.toString()).replaceAll(sign -> StringUtils.repeat('?', sign.group().length())))
                .reduce((directories, step) -> "{" + directories + "/,}" + step)
                .orElseThrow();
    }
}
