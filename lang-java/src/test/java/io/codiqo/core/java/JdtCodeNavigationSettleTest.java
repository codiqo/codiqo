package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.Lsp4jQuery;

/** what a name that resolves to nothing is answered with, right after the import and long after it */
class JdtCodeNavigationSettleTest {
    private static final String ORDERS = """
            package com.example;

            public class Orders {
                public void cancel(String order) {
                }
            }
            """;
    private static final String PATH = "src/main/java/com/example/Orders.java";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final CompletableFuture<List<? extends Location>> NOTHING = CompletableFuture.completedFuture(List.of());

    @TempDir
    Path root;

    /** jdt.ls answers no declaration for a name it resolves a moment later, while it still configures the projects */
    @Test
    void aNameAskedRightAfterTheImportIsAskedAgainUntilItResolves() throws Exception {
        Path file = Files.createDirectories(root.resolve(PATH).getParent()).resolve("Orders.java");
        Files.writeString(file, ORDERS);
        Position at = new Position(3, 16);
        CompletableFuture<List<? extends Location>> declared = CompletableFuture.completedFuture(List.of(new Location(file.toUri().toString(), new Range(at, at))));

        Lsp4jQuery jdt = mock(Lsp4jQuery.class);
        when(jdt.definition(any())).thenReturn(NOTHING, NOTHING, declared);
        JdtCodeNavigation navigation = new JdtCodeNavigation(jdt, root, TIMEOUT, new ReentrantReadWriteLock().readLock(), Instant.now());

        assertEquals(List.of(PATH + ":4"), navigation.definitions(PATH, 4, "cancel").getPlaces().stream().map(JdtCodeNavigationSettleTest::place).toList());
        verify(jdt, times(3)).definition(any());
    }
    /** past that moment a name that resolves to nothing is the agent's to grep, without asking again */
    @Test
    void aNameThatResolvesToNothingLongAfterTheImportIsLeftToGrepAtOnce() throws Exception {
        Files.writeString(Files.createDirectories(root.resolve(PATH).getParent()).resolve("Orders.java"), ORDERS);

        Lsp4jQuery jdt = mock(Lsp4jQuery.class);
        when(jdt.definition(any())).thenReturn(NOTHING);
        JdtCodeNavigation navigation = new JdtCodeNavigation(jdt, root, TIMEOUT, new ReentrantReadWriteLock().readLock(), Instant.EPOCH);

        assertThrows(IllegalArgumentException.class, () -> navigation.definitions(PATH, 4, "cancel"));
        verify(jdt, times(1)).definition(any());
    }
    private static String place(CodeReference reference) {
        return reference.getPlace() + ":" + reference.getLine();
    }
}
