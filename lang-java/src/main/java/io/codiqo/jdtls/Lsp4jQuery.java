package io.codiqo.jdtls;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.WorkspaceSymbol;

public interface Lsp4jQuery {
    CompletableFuture<WorkspaceSymbol> resolveWorkspaceSymbol(WorkspaceSymbol query);
    CompletableFuture<List<? extends WorkspaceSymbol>> symbol(String query);
    CompletableFuture<List<? extends Location>> definition(Location location);
    CompletableFuture<List<? extends Location>> references(Location location);
    CompletableFuture<List<? extends Location>> implementation(Location location);
    CompletableFuture<List<? extends Location>> typeDefinition(Location location);
    /** every name the compiler resolved in the file, where it is written, as LSP encodes them: five numbers each */
    CompletableFuture<SemanticTokens> semanticTokens(String uri);
    CompletableFuture<List<DocumentSymbol>> documentSymbol(String uri);
    CompletableFuture<List<CallHierarchyItem>> prepareCallHierarchy(Location location);
    CompletableFuture<List<CallHierarchyIncomingCall>> callHierarchyIncomingCalls(CallHierarchyItem item);
    CompletableFuture<List<CallHierarchyOutgoingCall>> callHierarchyOutgoingCalls(CallHierarchyItem item);
    /** what the name, a type's or {@code Type.member}, declares for code in the file, which need not write it; null for a file no project holds */
    CompletableFuture<NamedDeclarations> declarationsNamed(String uri, String name);
    /** the declaration of the name at the place when its source is not Java, such as Scala or Kotlin; no declarations for any other name */
    CompletableFuture<NamedDeclarations> nonJavaDeclarations(Location location);
    /** the source of a class the build reads from a library, named by the {@code jdt://contents/...} URI a query returned */
    CompletableFuture<String> classFileContents(String uri);
}
