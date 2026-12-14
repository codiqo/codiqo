package io.codiqo.submit.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;

class PendingNavigationTest {
    /** long enough for a question the hold failed to stop to be answered */
    private static final long HELD_MILLIS = 300;
    private static final long WAIT_SECONDS = 10;
    private static final CodeAnswer ANSWER = new CodeAnswer(7, List.of());

    @Test
    void aQuestionAskedWhileTheAnalysisHoldsTheServerWaitsForIt() throws Exception {
        PendingNavigation pending = new PendingNavigation();
        pending.imported(new Answering(new CountDownLatch(0), new CountDownLatch(0)));

        AutoCloseable analysing = pending.analysing();
        CompletableFuture<CodeAnswer> answer = ask(pending);
        assertThrows(TimeoutException.class, () -> answer.get(HELD_MILLIS, TimeUnit.MILLISECONDS));

        analysing.close();
        assertEquals(ANSWER, answer.get(WAIT_SECONDS, TimeUnit.SECONDS));
    }
    @Test
    void theAnalysisWaitsForTheQuestionsAlreadyRunning() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PendingNavigation pending = new PendingNavigation();
        pending.imported(new Answering(running, release));

        CompletableFuture<CodeAnswer> answer = ask(pending);
        running.await(WAIT_SECONDS, TimeUnit.SECONDS);
        CompletableFuture<Void> analysed = CompletableFuture.runAsync(() -> {
            try (AutoCloseable analysing = pending.analysing()) {
                assertEquals(0, release.getCount());
            } catch (Exception err) {
                throw new IllegalStateException(err);
            }
        });
        assertThrows(TimeoutException.class, () -> analysed.get(HELD_MILLIS, TimeUnit.MILLISECONDS));

        release.countDown();
        assertEquals(ANSWER, answer.get(WAIT_SECONDS, TimeUnit.SECONDS));
        analysed.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }
    @Test
    void aQuestionAfterTheRunGaveTheImportUpIsAnsweredWithTheReason() {
        PendingNavigation pending = new PendingNavigation();
        pending.notImported("the run ended before the language server imported the work tree");

        IOException err = assertThrows(IOException.class, () -> pending.definitions("a/Refunds.java", 3, "Refunds"));
        assertEquals("the run ended before the language server imported the work tree", err.getMessage());
    }
    @Test
    void theReasonGivenAfterTheImportChangesNothing() throws Exception {
        PendingNavigation pending = new PendingNavigation();
        pending.imported(new Answering(new CountDownLatch(0), new CountDownLatch(0)));
        pending.notImported("the run ended before the language server imported the work tree");

        assertEquals(ANSWER, pending.references("a/Refunds.java", 3, "Refunds"));
    }
    private static CompletableFuture<CodeAnswer> ask(PendingNavigation pending) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return pending.callers("a/Refunds.java", 4, "refund");
            } catch (IOException err) {
                throw new UncheckedIOException(err);
            }
        });
    }

    /** answers every question once released, telling the test it started */
    private static final class Answering implements CodeNavigation {
        private final CountDownLatch running;
        private final CountDownLatch release;

        private Answering(CountDownLatch running, CountDownLatch release) {
            this.running = running;
            this.release = release;
        }
        @Override
        public CodeAnswer callers(String path, int line, String symbol) throws IOException {
            return answer();
        }
        @Override
        public CodeAnswer references(String path, int line, String symbol) throws IOException {
            return answer();
        }
        @Override
        public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
            return answer();
        }
        @Override
        public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
            return answer();
        }
        private CodeAnswer answer() throws IOException {
            running.countDown();
            try {
                release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException err) {
                Thread.currentThread().interrupt();
                throw new IOException(err);
            }
            return ANSWER;
        }
    }
}
