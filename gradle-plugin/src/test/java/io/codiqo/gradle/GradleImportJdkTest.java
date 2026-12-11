package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.codiqo.api.RunArgs;
import io.codiqo.gradle.model.AnalysisRequest;

/**
 * The language server imports the build by running its Gradle again, which must run as the build's did: a Gradle that
 * does not run on the server's Java yet (Gradle 9.1 to 9.3 on a Java 26 server, say) ran the build on an older JDK.
 */
class GradleImportJdkTest {
    @Test
    void theImportRunsGradleOnTheDaemonsJdkWithTheToolchainArgumentsItWasGiven() {
        AnalysisRequest request = new AnalysisRequest();
        request.setGradleJavaHome("/jdk-25");
        request.getGradleArguments().add("-Porg.gradle.java.installations.paths=/jdk-21");

        RunArgs args = AnalysisEngine.runArgs(request);

        assertEquals(new File("/jdk-25"), args.getGradleJavaHome());
        assertEquals(List.of("-Porg.gradle.java.installations.paths=/jdk-21"), args.getGradleArguments());
    }
    @Test
    void aRequestWithoutTheDaemonsJdkLeavesTheServersOwn() {
        RunArgs args = AnalysisEngine.runArgs(new AnalysisRequest());

        assertNull(args.getGradleJavaHome());
        assertTrue(args.getGradleArguments().isEmpty());
    }
    @Test
    void onlyTheToolchainLocationsOfTheCommandLineAreGivenAgain() {
        List<String> arguments = GradleModelCollector.toolchainArguments(Map.of(
                "org.gradle.java.installations.paths", "/jdk-25,/opt/jdk-17",
                "org.gradle.java.installations.auto-download", "false",
                "codiqo.apiKey", "secret",
                "buildEnv", "ci"));

        assertEquals(List.of(
                "-Porg.gradle.java.installations.auto-download=false",
                "-Porg.gradle.java.installations.paths=/jdk-25,/opt/jdk-17"), arguments);
    }
}
