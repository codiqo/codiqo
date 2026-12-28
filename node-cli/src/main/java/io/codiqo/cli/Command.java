package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;

import lombok.experimental.UtilityClass;

/** A process of the commit's own toolchain, its output kept in a file. */
@UtilityClass
public class Command {
    public static final int TIMED_OUT = -1;

    /** the exit code, or {@link #TIMED_OUT} once the process and everything it started were stopped at the timeout */
    public int run(File directory, Map<String, String> environment, Duration timeout, File output, List<String> command) throws IOException {
        FileUtils.forceMkdirParent(output);
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory).redirectErrorStream(true).redirectOutput(output);
        builder.environment().putAll(environment);
        Process process = builder.start();
        process.getOutputStream().close();
        for (;;) {
            try {
                if (process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    return process.exitValue();
                }
                return TIMED_OUT;
            } catch (InterruptedException err) {
                ExceptionUtils.wrapAndThrow(err);
            } finally {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
