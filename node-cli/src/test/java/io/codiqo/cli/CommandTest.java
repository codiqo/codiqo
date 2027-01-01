package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.UndeclaredThrowableException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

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
}
