package org.eclipse.jdt.ls.core.internal.managers;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IClassFile;

/**
 * Compile-time copy of the one method of the language server's own class the bundle overrides, for the reason
 * {@link org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler} is one: the jar leaves it out, and at run time the
 * bundle extends the server's. The signature must stay the server's, since a method that no longer overrides anything
 * compiles here, and the server would download sources again.
 */
public class MavenBuildSupport {
    public void discoverSource(IClassFile classFile, IProgressMonitor monitor) {
        throw new UnsupportedOperationException(String.valueOf(classFile));
    }
}
