package io.codiqo.submit.review;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;

/**
 * The language's answers, once the build imported the work tree. The review starts as soon as the commit compiled and
 * the language server imports the work tree after that, so a question asked during the import waits for it; one asked
 * after the run gave the import up is answered with the reason, which the review's tool turns into an answer telling
 * the agent to read the files instead. The run settles it on every path, or the question would wait until the review
 * timed out.
 */
public final class PendingNavigation implements CodeNavigation {
    private final CompletableFuture<CodeNavigation> imported = new CompletableFuture<>();
    /**
     * Held for writing while the analysis asks the language server its own questions, and for reading by each of the
     * agents' questions. jdt.ls answers a search only after the ones before it, and the analysis waits lspQueryTimeout
     * for each caller search before it counts the symbol as one whose callers could not be read: agents asking about a
     * widely used type during those searches would make a commit's callers, and so its blast radius, depend on what its
     * review happened to ask. A question asked while the analysis holds the server waits until it is done, the analysis
     * waits for the questions already running, and the lock is fair, so neither side waits behind a stream of the
     * other's.
     */
    private final ReadWriteLock asking = new ReentrantReadWriteLock(true);

    public void imported(CodeNavigation navigation) {
        imported.complete(navigation);
    }
    /** a no-op once the work tree was imported */
    public void notImported(String reason) {
        imported.completeExceptionally(new IOException(reason));
    }
    /**
     * Holds the agents' questions back until closed, once the ones already running are answered. The thread that took
     * it closes it, and before it waits for the review, whose agents would otherwise wait for it in turn.
     */
    public AutoCloseable analysing() {
        Lock lock = asking.writeLock();
        lock.lock();
        return lock::unlock;
    }
    @Override
    public CodeAnswer callers(String path, int line, String symbol) throws IOException {
        return asked(navigation -> navigation.callers(path, line, symbol));
    }
    @Override
    public CodeAnswer references(String path, int line, String symbol) throws IOException {
        return asked(navigation -> navigation.references(path, line, symbol));
    }
    @Override
    public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
        return asked(navigation -> navigation.implementations(path, line, symbol));
    }
    @Override
    public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
        return asked(navigation -> navigation.definitions(path, line, symbol));
    }
    /** the import is waited for first, so the analysis, which starts only after it, never waits behind that wait */
    private CodeAnswer asked(Question question) throws IOException {
        CodeNavigation navigation = navigation();
        Lock lock = asking.readLock();
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while the analysis asked the language server its own questions");
        }
        try {
            return question.ask(navigation);
        } finally {
            lock.unlock();
        }
    }
    private CodeNavigation navigation() throws IOException {
        try {
            return imported.get();
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while the language server imported the work tree");
        } catch (ExecutionException err) {
            throw new IOException(err.getCause().getMessage(), err.getCause());
        }
    }

    private interface Question {
        CodeAnswer ask(CodeNavigation navigation) throws IOException;
    }
}
