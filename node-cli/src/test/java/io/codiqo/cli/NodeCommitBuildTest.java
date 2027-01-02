package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.google.common.base.Joiner;
import com.google.common.collect.Maps;

import io.codiqo.api.RunArgs;
import io.codiqo.api.testing.TestRun;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.submit.outcome.BuildVerdict;
import io.codiqo.util.Fetch;
import io.codiqo.util.ProgressStage;

class NodeCommitBuildTest {
    /** the caller has nothing to close then, so nobody else would delete it */
    @Test
    void aCheckoutThatFailsLeavesNoWorkTreeBehind(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        try (Git git = Git.init().setDirectory(directory).call(); Fetch fetch = new Fetch(args)) {
            args.setGit(git.getRepository());
            FileUtils.deleteDirectory(git.getRepository().getDirectory());

            IOException err = assertThrows(IOException.class, new NodeCommitBuild(args, Optional.empty(), fetch, new SlfLogFactory())::checkout);
            File clone = new File(StringUtils.substringAfterLast(StringUtils.substringBefore(err.getMessage(), "] exited with"), ", "));
            assertEquals("work", clone.getName(), err.getMessage());
            assertFalse(clone.getParentFile().exists());
        }
    }
    /** closing comes after the commit was reported, so what it throws would take the place of the commit's outcome */
    @Test
    void aCheckoutThatCannotBeDeletedIsLeftBehind(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        try (Git git = Git.init().setDirectory(directory).call(); Fetch fetch = new Fetch(args)) {
            write(directory, "src/a.ts", "export const a = 1\n");
            args.setCommitId(commit(git));
            args.setGit(git.getRepository());

            AutoCloseable checkout = new NodeCommitBuild(args, Optional.empty(), fetch, new SlfLogFactory()).checkout();
            File clone = args.getGit().getWorkTree();
            Path parent = clone.getParentFile().toPath();
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("---------"));
            try {
                checkout.close();
                assertEquals(git.getRepository(), args.getGit());
            } finally {
                Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"));
            }
            assertTrue(clone.exists());
            FileUtils.deleteDirectory(parent.toFile());
        }
    }
    /** the build's surefire configuration gives Git the filter of a machine that has git-lfs */
    @Test
    void aFileKeptInGitLfsStaysAPointer(@TempDir File directory) throws Exception {
        String pointer = "version https://git-lfs.github.com/spec/v1\noid sha256:" + StringUtils.repeat('a', 64) + "\nsize 12345\n";
        RunArgs args = new RunArgs();
        try (Git git = Git.init().setDirectory(directory).call(); Fetch fetch = new Fetch(args)) {
            write(directory, ".gitattributes", "*.png filter=lfs -text\n");
            write(directory, "logo.png", pointer);
            args.setCommitId(commit(git));
            args.setGit(git.getRepository());

            try (AutoCloseable _ = new NodeCommitBuild(args, Optional.empty(), fetch, new SlfLogFactory()).checkout()) {
                assertEquals(pointer, FileUtils.readFileToString(new File(args.getGit().getWorkTree(), "logo.png"), StandardCharsets.UTF_8));
            }
        }
    }
    /** what still imports the deleted file fails nowhere but in the package's tests */
    @Test
    void aPackageThatOnlyLostAFileIsAChangedOne(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        try (Git git = Git.init().setDirectory(directory).call(); Fetch fetch = new Fetch(args)) {
            write(directory, "package.json", "{}");
            write(directory, "group/package.json", "{}");
            for (String name : List.of("a", "b", "b/merged", "c", "d", "d/removed", "removed", "group/kept")) {
                write(directory, name + "/package.json", "{}");
                write(directory, name + "/kept.ts", "export const kept = 1\n");
                write(directory, name + "/old.ts", "export const old = 1\n");
            }
            commit(git);
            FileUtils.delete(new File(directory, "a/old.ts"));
            FileUtils.deleteDirectory(new File(directory, "removed"));
            FileUtils.deleteDirectory(new File(directory, "d/removed"));
            FileUtils.delete(new File(directory, "d/old.ts"));
            FileUtils.delete(new File(directory, "b/merged/package.json"));
            write(directory, "b/merged/kept.ts", "export const kept = 2\n");
            FileUtils.delete(new File(directory, "group/package.json"));
            FileUtils.delete(new File(directory, "group/kept/old.ts"));
            write(directory, "b/kept.ts", "export const kept = 2\n");
            args.setCommitId(commit(git));
            args.setGit(git.getRepository());

            NodeCommitBuild build = new NodeCommitBuild(args, Optional.empty(), fetch, new SlfLogFactory());
            build.modules();

            assertEquals(Map.of("a", Set.of(), "b", Set.of(Path.of("kept.ts"), Path.of("merged/kept.ts")), "d", Set.of(), "group/kept", Set.of()), byDirectory(build.changedSources(_ -> true)),
                    "and the root lost nothing of its own with a removed package");
        }
    }
    @Test
    void theTestsOfAFileAreTheNearestAroundIt(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        try (Git git = Git.init().setDirectory(directory).call(); Fetch fetch = new Fetch(args)) {
            write(directory, "package.json", "{\"scripts\": {\"test\": \"vitest run\"}}");
            write(directory, "ui/package.json", "{\"scripts\": {\"build\": \"tsc\"}}");
            write(directory, "app/package.json", "{\"scripts\": {\"test\": \"jest\"}}");
            write(directory, "app/worker/package.json", "{\"type\": \"commonjs\"}");
            commit(git);
            write(directory, "ui/button.ts", "export const button = 1\n");
            write(directory, "app/worker/run.ts", "export const run = 1\n");
            write(directory, "app/vendor/player/play.js", "exports.play = () => 1\n");
            args.setCommitId(commit(git));
            args.setGit(git.getRepository());
            args.setExcludePaths("**/vendor");

            NodeCommitBuild build = new NodeCommitBuild(args, Optional.empty(), fetch, new SlfLogFactory());
            build.modules();

            assertEquals(Map.of("ui", Set.of(Path.of("button.ts")), "app/worker", Set.of(Path.of("run.ts"))), byDirectory(build.changedSources(_ -> true)));
            assertEquals(Map.of(".", Set.of(Path.of("ui/button.ts")), "app", Set.of(Path.of("worker/run.ts"))), byDirectory(build.changedSources(pkg -> pkg.testRunner().isPresent())));
        }
    }
    /**
     * Before the tests runs what they need, also in a package whose tests the root runs, and the linter, too: tests that
     * use up the time limit say so themselves, while a linter that never ran reads as one that found nothing. A run that
     * wants neither tests nor lint asks the registry for nothing.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "false | false | work: install --frozen-lockfile, work: --filter ui^..., ui: run generate, work: run generate, ui: eslint, work: jest",
            "true  | false | work: install --frozen-lockfile, work: --filter ui^..., ui: run generate, ui: eslint",
            "false | true  | work: install --frozen-lockfile, work: --filter ui^..., ui: run generate, work: run generate, work: jest",
            "true  | true  | ''" })
    void whatTheTestsNeedAndTheLinterRunBeforeThem(boolean ignoreCoverage, boolean ignoreDiagnostics, String expected, @TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        args.setIgnoreCoverage(ignoreCoverage);
        args.setIgnoreDiagnostics(ignoreDiagnostics);

        Map<String, String> ui = Map.of("ui/package.json", "{\"name\": \"ui\", \"scripts\": {\"generate\": \"tsx generate.ts\"}}");
        BuildVerdict.Passed tested = build(args, directory, ui, "ui/price.ts", ask(directory, "$2 $3"));

        assertEquals(expected, Joiner.on(", ").join(asked(directory)));
        assertEquals(ignoreCoverage, tested.getTestRun().isEmpty(), "a run of no tests would read as a package whose tests are gone");
    }
    /** it depends on no other package of the repository, so nothing is built before its tests */
    @Test
    void theOnlyPackageOfARepositoryHasNoDependencyToBuild(@TempDir File directory) throws Exception {
        build(new RunArgs(), directory, Map.of(), "price.ts", ask(directory, "$2 $3"));

        assertEquals(List.of("work: install --frozen-lockfile", "work: run generate", "work: eslint", "work: jest"), asked(directory));
    }
    /** shown as finished, it would hide from whoever follows the run why the commit has neither tests nor lint */
    @Test
    void anInstallThatFailedIsAFailedStageAndLeavesNoTestRun(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        args.setBuildProgressFile(new File(directory, "progress.tsv"));

        BuildVerdict.Passed tested = build(args, directory, Map.of(), "price.ts", "exit 1");

        assertEquals(Optional.empty(), tested.getTestRun());
        List<String> ended = FileUtils.readLines(args.getBuildProgressFile(), StandardCharsets.UTF_8).stream()
                .map(line -> StringUtils.split(line, ProgressStage.FIELD_SEPARATOR))
                .filter(fields -> BooleanUtils.negate("STAGE_STARTED".equals(fields[1])))
                .map(fields -> fields[1] + StringUtils.SPACE + fields[2])
                .toList();
        assertEquals(List.of("STAGE_FAILED install", "STAGE_FINISHED tests"), ended);
    }
    /** the commit has tests that nobody ran, so its score is held until somebody accepts it */
    @Test
    void anInstallThatRanOutOfTimeHoldsTheTestsItLeftNoTimeFor(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        args.setBuildTimeout(Duration.ofSeconds(5));

        BuildVerdict.Passed tested = build(args, directory, Map.of(), "price.ts", "sleep 60");

        String reason = tested.getTestRun().flatMap(TestRun::getCutOff).orElseThrow();
        assertTrue(reason.startsWith("the tests of 1 of 1 changed packages did not finish within the build's time limit (PT5S)"), reason);
    }
    /**
     * Builds a commit that changes the file, in a repository whose root has tests and a linter.
     *
     * @param packageManager the shell script that is run in its place
     */
    private static BuildVerdict.Passed build(RunArgs args, File directory, Map<String, String> packages, String changed, String packageManager) throws Exception {
        File repository = new File(directory, "shop");
        try (Git git = Git.init().setDirectory(repository).call(); LocalRegistry registry = new LocalRegistry(directory.toPath().resolve("registry"), packageManager)) {
            registry.publish("pnpm", "9.0.0", "{\"bin\": {\"pnpm\": \"bin/pnpm.cjs\"}}", "bin/pnpm.cjs");
            write(repository, ".nvmrc", LocalRegistry.NODE);
            write(repository, "package.json", "{\"name\": \"shop\", \"packageManager\": \"pnpm@9.0.0\", \"scripts\": {\"generate\": \"tsx generate.ts\", \"test\": \"jest\"}}");
            for (Map.Entry<String, String> manifest : packages.entrySet()) {
                write(repository, manifest.getKey(), manifest.getValue());
            }
            for (String tool : List.of("eslint", "jest")) {
                write(repository, "node_modules/.bin/" + tool, "#!/bin/sh\n" + ask(directory, tool));
                assertTrue(new File(repository, "node_modules/.bin/" + tool).setExecutable(true));
            }
            commit(git);
            write(repository, changed, "export const price = 1\n");
            args.setCommitId(commit(git));
            args.setGit(git.getRepository());
            args.setOutputDirectory(new File(directory, "output"));

            NodeCommitBuild build = new NodeCommitBuild(args, Optional.of("generate"), registry, new SlfLogFactory());
            try (AutoCloseable _ = build.checkout()) {
                build.compile();
                build.modules();
                return assertInstanceOf(BuildVerdict.Passed.class, build.test());
            }
        }
    }
    /** a shell command that notes what was asked for, and in which directory */
    private static String ask(File directory, String what) {
        return "echo \"${PWD##*/}: " + what + "\" >> " + new File(directory, "asked");
    }
    private static List<String> asked(File directory) throws IOException {
        File asked = new File(directory, "asked");
        return asked.isFile() ? FileUtils.readLines(asked, StandardCharsets.UTF_8).stream().distinct().toList() : List.of();
    }
    private static Map<String, Set<Path>> byDirectory(Map<WorkspacePackage, Set<Path>> changed) {
        Map<String, Set<Path>> toReturn = Maps.newHashMap();
        changed.forEach((pkg, files) -> toReturn.put(pkg.getId(), files));
        return toReturn;
    }
    private static String commit(Git git) throws Exception {
        git.add().addFilepattern(".").call();
        return git.commit().setAll(true).setSign(false).setMessage("change").setAuthor("jane", "jane@example.com").setCommitter("jane", "jane@example.com").call().name();
    }
    private static void write(File directory, String name, String text) throws IOException {
        FileUtils.writeStringToFile(new File(directory, name), text, StandardCharsets.UTF_8);
    }
}
