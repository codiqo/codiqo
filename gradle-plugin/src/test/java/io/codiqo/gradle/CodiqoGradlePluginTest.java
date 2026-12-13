package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.SystemUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodiqoGradlePluginTest {
    /** a class file starts with its magic number (4 bytes) and minor version (2 bytes), then its major version */
    private static final int BYTES_BEFORE_MAJOR_VERSION = 6;

    /** a class file's major version is its Java feature release plus 44 (Java 25 writes 69) */
    private static final int MAJOR_VERSION_OFFSET = 44;

    @TempDir
    Path tempDir;

    @Test
    void theAnalysisFloorIsTheReleaseTheWorkerIsCompiledFor() throws IOException {
        try (DataInputStream in = new DataInputStream(CodiqoAnalysisWorkerMain.class.getResourceAsStream(CodiqoAnalysisWorkerMain.class.getSimpleName() + ".class"))) {
            in.skipNBytes(BYTES_BEFORE_MAJOR_VERSION);

            assertEquals(CodiqoGradlePlugin.ANALYSIS_MIN_JAVA, in.readUnsignedShort() - MAJOR_VERSION_OFFSET);
        }
    }
    @Test
    void aJavaHomeOlderThanTheAnalysisIsRefusedBeforeTheBuild() throws IOException {
        Path home = tempDir.resolve("jdk-21");
        Path java = Files.createDirectories(home.resolve("bin")).resolve("java");
        Files.writeString(java, """
                #!/bin/sh
                echo 'Property settings:' >&2
                echo '    java.home = %s' >&2
                echo '    java.specification.version = 21' >&2
                echo '    java.version = 21.0.13' >&2
                """.formatted(home), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));

        IOException err = assertThrows(IOException.class, () -> CodiqoGradlePlugin.requireAnalysisJdk(Map.of(GradleSettings.JAVA_HOME, home.toString())));

        assertTrue(Strings.CS.contains(err.getMessage(), "codiqo.javaHome is Java 21"), err.getMessage());
    }
    @Test
    void theJdkRunningGradleRunsTheAnalysis() {
        assertDoesNotThrow(() -> CodiqoGradlePlugin.requireAnalysisJdk(Map.of(GradleSettings.JAVA_HOME, SystemUtils.getJavaHome().getAbsolutePath())));
    }
}
