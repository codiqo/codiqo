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

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.core.logging.SlfLogFactory;
import tools.jackson.databind.json.JsonMapper;

class PackageChecksTest {
    @Test
    void aRouteDirectoryIsNoPattern() {
        assertEquals("app/\\[id\\]/\\(group\\)/page.tsx", PackageChecks.literally(Path.of("app/[id]/(group)/page.tsx")));
        assertEquals("src/index.ts", PackageChecks.literally(Path.of("src/index.ts")));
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
    private static String writing(String results, String coverage) {
        return "mkdir -p reports/coverage; printf '%s' '" + results + "' > reports/results.json; printf '%s' '" + coverage + "' > reports/coverage/coverage-final.json\n";
    }
    private static boolean test(File directory, String runner, Duration allowed) throws IOException {
        return test(directory, runner, allowed, List.of(Path.of("a.ts")));
    }
    private static boolean test(File directory, String runner, Duration allowed, List<Path> changed) throws IOException {
        Path jest = directory.toPath().resolve("node_modules/.bin/jest");
        Files.createDirectories(jest.getParent());
        Files.writeString(jest, "#!/bin/sh\n" + runner + "\n");
        assertTrue(jest.toFile().setExecutable(true));

        Toolchain toolchain = new Toolchain(StringUtils.EMPTY, "npm", StringUtils.EMPTY, List.of(), Map.of());
        WorkspacePackage pkg = new WorkspacePackage(".", directory, directory, JsonMapper.shared().readTree("{\"scripts\":{\"test\":\"jest\"}}"), new File(directory, "reports"));
        return new PackageChecks(directory, toolchain, allowed, new SlfLogFactory().getLogger(PackageChecksTest.class)).test(pkg, changed);
    }
}
