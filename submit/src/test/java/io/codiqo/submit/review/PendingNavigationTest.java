package io.codiqo.submit.review;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;

class PendingNavigationTest {
    private static final CodeAnswer ANSWER = new CodeAnswer(7, List.of());
    private static final Duration WAIT = Duration.ofMillis(200);

    @Test
    void aQuestionAfterTheRunGaveTheImportUpIsAnsweredWithTheReason() {
        PendingNavigation pending = new PendingNavigation(WAIT);
        pending.notImported("the run ended before the language server imported the work tree");

        IOException err = assertThrows(IOException.class, () -> pending.definitions("a/Refunds.java", 3, "Refunds"));
        assertEquals("the run ended before the language server imported the work tree", err.getMessage());
    }
    @Test
    void theReasonGivenAfterTheImportChangesNothing() throws Exception {
        PendingNavigation pending = new PendingNavigation(WAIT);
        pending.imported(new Answering());
        pending.notImported("the run ended before the language server imported the work tree");

        assertEquals(ANSWER, pending.references("a/Refunds.java", 3, "Refunds"));
    }
    /** an import that takes longer than the wait sends the agent to the files, which it can leave for later */
    @Test
    void aQuestionDuringALongImportIsToldToReadTheFiles() {
        PendingNavigation pending = new PendingNavigation(WAIT);

        IOException err = assertThrows(IOException.class, () -> pending.callers("a/Refunds.java", 4, "refund"));
        assertEquals("the language server is still importing the work tree: read the files and grep for now, and ask again later", err.getMessage());

        pending.imported(new Answering());
        assertDoesNotThrow(() -> pending.callers("a/Refunds.java", 4, "refund"));
    }

    private static final class Answering implements CodeNavigation {
        @Override
        public CodeAnswer callers(String path, int line, String symbol) {
            return ANSWER;
        }
        @Override
        public CodeAnswer references(String path, int line, String symbol) {
            return ANSWER;
        }
        @Override
        public CodeAnswer implementations(String path, int line, String symbol) {
            return ANSWER;
        }
        @Override
        public CodeAnswer definitions(String path, int line, String symbol) {
            return ANSWER;
        }
    }
}
