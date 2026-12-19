package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;
import io.codiqo.submit.outcome.ModuleBuild;

class MavenProjectsExcludedDirectoriesTest {
    @TempDir
    Path root;

    /**
     * Only code modules are matched, as in the full analysis: a pattern that also names the aggregator leaves out the
     * module it names, never every module below the aggregator's directory.
     */
    @Test
    void aFailedBuildLeavesOutTheCodeModulesTheRunExcludes() throws IOException {
        List<ReactorBuild.Module> modules = List.of(
                module("demo:parent:1", "pom.xml", "pom"),
                module("demo:app:1", "app/pom.xml", "jar"),
                module("demo:app-gen:1", "gen/pom.xml", "jar"));

        assertEquals(List.of(root.resolve("gen").toFile()), excluded("*-gen,demo:parent", modules));
    }
    /**
     * A module named by a POM file of its own that shares its directory with another is not one the full analysis
     * collects, so naming it leaves the directory in, and naming the module the directory's pom.xml builds leaves it out.
     */
    @Test
    void aVariantPomSharingItsDirectoryLeavesNothingOut() throws IOException {
        List<ReactorBuild.Module> modules = List.of(
                module("demo:tools:1", "tools/pom.xml", "jar"),
                module("demo:tools-java21:1", "tools/pom-java21.xml", "jar"));

        assertEquals(List.of(), excluded("*-java21", modules));
        assertEquals(List.of(root.resolve("tools").toFile()), excluded("demo:tools", modules));
    }
    /** the directories are compared as the reactor walk compares them, by real path, so a link shares what it links to */
    @Test
    void aVariantPomReachedThroughALinkSharesTheDirectoryItLinksTo() throws IOException {
        List<ReactorBuild.Module> modules = List.of(
                module("demo:tools:1", "tools/pom.xml", "jar"),
                module("demo:tools-java21:1", "tools-link/pom-java21.xml", "jar"));
        Files.delete(root.resolve("tools-link"));
        Files.createSymbolicLink(root.resolve("tools-link"), root.resolve("tools"));

        assertEquals(List.of(), excluded("*-java21", modules));
    }
    /**
     * A report from an older event spy names no POM file: its modules are still matched, only without the shared-directory
     * rule, so the run still leaves out what it excludes.
     */
    @Test
    void aReportWithoutPomFilesStillLeavesOutTheModulesTheRunExcludes() throws IOException {
        List<ReactorBuild.Module> modules = List.of(
                new ReactorBuild.Module("demo:parent:1", root.toString(), null, "pom", List.of(), List.of(), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY),
                new ReactorBuild.Module("demo:app:1", root.resolve("app").toString(), null, "jar", List.of(), List.of(), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY),
                new ReactorBuild.Module("demo:app-gen:1", root.resolve("gen").toString(), null, "jar", List.of(), List.of(), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY));

        assertEquals(List.of(root.resolve("gen").toFile()), excluded("*-gen,demo:parent", modules));
    }
    private List<File> excluded(String patterns, List<ReactorBuild.Module> modules) throws IOException {
        RunArgs args = new RunArgs();
        args.setExcludeProjects(patterns);
        return MavenProjects.excludedDirectories(new SystemStreamLog(), args, modules);
    }
    private ReactorBuild.Module module(String id, String pom, String packaging) throws IOException {
        Path file = root.resolve(pom);
        Files.createDirectories(file.getParent());
        return new ReactorBuild.Module(id, file.getParent().toString(), file.toString(), packaging, List.of(), List.of(), ModuleBuild.Result.SUCCEEDED, StringUtils.EMPTY);
    }
}
