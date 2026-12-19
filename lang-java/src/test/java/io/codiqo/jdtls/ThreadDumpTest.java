package io.codiqo.jdtls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.SystemUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Maps;

/** the threads of a running JVM as the jcmd beside its java prints them, which the import logs when it runs long */
class ThreadDumpTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Path JCMD = SystemUtils.getJavaHome().toPath().resolve("bin").resolve(SystemUtils.IS_OS_WINDOWS ? "jcmd.exe" : "jcmd");

    @TempDir
    Path tempDir;

    @Test
    void theThreadsOfARunningJvmArePrintedWithTheirStacks() throws Exception {
        String dump = JdtLspProcess.threadDump(JCMD, ProcessHandle.current().pid(), TIMEOUT);

        assertTrue(Strings.CS.contains(dump, "Full thread dump"), dump);
        assertTrue(Strings.CS.contains(dump, "theThreadsOfARunningJvmArePrintedWithTheirStacks"), dump);
    }
    /**
     * the line quoting a JVM option variable is never part of the dump; this check bites only where the build sets one
     * of them, as a CI job with an APM agent does, and the removal itself is pinned below
     */
    @Test
    void theJvmOptionVariablesAreNotQuoted() throws Exception {
        String dump = JdtLspProcess.threadDump(JCMD, ProcessHandle.current().pid(), TIMEOUT);

        assertFalse(Strings.CS.contains(dump, "Picked up"), dump);
    }
    /** a Windows environment reads a variable's name in any case, so each spelling is removed */
    @Test
    void theJvmOptionVariablesAreRemovedInAnyCase() {
        Map<String, String> environment = Maps.newHashMap(Map.of(
                "Java_Tool_Options", "-Dapi.key=secret",
                "_java_options", "-Dapi.key=secret",
                "JDK_JAVA_OPTIONS", "-Dapi.key=secret",
                "PATH", "/usr/bin"));

        JdtLspProcess.removeJvmOptionVariables(environment);

        assertEquals(Map.of("PATH", "/usr/bin"), environment);
    }
    /**
     * an Eclipse job names its worker thread, and a job named after a project can hold any character: the test's own
     * thread carries such a name while it waits for jcmd
     */
    @Test
    void aThreadNameOutsideAsciiIsPrintedAsItIs() throws Exception {
        String name = Thread.currentThread().getName();
        Thread.currentThread().setName("Worker-1: Building Projekt-Ünïcødé-тест");
        try {
            String dump = JdtLspProcess.threadDump(JCMD, ProcessHandle.current().pid(), TIMEOUT);

            assertTrue(Strings.CS.contains(dump, "Projekt-Ünïcødé-тест"), dump);
        } finally {
            Thread.currentThread().setName(name);
        }
    }
    @Test
    void aProcessThatIsGoneIsReportedWithWhatJcmdSaid() throws Exception {
        Process gone = new ProcessBuilder(SystemUtils.getJavaHome().toPath().resolve("bin").resolve("java").toString(), "-version").start();
        gone.waitFor();

        IOException err = assertThrows(IOException.class, () -> JdtLspProcess.threadDump(JCMD, gone.pid(), TIMEOUT));

        assertTrue(Strings.CS.contains(err.getMessage(), "exited with"), err.getMessage());
    }
    /** a runtime image linked without jdk.jcmd has no jcmd beside its java */
    @Test
    void aJdkWithoutJcmdIsReported() {
        assertThrows(IOException.class, () -> JdtLspProcess.threadDump(tempDir.resolve("jcmd"), ProcessHandle.current().pid(), TIMEOUT));
    }
}
