package io.codiqo.jdtls.extension;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IClassFile;
import org.eclipse.jdt.ls.core.internal.managers.MavenBuildSupport;

/**
 * The language server's support for Maven projects, except that it downloads no source jar. The server's own downloads a
 * library's when the text of one of its classes is first asked for, whatever {@code java.maven.downloadSources} says,
 * and attaches it to the library. {@link LibrarySources} says why a library must have none. The plugin.xml gives this
 * one a lower order than the server's, and the server asks the first that applies to a project.
 */
public class MavenWithoutLibrarySources extends MavenBuildSupport {
    @Override
    public void discoverSource(IClassFile classFile, IProgressMonitor monitor) {
        /** nothing to do: a class without source is decompiled */
    }
}
