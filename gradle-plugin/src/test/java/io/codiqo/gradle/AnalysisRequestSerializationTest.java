package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.gradle.model.AnalysisRequest;
import io.codiqo.gradle.model.DependencyData;
import io.codiqo.gradle.model.ModuleBuildData;
import io.codiqo.gradle.model.ModuleData;
import io.codiqo.submit.outcome.ModuleBuild;

/**
 * The analysis task pipes the collected model to the forked analysis JVM as JSON, so a field Jackson cannot map breaks
 * every Gradle analysis at fork time rather than at compile time. Round-tripping a fully populated request keeps that
 * failure in the build.
 */
class AnalysisRequestSerializationTest {
    @Test
    void populatedRequestSurvivesTheRoundTripToTheWorker() throws Exception {
        AnalysisRequest request = populatedRequest();

        ObjectMapper mapper = new ObjectMapper();
        AnalysisRequest restored = mapper.readValue(mapper.writeValueAsBytes(request), AnalysisRequest.class);

        assertEquals(request, restored);
        assertEquals("8g", restored.getAnalysisMaxHeap());
        assertEquals(request.getSettings(), restored.getSettings(), "the settings reach the worker as they were given");
        assertEquals(1, restored.getModules().size());
        assertEquals(List.of("/p/src/main/java"), restored.getModules().iterator().next().getCompileSourceRoots());
        DependencyData dependency = restored.getModules().iterator().next().getDependencies().iterator().next();
        assertEquals("compileClasspath", dependency.getScope());
        assertEquals(Boolean.TRUE, dependency.getTransitive(), "how the module uses a dependency reaches the worker");

        ModuleBuildData build = restored.getModuleBuilds().iterator().next();
        assertEquals(ModuleBuild.Result.FAILED, build.getResult(), "how each project built reaches the worker");
        assertTrue(build.isParent(), "and whether its files configure other projects");
        assertEquals(List.of("Compilation failed; see the compiler output below."), build.getCompilerOutputs());
    }
    private static AnalysisRequest populatedRequest() {
        DependencyData dependency = new DependencyData();
        dependency.setGroupId("org.apache.commons");
        dependency.setArtifactId("commons-lang3");
        dependency.setVersion("3.20.0");
        dependency.setType("jar");
        dependency.setClassifier("sources");
        dependency.setFilePath("/repo/commons-lang3-3.20.0.jar");
        dependency.setCoordinate("org.apache.commons:commons-lang3:jar:3.20.0");
        dependency.setScope("compileClasspath");
        dependency.setTransitive(true);

        ModuleData module = new ModuleData();
        module.setId(":app");
        module.setGroupId("io.codiqo");
        module.setArtifactId("app");
        module.setVersion("1.0");
        module.setPackaging("jar");
        module.setDescription("a module");
        module.setBaseDirectory("/p");
        module.setOutputDirectory("/p/build/classes/java/main");
        module.setCoveragePath("/p/build/jacoco/codiqo.exec");
        module.getCompileSourceRoots().add("/p/src/main/java");
        module.getTestCompileSourceRoots().add("/p/src/test/java");
        module.getTestReportDirectories().add("/p/build/test-results/test");
        module.getTestRecordDirectories().add("/p/build/tmp/test/codiqo-test-records");
        module.getCompileClasspathElements().add("/repo/commons-lang3-3.20.0.jar");
        module.getTestClasspathElements().add("/repo/junit-jupiter.jar");
        module.getDependencies().add(dependency);

        ModuleBuildData build = new ModuleBuildData();
        build.setId(":app");
        build.setBaseDirectory("/p");
        build.setParent(true);
        build.setResult(ModuleBuild.Result.FAILED);
        build.getInputs().add("/p/src/main/java");
        build.getDownstream().add(":web");
        build.getCompilerOutputs().add("Compilation failed; see the compiler output below.");

        AnalysisRequest toReturn = new AnalysisRequest();
        toReturn.getModuleBuilds().add(build);
        toReturn.setRootDir("/p");
        toReturn.setRootCode("io.codiqo:app");
        toReturn.setRootName("app");
        toReturn.setGradleVersion("9.4.1");
        toReturn.setCommitId("abc123");
        toReturn.setAnalysisMaxHeap("8g");
        toReturn.getSettings().put("codiqo.outputDirectory", "/p/build/codiqo");
        toReturn.getSettings().put("codiqo.javaHome", "/jdk");
        toReturn.getSettings().put("codiqo.excludeProjects", ":docs");
        toReturn.getSettings().put("codiqo.importTimeoutMinutes", "15");
        toReturn.setBuildFailureDetail(":app:compileJava: Execution failed for task ':app:compileJava'.");
        toReturn.setBuildFailureCategory(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE);
        toReturn.setCompilerCrash("App.java:4: error: An unhandled exception was thrown by the Error Prone static analysis plugin.");
        toReturn.setGradleJavaHome("/jdk-21");
        toReturn.getGradleArguments().add("-Porg.gradle.java.installations.paths=/jdk-25");
        toReturn.getModules().add(module);
        return toReturn;
    }
}
