package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.UndeclaredThrowableException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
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
    void theCommitsProcessesGetNoVariableOfCodiqos(@TempDir File directory) throws Exception {
        File output = new File(directory, "out.log");
        Map<String, String> environment = Map.of("CODIQO_API_KEY", "key", "CODIQO_SOURCE_HASH_KEY", "key", "CODIQO_IN_SETTINGS_XML", "<password>", "NPM_TOKEN", "login");

        Command.run(directory, environment, Duration.ofSeconds(30), output, List.of("env"));

        Map<String, String> passed = FileUtils.readLines(output, StandardCharsets.UTF_8).stream()
                .filter(line -> environment.containsKey(StringUtils.substringBefore(line, "=")))
                .collect(Collectors.toMap(line -> StringUtils.substringBefore(line, "="), line -> StringUtils.substringAfter(line, "=")));
        assertEquals(Map.of("NPM_TOKEN", "login"), passed);
    }
}
