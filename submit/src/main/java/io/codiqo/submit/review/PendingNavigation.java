package io.codiqo.submit.review;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
     * How long a question waits for the import. An import can take many minutes on a large project, and the prompt
     * sends the agents to these tools first, so an unbounded wait would hold every reviewer's first question that
     * long while the review's own timeout runs; past it the agent reads the files and greps, and can ask again later.
     */
    private final Duration wait;

    public PendingNavigation(Duration wait) {
        this.wait = Objects.requireNonNull(wait);
    }

    public void imported(CodeNavigation navigation) {
        imported.complete(navigation);
    }
    /** a no-op once the work tree was imported */
    public void notImported(String reason) {
        imported.completeExceptionally(new IOException(reason));
    }
    @Override
    public CodeAnswer callers(String path, int line, String symbol) throws IOException {
        return navigation().callers(path, line, symbol);
    }
    @Override
    public CodeAnswer references(String path, int line, String symbol) throws IOException {
        return navigation().references(path, line, symbol);
    }
    @Override
    public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
        return navigation().implementations(path, line, symbol);
    }
    @Override
    public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
        return navigation().definitions(path, line, symbol);
    }
    private CodeNavigation navigation() throws IOException {
        try {
            return imported.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException err) {
            throw new IOException("the language server is still importing the work tree: read the files and grep for now, and ask again later", err);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while the language server imported the work tree");
        } catch (ExecutionException err) {
            throw new IOException(err.getCause().getMessage(), err.getCause());
        }
    }
}
