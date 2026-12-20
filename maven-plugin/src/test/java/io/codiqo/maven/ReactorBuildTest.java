package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
                .map(result -> new CompileReport.ModuleBuild("demo:" + result.name() + ":1", tempDir.resolve(result.name()).toString(), tempDir.resolve(result.name()).resolve("pom.xml").toString(), "jar",
                        List.of(tempDir.resolve("src").toString(), tempDir.resolve("spec").toString()), List.of("demo:web:1", "demo:cli:1"), result,
                        "/demo/A.java:[1,2] cannot find symbol\n  symbol:   variable a\n"))
                .toList();
        CompileReport.write(written, report);

        assertEquals(written.stream().map(ReactorBuildTest::read).toList(), ReactorBuild.read(report));
    }
    @Test
    void readsAModuleWithNothingToList() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        CompileReport.write(List.of(new CompileReport.ModuleBuild("demo:root:1", tempDir.toString(), tempDir.resolve("pom.xml").toString(), "pom", List.of(), List.of(),
                CompileReport.Result.SUCCEEDED, StringUtils.EMPTY)), report);

        assertEquals(List.of(new ReactorBuild.Module("demo:root:1", tempDir.toString(), tempDir.resolve("pom.xml").toString(), "pom", List.of(), List.of(), ModuleBuild.Result.SUCCEEDED,
                StringUtils.EMPTY)), ReactorBuild.read(report));
    }
    /**
     * A module whose id, base directory or packaging another codiqo build's event spy wrote in another shape, blank, or
     * not at all, fails the read, which the failed build's source-only index survives, rather than the reader of the module.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "module.0.id=demo\nmodule.0.basedir=/demo\nmodule.0.packaging=jar\n",
            "module.0.id=demo:app:1\nmodule.0.packaging=jar\n",
            "module.0.id=demo:app:1\nmodule.0.basedir=/demo\n",
            "module.0.id=demo::1\nmodule.0.basedir=/demo\nmodule.0.packaging=jar\n",
            "module.0.id=demo:app:1\nmodule.0.basedir=\nmodule.0.packaging=jar\n",
            "module.0.id=:demo:app:1\nmodule.0.basedir=/demo\nmodule.0.packaging=jar\n",
            "module.0.id=demo:app:1\nmodule.0.basedir=/demo\nmodule.0.packaging=\\ \n" })
    void aModuleWithoutWhatItsReadersUseFailsTheRead(String module) throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        Files.writeString(report, "modules=1\n" + module + "module.0.inputs=\nmodule.0.downstream=\nmodule.0.result=SUCCEEDED\n", StandardCharsets.UTF_8);

        assertThrows(IllegalStateException.class, () -> ReactorBuild.read(report));
    }
    private static ReactorBuild.Module read(CompileReport.ModuleBuild module) {
        return new ReactorBuild.Module(module.getId(), module.getBasedir(), module.getPom(), module.getPackaging(), module.getInputs(), module.getDownstream(),
                ModuleBuild.Result.valueOf(module.getResult().name()), module.getCompilerMessages());
    }
}
