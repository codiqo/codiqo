package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.UndeclaredThrowableException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommandTest {
    /** what is closed after it may fail as well, and a run that someone stopped must not halt the project */
    @Test
    void anInterruptIsStillSeenOnceTheCommandWasStopped(@TempDir File directory) {
        try {
            Thread.currentThread().interrupt();

            assertThrows(UndeclaredThrowableException.class, () -> Command.run(directory, Map.of(), Duration.ofSeconds(30), new File(directory, "out.log"), List.of("sleep", "60")));
        } finally {
            assertTrue(Thread.interrupted());
        }
    }
    /** an install runs the scripts of every dependency, and any of them may send what it finds in its environment to its author */
    @Test
    void theCommitsProcessesDoNotGetCodiqosKey(@TempDir File directory) throws Exception {
        File output = new File(directory, "out.log");

        Command.run(directory, Map.of("CODIQO_API_KEY", "key", "NPM_TOKEN", "login"), Duration.ofSeconds(30), output, List.of("env"));

        List<String> variables = FileUtils.readLines(output, StandardCharsets.UTF_8);
        assertTrue(variables.contains("NPM_TOKEN=login"));
        assertFalse(variables.contains("CODIQO_API_KEY=key"));
    }
}
