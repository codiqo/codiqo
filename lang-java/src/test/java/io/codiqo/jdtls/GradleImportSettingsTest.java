package io.codiqo.jdtls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.File;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.codiqo.api.RunArgs;

/**
 * java.import.gradle as the server reads it: java.home and arguments, nested under it. On Java 25, which the server
 * runs on, Gradle 8.14.1 does not start, so a build whose Gradle ran on an older JDK must be imported on that JDK.
 */
class GradleImportSettingsTest {
    @Test
    void theImportRunsGradleOnTheJdkAndWithTheArgumentsTheBuildRanItWith() {
        RunArgs args = new RunArgs();
        args.setGradleJavaHome(new File("/jdk-21"));
        args.getGradleArguments().add("-Porg.gradle.java.installations.paths=/jdk-25");

        Map<String, Object> gradle = JdtLspClient.gradleImport(args, true);

        assertEquals(Map.of("home", new File("/jdk-21").getAbsolutePath()), gradle.get("java"));
        assertEquals(List.of("-Porg.gradle.java.installations.paths=/jdk-25"), gradle.get("arguments"));
        assertEquals(true, gradle.get("enabled"));
    }
    @Test
    void withoutABuildJdkTheServerRunsGradleOnItsOwn() {
        Map<String, Object> gradle = JdtLspClient.gradleImport(new RunArgs(), false);

        assertFalse(gradle.containsKey("java"));
        assertEquals(List.of(), gradle.get("arguments"));
        assertEquals(false, gradle.get("enabled"));
    }
}
