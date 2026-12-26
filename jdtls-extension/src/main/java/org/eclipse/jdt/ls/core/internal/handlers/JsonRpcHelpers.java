package org.eclipse.jdt.ls.core.internal.handlers;

import org.eclipse.jdt.core.IOpenable;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;

/**
 * Compile-time copy of the one method of the language server's own class the bundle calls, for the reason
 * {@link IDelegateCommandHandler} is one. The signature must stay the server's.
 */
public final class JsonRpcHelpers {
    private JsonRpcHelpers() {
    }
    public static int toOffset(IOpenable openable, int line, int column) {
        throw new UnsupportedOperationException(openable + ":" + line + ":" + column);
    }
}
