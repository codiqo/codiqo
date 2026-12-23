package org.eclipse.jdt.ls.core.internal;

import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.ITypeRoot;

/**
 * Compile-time copy of the two methods of the language server's own class the bundle calls, for the reason
 * {@link IDelegateCommandHandler} is one: the jar leaves it out, and at run time the bundle wires to the server's. The
 * signatures must stay the server's, since a mismatch compiles here and fails only when the server runs the command.
 */
public final class JDTUtils {
    private JDTUtils() {
    }
    public static ICompilationUnit resolveCompilationUnit(String uri) {
        throw new UnsupportedOperationException(uri);
    }
    public static String toUri(ITypeRoot typeRoot) {
        throw new UnsupportedOperationException(String.valueOf(typeRoot));
    }
}
