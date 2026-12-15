package io.codiqo.jdtls;

import java.util.concurrent.CompletableFuture;

import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.lsp4j.services.LanguageServer;

/**
 * The requests jdt.ls serves beyond the LSP that codiqo sends. Each is declared rather than sent by name through the
 * remote endpoint: lsp4j reads a response by the type its request was declared with, and the result of a request it
 * has no declaration for came back null although jdt.ls had answered with the class's source.
 */
public interface JdtLanguageServer extends LanguageServer {
    /** the source, or what jdt.ls's content provider makes of the class file, of a class named by its {@code jdt://contents/...} URI */
    @JsonRequest("java/classFileContents")
    CompletableFuture<String> classFileContents(TextDocumentIdentifier document);
}
