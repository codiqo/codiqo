package io.codiqo.cli;

import java.io.File;
import java.util.Optional;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import io.codiqo.api.PackageProjectSpec;
import io.codiqo.core.typescript.TypeScriptLanguageSpec;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import tools.jackson.databind.JsonNode;

/** One package of the workspace: a tracked {@code package.json} and the files below it no deeper package holds. */
@Getter
@RequiredArgsConstructor
@EqualsAndHashCode(of = "baseDirectory")
@ToString(of = "id")
public class WorkspacePackage implements PackageProjectSpec {
    public static final String VITEST = "vitest";
    public static final String JEST = "jest";

    /** its directory from the root of the work tree, which is unique where a name may be missing or repeated */
    private final String id;
    private final File baseDirectory;
    private final File workTree;
    private final JsonNode manifest;
    /** where the package's test run and its linter write, outside the work tree and kept after it is gone */
    private final File reports;

    @Override
    public String getId() {
        return id;
    }
    @Override
    public File getBaseDirectory() {
        return baseDirectory;
    }
    @Override
    public String getName() {
        return manifest.path("name").asString(id);
    }
    @Override
    public String getDescription() {
        return manifest.path("description").asString(StringUtils.EMPTY);
    }
    @Override
    public String getVersion() {
        return manifest.path("version").asString(StringUtils.EMPTY);
    }
    @Override
    public File getOutputDirectory() {
        return reports;
    }
    @Override
    public Optional<File> coverage() {
        return Optional.of(new File(coverageDirectory(), "coverage-final.json")).filter(File::isFile);
    }
    /** the one its script names: the options it passes, and a runner it reaches through another script, are not followed */
    public Optional<String> testRunner() {
        String script = manifest.at("/scripts/test").asString(StringUtils.EMPTY);
        return Stream.of(VITEST, JEST).filter(name -> Strings.CS.contains(script, name)).findFirst();
    }
    /** a directory of its own, since Vitest empties it before it starts, the log and the results of the run included */
    public File coverageDirectory() {
        return new File(reports, "coverage");
    }
    /** what the package's test runner reports, in Jest's JSON */
    public File testResults() {
        return new File(reports, "results.json");
    }
    @Override
    public Optional<File> lintReport() {
        return Optional.of(new File(reports, "eslint.json")).filter(File::isFile);
    }
    @Override
    public boolean isTestResource(File destination) {
        return TypeScriptLanguageSpec.isTest(workTree.toPath().relativize(destination.toPath()));
    }
}
