package org.eclipse.jdt.ls.core.internal.handlers;

import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;
import org.eclipse.lsp4j.SymbolKind;

/**
 * Compile-time copy of the one method of the language server's own class the bundle calls, for the reason
 * {@link IDelegateCommandHandler} is one. The signature must stay the server's.
 */
public final class SymbolUtils {
    private SymbolUtils() {
    }
    public static SymbolKind mapKind(IJavaElement element) {
        throw new UnsupportedOperationException(String.valueOf(element));
    }
}
