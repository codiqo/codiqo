package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.core.logging.SlfLogFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

class PackageChecksTest {
    @Test
    void aPatternFitsTheFileFromEveryDirectoryAroundIt() {
        assertEquals("index.ts", PackageChecks.pattern(Path.of("index.ts")));
        assertEquals("{{ui/,}src/,}index.ts", PackageChecks.pattern(Path.of("ui/src/index.ts")));
        assertEquals("{{{{app/,}?id?/,}????all?/,}?group?/,}page.tsx", PackageChecks.pattern(Path.of("app/[id]/[...all]/(group)/page.tsx")), "a route's brackets are no pattern");
        assertEquals("{.storybook/,}été-1_b.test.ts", PackageChecks.pattern(Path.of(".storybook/été-1_b.test.ts")));
    }
    /** a runner whose configuration names the workspace as its root reads the patterns from there */
    @Test
    void coverageIsAskedForByThePathFromTheWorkTree(@TempDir File directory) throws Exception {
        executable(directory.toPath().resolve("ui/node_modules/.bin/jest"), "echo \"$*\" >> " + directory + "/asked");
        WorkspacePackage pkg = new WorkspacePackage("ui", new File(directory, "ui"), directory, JsonMapper.shared().readTree("{\"scripts\":{\"test\":\"jest\"}}"), new File(directory, "reports"));

        checks(directory, "npm", Duration.ofSeconds(30)).test(pkg, List.of(Path.of("src/index.ts")));

        assertEquals("{{ui/,}src/,}index.ts", StringUtils.substringAfter(Files.readAllLines(directory.toPath().resolve("asked")).getFirst(), "--collectCoverageFrom="));
    }
    @Test
    void testsStoppedByTheTimeLimitDidNotFinish(@TempDir File directory) throws Exception {
        assertFalse(test(directory, "exec sleep 60", Duration.ofSeconds(1)));
    }
    /** a runner writes its results after its last test, and an open connection of the project's then keeps it from exiting */
    @Test
    void testsThatReportedFinishedEvenWhenTheirRunnerNeverExits(@TempDir File directory) throws Exception {
        assertTrue(test(directory, writing("{\"numTotalTests\":1}", "{}") + "exec sleep 60", Duration.ofSeconds(3)));
    }
    /** as Vitest does without a coverage provider: the second run asks for no coverage, so none is missing */
    @Test
    void testsThatReportedWithoutCoverageFinishedToo(@TempDir File directory) throws Exception {
        String refusing = "case \"$*\" in *--coverage*) exit 1;; esac\n";

        assertTrue(test(directory, refusing + writing("{\"numTotalTests\":1}", "{}") + "rm reports/coverage/coverage-final.json; exec sleep 60", Duration.ofSeconds(3)));
        assertTrue(new File(directory, "reports/results.json").isFile());
    }
    @Test
    void aPackageThatOnlyLostFilesIsTestedWithoutCoverage(@TempDir File directory) throws Exception {
        assertTrue(test(directory, "echo \"$*\" > asked; " + writing("{\"numTotalTests\":1}", "{}"), Duration.ofSeconds(30), List.of()));
        assertEquals("--json --outputFile=" + directory + "/reports/results.json", Files.readString(directory.toPath().resolve("asked")).strip());
    }
    /** left in place, a report that ends halfway would be read as a failure of codiqo's own, which halts the project */
    @Test
    void aReportCutOffWhileItWasWrittenIsDeleted(@TempDir File directory) throws Exception {
        assertFalse(test(directory, writing("{\"numTotalTests\":1}", "{\"src") + "exec sleep 60", Duration.ofSeconds(3)));
        assertTrue(new File(directory, "reports/results.json").isFile());
        assertFalse(new File(directory, "reports/coverage/coverage-final.json").exists());

        assertFalse(test(directory, writing("", "{}") + "exec sleep 60", Duration.ofSeconds(3)));
        assertFalse(new File(directory, "reports/results.json").exists());
    }
    /** as the system does when memory runs out, long before the time limit */
    @Test
    void aReportCutOffByAKilledRunnerIsDeleted(@TempDir File directory) throws Exception {
        assertTrue(test(directory, writing("{\"numTotal", "{\"src") + "kill -9 $$", Duration.ofSeconds(30)));
        assertFalse(new File(directory, "reports/results.json").exists());
        assertFalse(new File(directory, "reports/coverage/coverage-final.json").exists());
    }
    @Test
    void nothingStartsOnceTheTimeRanOut(@TempDir File directory) throws Exception {
        assertFalse(test(directory, "touch started", Duration.ZERO));
        assertFalse(new File(directory, "started").exists());
    }
    /** pnpm 11 and 12 take the directory without its braces for the package itself and build that one instead */
    @Test
    void whatAPackageWithoutANameDependsOnIsBuiltToo(@TempDir File directory) throws Exception {
        executable(directory.toPath().resolve("pnpm"), "echo \"$*\"");
        File output = new File(directory, "build.log");
        List<WorkspacePackage> packages = List.of(
                new WorkspacePackage(".", directory, directory, JsonMapper.shared().readTree("{\"private\":true}"), new File(directory, "reports")),
                new WorkspacePackage("ui", new File(directory, "ui"), directory, JsonMapper.shared().readTree("{\"name\":\"@shop/ui\"}"), new File(directory, "reports")));

        checks(directory, "pnpm", Duration.ofSeconds(30)).buildDependencies(packages, output);

        assertEquals("--filter {.}^... --filter @shop/ui^... --no-bail run --if-present build", Files.readString(output.toPath()).strip());
    }
    @Test
    void aDirectoryWithAManifestOfItsOwnIsLintedByThePackageAroundIt(@TempDir File directory) throws Exception {
        executable(directory.toPath().resolve("app/node_modules/.bin/eslint"), "echo \"$PWD $*\" > " + directory + "/asked");
        File worker = new File(directory, "app/worker");
        FileUtils.forceMkdir(worker);

        WorkspacePackage pkg = new WorkspacePackage("app/worker", worker, directory, MissingNode.getInstance(), new File(directory, "reports"));
        checks(directory, "npm", Duration.ofSeconds(30)).lint(Map.of(pkg, Set.of(Path.of("run.ts"))));

        assertEquals(worker.getCanonicalPath() + " --format json --output-file " + directory + "/reports/eslint.json run.ts", Files.readString(directory.toPath().resolve("asked")).strip());
    }
    /** one that hangs in a package mostly hangs in all, and with no time left for any test the commit would not be scored */
    @Test
    void lintersThatHangLeaveTheTestsHalfOfTheTime(@TempDir File directory) throws Exception {
        executable(directory.toPath().resolve("node_modules/.bin/eslint"), "echo started >> " + directory + "/linted; exec sleep 60");
        executable(directory.toPath().resolve("node_modules/.bin/jest"), writing("{\"numTotalTests\":1}", "{}"));
        WorkspacePackage app = new WorkspacePackage(".", directory, directory, JsonMapper.shared().readTree("{\"scripts\":{\"test\":\"jest\"}}"), new File(directory, "reports"));
        File directoryOfUi = new File(directory, "ui");
        FileUtils.forceMkdir(directoryOfUi);
        WorkspacePackage ui = new WorkspacePackage("ui", directoryOfUi, directory, MissingNode.getInstance(), new File(directoryOfUi, "reports"));

        PackageChecks checks = checks(directory, "npm", Duration.ofSeconds(6));
        checks.lint(Map.of(app, Set.of(Path.of("a.ts")), ui, Set.of(Path.of("b.ts"))));

        assertEquals(List.of("started"), Files.readAllLines(directory.toPath().resolve("linted")), "the second gets none of the tests' time");
        assertTrue(checks.test(app, List.of(Path.of("a.ts"))));
    }
    private static String writing(String results, String coverage) {
        return "mkdir -p reports/coverage; printf '%s' '" + results + "' > reports/results.json; printf '%s' '" + coverage + "' > reports/coverage/coverage-final.json\n";
    }
    private static boolean test(File directory, String runner, Duration allowed) throws IOException {
        return test(directory, runner, allowed, List.of(Path.of("a.ts")));
    }
    private static boolean test(File directory, String runner, Duration allowed, List<Path> changed) throws IOException {
        executable(directory.toPath().resolve("node_modules/.bin/jest"), runner);

        WorkspacePackage pkg = new WorkspacePackage(".", directory, directory, JsonMapper.shared().readTree("{\"scripts\":{\"test\":\"jest\"}}"), new File(directory, "reports"));
        return checks(directory, "npm", allowed).test(pkg, changed);
    }
    private static PackageChecks checks(File workTree, String packageManager, Duration allowed) {
        Toolchain toolchain = new Toolchain(StringUtils.EMPTY, packageManager, StringUtils.EMPTY, List.of(workTree + "/" + packageManager), Map.of());
        return new PackageChecks(workTree, toolchain, allowed, new SlfLogFactory().getLogger(PackageChecksTest.class));
    }
    private static void executable(Path file, String script) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "#!/bin/sh\n" + script + "\n");
        assertTrue(file.toFile().setExecutable(true));
    }
}
