package org.apache.maven.plugin.compiler;

import org.apache.maven.plugin.MojoFailureException;

/**
 * Stands in for maven-compiler-plugin's own failure, which is not on the extension's class path: the spy recognises it
 * by this class name and reads its long message, the plugin's list of every error.
 */
public class CompilationFailureException extends MojoFailureException {
    private static final long serialVersionUID = 1L;

    public CompilationFailureException(String longMessage) {
        super(null, "Compilation failure", longMessage);
    }
}
