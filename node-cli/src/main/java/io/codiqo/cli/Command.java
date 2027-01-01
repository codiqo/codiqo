package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.exception.ExceptionUtils;

import lombok.experimental.UtilityClass;

/** A process of the commit's own toolchain, its output kept in a file. */
@UtilityClass
public class Command {
    public static final int TIMED_OUT = -1;
    /**
     * How the variables begin that are Codiqo's own: its API key, the key a hidden project's names are hashed with, and
     * every input of its GitLab template, the Maven settings with their passwords among them. An install, a test run and a
     * lint run scripts of the commit and of every package it depends on, and one of them that collects the environment
     * would take these with it. None of them needs one, unlike a registry's login, which stays.
     */
    private static final String OWN_VARIABLES = "CODIQO_";
    /** a sequence that tells a terminal to change the colour, to clear the line or to move on it, and any control character that is no white space */
    private static final Pattern UNPRINTABLE = Pattern.compile("\\N{ESCAPE}\\[[;?\\d]*[A-Za-z]|[\\p{Cntrl}&&\\S]");

    /**
     * The exit code, or {@link #TIMED_OUT} once the process and everything below it were stopped at the timeout. A
     * process whose parent has already ended, as one a script left in the background, is no longer below it and keeps
     * running.
     */
    public int run(File directory, Map<String, String> environment, Duration timeout, File output, List<String> command) throws IOException {
        FileUtils.forceMkdirParent(output);
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory).redirectErrorStream(true).redirectOutput(output);
        builder.environment().putAll(environment);
        builder.environment().keySet().removeIf(name -> Strings.CS.startsWith(name, OWN_VARIABLES));
        Process process = builder.start();
        process.getOutputStream().close();
        try {
            if (process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return process.exitValue();
            }
            return TIMED_OUT;
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            return ExceptionUtils.wrapAndThrow(err);
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }
    /** what a process wrote, as text to be compared and stored: without what only a terminal reads, and without a NUL, which the server's database cannot hold */
    public String printable(String written) {
        return UNPRINTABLE.matcher(written).replaceAll(StringUtils.EMPTY);
    }
}
