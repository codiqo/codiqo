package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SymbolKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.Lsp4jQuery;
import io.codiqo.jdtls.NamedDeclarations;

/**
 * jdt.ls downloads a library's source jar when its code is first asked for, and the jar can arrive while a question is
 * answered: between the outline of the decompiled class, where the method is on one line, and the class's text, which is
 * then the source, where it is on another. Only answers given in that order show it, which no real server repeats.
 */
class LibrarySourcesArriveTest {
    private static final String FILE = "Safe.java";
    private static final String USE = "class Safe { void fill(Vault vault) { vault.put(); } }";
    private static final String VAULT_URI = "jdt://contents/vault-1.jar/com.lib/Vault.java?=shop/vault-1.jar%3Ccom.lib%28Vault.class";
    private static final String SOURCE = """
            package com.lib;

            /**
             * Keeps things.
             */
            public class Vault {
                public void put() {
                }
            }
            """;
    private static final int DECOMPILED_LINE = 3;
    private static final int SOURCE_LINE = 6;

    @TempDir
    Path root;

    @Test
    void aMethodIsShownInTheSourceThatArrivedWhileItWasLookedUp() throws Exception {
        Files.writeString(root.resolve(FILE), USE);
        CallHierarchyItem put = new CallHierarchyItem();
        put.setName("put() : void");
        put.setKind(SymbolKind.Method);
        put.setUri(VAULT_URI);

        Lsp4jQuery jdt = mock(Lsp4jQuery.class);
        doReturn(answer(new SemanticTokens(List.of(0, USE.indexOf("put"), "put".length(), 0, 0)))).when(jdt).semanticTokens(any());
        doReturn(answer(new NamedDeclarations())).when(jdt).nonJavaDeclarations(any());
        doReturn(answer(List.of(put))).when(jdt).prepareCallHierarchy(any());
        doReturn(answer(List.of(symbol("Vault", SymbolKind.Class, 2, 5, symbol("put()", SymbolKind.Method, DECOMPILED_LINE, 4))))).when(jdt).documentSymbol(VAULT_URI);
        doReturn(answer(SOURCE)).when(jdt).classFileContents(VAULT_URI);
        doReturn(
                answer(List.of(new Location(VAULT_URI, new Range(new Position(0, 0), new Position(0, 0))))),
                answer(List.of(new Location(VAULT_URI, new Range(new Position(SOURCE_LINE, 16), new Position(SOURCE_LINE, 19)))))).when(jdt).definition(any());

        JdtCodeNavigation navigation = new JdtCodeNavigation(jdt, root, Duration.ofSeconds(10), new ReentrantLock());
        List<CodeReference> declared = navigation.definitions(FILE, 1, "vault.put").getPlaces();

        assertEquals(List.of(SOURCE_LINE + 1), declared.stream().map(CodeReference::getLine).toList());
        verify(jdt).nonJavaDeclarations(any());
    }
    private static <T> CompletableFuture<T> answer(T value) {
        return CompletableFuture.completedFuture(value);
    }
    private static DocumentSymbol symbol(String name, SymbolKind kind, int from, int to, DocumentSymbol... children) {
        return new DocumentSymbol(name, kind, new Range(new Position(from, 0), new Position(to, 1)), new Range(new Position(from, 0), new Position(from, 1)), StringUtils.EMPTY, List.of(children));
    }
}
