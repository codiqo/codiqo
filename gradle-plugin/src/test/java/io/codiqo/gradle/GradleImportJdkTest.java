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
 * The language server imports the build by running its Gradle again, which must run as the build's did: an old Gradle
 * whose build ran it on JDK 21 cannot start on the server's Java 25.
 */
class GradleImportJdkTest {
    @Test
    void theImportRunsGradleOnTheDaemonsJdkWithTheToolchainArgumentsItWasGiven() {
        AnalysisRequest request = new AnalysisRequest();
        request.setGradleJavaHome("/jdk-21");
        request.getGradleArguments().add("-Porg.gradle.java.installations.paths=/jdk-25");

        RunArgs args = AnalysisEngine.runArgs(request);

        assertEquals(new File("/jdk-21"), args.getGradleJavaHome());
        assertEquals(List.of("-Porg.gradle.java.installations.paths=/jdk-25"), args.getGradleArguments());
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
