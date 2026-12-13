package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.commons.lang3.Strings;

import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.ProjectBuildingRequest;
import org.eclipse.aether.DefaultRepositoryCache;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenBuildingRequestTest {
    /**
     * One class of each module that runs inside the fork, read as a resource by name: the test agent reaches this module
     * through codiqo-api, which it does not declare.
     */
    private static final List<String> FORK_SIDE_CLASSES = List.of(
            "io/codiqo/testagent/TestAgent.class",
            "io/codiqo/maven/eventspy/BuildProgressEventSpy.class",
            "io/codiqo/maven/coverage/UninstrumentedModuleGuard.class",
            "io/codiqo/maven/surefire/JUnitTimeoutInjector.class",
            "io/codiqo/maven/timemachine/SnapshotWithMetadata.class");

    /** a class file starts with its magic number (4 bytes) and minor version (2 bytes), then its major version */
    private static final int BYTES_BEFORE_MAJOR_VERSION = 6;

    /** a class file's major version is its Java feature release plus 44 (Java 21 writes 65) */
    private static final int MAJOR_VERSION_OFFSET = 44;

    @TempDir
    Path analyzedRoot;

    @Test
    void pinReplacesMultiModuleProjectDirectoryAndKeepsOtherProperties() {
        Properties systemProperties = new Properties();
        systemProperties.setProperty("maven.multiModuleProjectDirectory", "/host/root");
        systemProperties.setProperty("os.detected.name", "osx");

        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setSystemProperties(systemProperties);

        Maven.pinMultiModuleProjectDirectory(request, analyzedRoot.toFile());
        assertEquals(analyzedRoot.toFile().getAbsolutePath(), request.getSystemProperties().getProperty("maven.multiModuleProjectDirectory"));
        assertEquals("osx", request.getSystemProperties().getProperty("os.detected.name"));
        assertEquals("/host/root", systemProperties.getProperty("maven.multiModuleProjectDirectory"));
    }
    /**
     * every value that identifies the JDK, as it reports them, never the path it was named by (Homebrew's opt/openjdk@21
     * only links bin/java), on the project's model and on the repository session that builds its dependencies' POMs
     */
    @Test
    void pinJdkTakesTheVersionAndHomeTheForkJdkReports(@TempDir Path javaHome) throws IOException {
        Path real = jdk(javaHome, "21", "21.0.13");
        Properties systemProperties = new Properties();
        systemProperties.setProperty("java.version", "25.0.5");
        systemProperties.setProperty("java.vendor", "Oracle Corporation");
        systemProperties.setProperty("java.vendor.version", "Oracle-25.0.5");
        systemProperties.setProperty("java.io.tmpdir", "/tmp/host");
        systemProperties.setProperty("os.detected.name", "osx");

        DefaultRepositorySystemSession session = new DefaultRepositorySystemSession(handler -> false);
        session.setSystemProperties(Map.of("java.version", "25.0.5", "java.vendor", "Oracle Corporation", "java.vendor.version", "Oracle-25.0.5", "os.name", "Mac OS X"));
        session.setCache(new DefaultRepositoryCache());

        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setSystemProperties(systemProperties);
        request.setRepositorySession(session);

        Maven.pinJdk(request, javaHome.toFile());
        assertEquals("21.0.13", request.getSystemProperties().getProperty("java.version"));
        assertEquals("21", request.getSystemProperties().getProperty("java.specification.version"));
        assertEquals(real.toFile().getAbsolutePath(), request.getSystemProperties().getProperty("java.home"));
        assertEquals("osx", request.getSystemProperties().getProperty("os.detected.name"));
        assertEquals("25.0.5", systemProperties.getProperty("java.version"));

        assertEquals("Eclipse Adoptium", request.getSystemProperties().getProperty("java.vendor"), "a <property> profile can activate on any of them");
        assertEquals("21.0.13+7-LTS", request.getSystemProperties().getProperty("java.runtime.version"));
        assertEquals("/tmp/host", request.getSystemProperties().getProperty("java.io.tmpdir"), "how the probe's JVM was started is not the fork's");
        assertNull(request.getSystemProperties().getProperty("java.library.path"));
        assertNull(request.getSystemProperties().getProperty("java.vendor.version"), "an identity the fork's JDK does not report is not the host's either");

        assertEquals(javaHome.toFile().getAbsolutePath(), request.getSystemProperties().getProperty("env.JAVA_HOME"));

        assertEquals("21.0.13", request.getRepositorySession().getSystemProperties().get("java.version"));
        assertEquals(real.toFile().getAbsolutePath(), request.getRepositorySession().getSystemProperties().get("java.home"));
        assertEquals("Mac OS X", request.getRepositorySession().getSystemProperties().get("os.name"));
        assertEquals("Eclipse Adoptium", request.getRepositorySession().getSystemProperties().get("java.vendor"));
        assertNull(request.getRepositorySession().getSystemProperties().get("java.vendor.version"));
        assertEquals("25.0.5", session.getSystemProperties().get("java.version"));
        assertNotSame(session.getCache(), request.getRepositorySession().getCache());
    }
    @Test
    void pinJdkRefusesAHomeThatIsNoJdk(@TempDir Path javaHome) {
        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();

        assertThrows(IOException.class, () -> Maven.pinJdk(request, javaHome.toFile()));
    }
    /** a fork on an older JDK would not load codiqo's extensions, and its failure would be scored as the author's */
    @Test
    void aForkJdkOlderThanCodiqosExtensionsIsRefused(@TempDir Path javaHome) throws IOException {
        jdk(javaHome, "17", "17.0.17");

        IOException err = assertThrows(IOException.class, () -> Maven.requireForkJdk(javaHome.toFile()));

        assertTrue(Strings.CS.contains(err.getMessage(), "codiqo.javaHome is Java 17"), err.getMessage());
    }
    @Test
    void aForkJdkCodiqosExtensionsLoadOnIsAccepted(@TempDir Path javaHome) throws IOException {
        jdk(javaHome, "21", "21.0.13");

        assertDoesNotThrow(() -> Maven.requireForkJdk(javaHome.toFile()));
    }
    @Test
    void theForkFloorIsTheReleaseEveryForkSideModuleIsCompiledFor() throws IOException {
        for (String forkSide : FORK_SIDE_CLASSES) {
            try (DataInputStream in = new DataInputStream(Maven.class.getClassLoader().getResourceAsStream(forkSide))) {
                in.skipNBytes(BYTES_BEFORE_MAJOR_VERSION);

                assertEquals(Maven.FORK_MIN_JAVA, in.readUnsignedShort() - MAJOR_VERSION_OFFSET, forkSide);
            }
        }
    }
    /** a JDK home whose bin/java prints its settings to the error stream, as -XshowSettings:properties does */
    /**
     * a fork whose JVM could not start is the machine's failure only when the fork JDK refuses the options codiqo gave
     * it on their own; a word holding a quote is left out, since Maven's launchers disagree on what it holds
     */
    @Test
    void refusesForkOptionsOnlyWhenTheForkJdkDoesNotStartOnThem(@TempDir Path javaHome) throws IOException {
        jdk(javaHome, "21", "21.0.13");
        assertTrue(Maven.refusesForkOptions(javaHome.toFile(), "-Xmx2g --sun-misc-unsafe-memory-access=allow"));
        assertFalse(Maven.refusesForkOptions(javaHome.toFile(), "-Xmx2g -Dcodiqo.flag=on"));
        assertFalse(Maven.refusesForkOptions(javaHome.toFile(), null), "without options, a broken start is the commit's .mvn/jvm.config");
        assertFalse(Maven.refusesForkOptions(javaHome.toFile(), "-Xmx2g -Dmaven.repo.local=\"/home/ci user/.m2/repository\""));
        assertFalse(Maven.refusesForkOptions(javaHome.toFile(), "-Dargs=\"x --sun-misc-unsafe-memory-access=allow y\""), "an option inside a quoted value is not one");
        assertTrue(Maven.refusesForkOptions(javaHome.toFile(), "-Dfoo='a b c' --sun-misc-unsafe-memory-access=allow"), "the words after the quoted value still count");
    }
    private static Path jdk(Path home, String specificationVersion, String version) throws IOException {
        Path toReturn = home.resolve("real-jdk");
        Path java = Files.createDirectories(home.resolve("bin")).resolve("java");
        Files.writeString(java, """
                #!/bin/sh
                for argument in "$@"; do
                    case "$argument" in
                        --sun-misc-unsafe-memory-access=*)
                            echo "Unrecognized option: $argument" >&2
                            echo 'Error: Could not create the Java Virtual Machine.' >&2
                            exit 1;;
                        *'"'*)
                            echo "Error: Could not find or load main class $argument" >&2
                            exit 1;;
                    esac
                done
                echo 'Property settings:' >&2
                echo '    java.home = %s' >&2
                echo '    java.specification.version = %s' >&2
                echo '    java.version = %s' >&2
                echo '    java.version.date = 2026-10-20' >&2
                echo '    java.vendor = Eclipse Adoptium' >&2
                echo '    java.runtime.version = %s+7-LTS' >&2
                echo '    java.library.path = /usr/java/packages/lib' >&2
                echo '        /usr/lib64' >&2
                echo '    java.io.tmpdir = /tmp/probe' >&2
                """.formatted(toReturn, specificationVersion, version, version), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path javac = Files.createDirectories(toReturn.resolve("bin")).resolve("javac");
        Files.writeString(javac, "#!/bin/sh\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(javac, PosixFilePermissions.fromString("rwxr-xr-x"));
        return toReturn;
    }
}
