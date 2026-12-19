package io.codiqo.jdtls;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.SystemUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.util.concurrent.Uninterruptibles;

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
     * jcmd starts without the JVM option variables, so the line quoting them is never part of the dump; the check
     * bites wherever the build sets one of them, as a CI job with an APM agent does
     */
    @Test
    void theJvmOptionVariablesAreNotQuoted() throws Exception {
        String dump = JdtLspProcess.threadDump(JCMD, ProcessHandle.current().pid(), TIMEOUT);

        assertFalse(Strings.CS.contains(dump, "Picked up"), dump);
    }
    /** an Eclipse job names its worker thread, and a job named after a project can hold any character */
    @Test
    void aThreadNameOutsideAsciiIsPrintedAsItIs() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        Thread named = new Thread(() -> Uninterruptibles.awaitUninterruptibly(done), "Worker-1: Building Projekt-Ünïcødé-тест");
        named.setDaemon(true);
        named.start();
        try {
            String dump = JdtLspProcess.threadDump(JCMD, ProcessHandle.current().pid(), TIMEOUT);

            assertTrue(Strings.CS.contains(dump, "Projekt-Ünïcødé-тест"), dump);
        } finally {
            done.countDown();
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
