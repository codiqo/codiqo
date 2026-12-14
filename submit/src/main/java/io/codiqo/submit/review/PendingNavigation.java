package io.codiqo.submit.review;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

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
            return imported.get();
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while the language server imported the work tree");
        } catch (ExecutionException err) {
            throw new IOException(err.getCause().getMessage(), err.getCause());
        }
    }
}
