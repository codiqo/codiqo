package org.eclipse.jdt.ls.core.internal;

import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IOpenable;
import org.eclipse.jdt.core.ITypeRoot;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.lsp4j.Range;

/**
 * Compile-time copy of the methods of the language server's own class the bundle calls, for the reason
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
    public static String getName(IJavaElement element) {
        throw new UnsupportedOperationException(String.valueOf(element));
    }
    public static boolean isDeprecated(IJavaElement element) throws JavaModelException {
        throw new UnsupportedOperationException(String.valueOf(element));
    }
    public static Range toRange(IOpenable openable, int offset, int length) throws JavaModelException {
        throw new UnsupportedOperationException(String.valueOf(openable));
    }
}
