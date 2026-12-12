package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.maven.eventspy.CompileReport;
import io.codiqo.submit.outcome.ModuleBuild;

class ReactorBuildTest {
    @TempDir
    Path tempDir;

    /** the plugin reads, with a reader of its own, what the fork's event spy writes: every result, by its name */
    @Test
    void readsWhatTheEventSpyWrites() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        List<CompileReport.ModuleBuild> written = Arrays.stream(CompileReport.Result.values())
                .map(result -> new CompileReport.ModuleBuild("demo:" + result.name() + ":1", tempDir.resolve(result.name()).toString(), "jar",
                        List.of(tempDir.resolve("src").toString(), tempDir.resolve("spec").toString()), List.of("demo:web:1", "demo:cli:1"), result,
                        "/demo/A.java:[1,2] cannot find symbol\n  symbol:   variable a\n"))
                .toList();
        CompileReport.write(written, report);

        assertEquals(written.stream().map(ReactorBuildTest::read).toList(), ReactorBuild.read(report));
    }
    @Test
    void readsAModuleWithNothingToList() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        CompileReport.write(List.of(new CompileReport.ModuleBuild("demo:root:1", tempDir.toString(), "pom", List.of(), List.of(),
                CompileReport.Result.SUCCEEDED, StringUtils.EMPTY)), report);

        assertEquals(List.of(new ReactorBuild.Module("demo:root:1", tempDir.toString(), "pom", List.of(), List.of(), ModuleBuild.Result.SUCCEEDED,
                StringUtils.EMPTY)), ReactorBuild.read(report));
    }
    private static ReactorBuild.Module read(CompileReport.ModuleBuild module) {
        return new ReactorBuild.Module(module.getId(), module.getBasedir(), module.getPackaging(), module.getInputs(), module.getDownstream(),
                ModuleBuild.Result.valueOf(module.getResult().name()), module.getCompilerMessages());
    }
}
