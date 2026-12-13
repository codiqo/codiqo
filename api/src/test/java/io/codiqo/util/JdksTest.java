package io.codiqo.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the fake JDKs are shell scripts")
class JdksTest {
    private static final String SETTING = "codiqo.javaHome";

    /** an unchanged launcher is asked once, and a JDK reinstalled in place, as a Gradle daemon outlives, is asked again */
    @Test
    void aHomeIsAskedAgainOnceItsLauncherChanged(@TempDir Path home) throws IOException {
        Path probes = home.resolve("probes");
        jdk(home, "21", "21.0.13", probes);
        assertEquals("21.0.13", Jdks.probe(SETTING, home.toFile()).getVersion());
        assertEquals("21.0.13", Jdks.probe(SETTING, home.toFile()).getVersion());
        assertEquals(1, Files.readAllLines(probes, StandardCharsets.UTF_8).size(), "an unchanged launcher is answered from what it reported");

        jdk(home, "25", "25.0.2", probes);
        assertEquals(25, Jdks.probe(SETTING, home.toFile()).getFeature());
    }
    /** a home that is a link (Homebrew's opt, SDKMAN's current) is the JDK it links to now */
    @Test
    void aHomeLinkedToAnotherJdkIsThatJdk(@TempDir Path directory) throws IOException {
        Path older = jdk(directory.resolve("21"), "21", "21.0.13", directory.resolve("probes"));
        Path newer = jdk(directory.resolve("25"), "25", "25.0.2", directory.resolve("probes"));
        Path current = Files.createSymbolicLink(directory.resolve("current"), older);
        assertEquals(21, Jdks.probe(SETTING, current.toFile()).getFeature());

        Files.delete(current);
        Files.createSymbolicLink(current, newer);
        assertEquals(25, Jdks.probe(SETTING, current.toFile()).getFeature());
    }
    /** what identifies the JDK is kept, and none of what depends on how or where its JVM was started */
    @Test
    void keepsTheIdentityOfTheJdkAlone(@TempDir Path home) throws IOException {
        jdk(home, "21", "21.0.13", home.resolve("probes"));
        assertEquals(Map.of(
                "java.home", home.toString(),
                "java.specification.version", "21",
                "java.version", "21.0.13",
                "java.vendor", "Eclipse Adoptium",
                "java.runtime.version", "21.0.13+7-LTS"),
                Jdks.probe(SETTING, home.toFile()).getIdentity());
    }
    /** a fake JDK whose bin/java prints its settings as -XshowSettings:properties does, and counts each time it runs */
    private static Path jdk(Path home, String specificationVersion, String version, Path probes) throws IOException {
        Path java = Files.createDirectories(home.resolve("bin")).resolve("java");
        Files.writeString(java, """
                #!/bin/sh
                echo probe >> '%s'
                echo 'Property settings:' >&2
                echo '    java.class.path = ' >&2
                echo '    java.home = %s' >&2
                echo '    java.io.tmpdir = /tmp/probe' >&2
                echo '    java.library.path = /usr/java/packages/lib' >&2
                echo '        /usr/lib64' >&2
                echo '    java.runtime.version = %s+7-LTS' >&2
                echo '    java.specification.version = %s' >&2
                echo '    java.vendor = Eclipse Adoptium' >&2
                echo '    java.version = %s' >&2
                echo '    os.name = Linux' >&2
                echo '    user.name = runner' >&2
                """.formatted(probes, home, version, specificationVersion, version), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        return home;
    }
}
