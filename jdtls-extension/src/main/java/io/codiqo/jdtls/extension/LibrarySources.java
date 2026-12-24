package io.codiqo.jdtls.extension;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jdt.core.IClasspathContainer;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;

/**
 * Takes the source jars off the libraries of every imported project, and answers how many libraries had one. Maven's and
 * Gradle's import attach a source jar that is already on disk.
 *
 * <p>
 * JDT reads whatever a source jar holds as Java. For a library written in Scala or Kotlin its parser fails on some files,
 * and the question that needed the class is answered with an internal error; on others it finds nothing, and the class is
 * shown instead of the method asked for. Without a source jar the server decompiles the class to Java, where every
 * declaration has its line, whatever language the library is written in. {@link MavenWithoutLibrarySources} keeps the
 * server from downloading the jars again. A JDK loses its source archive too, which is an empty one for the JDK the
 * server runs on (JdtLspProcess.runtimeWithoutSources in codiqo-lang-java).
 */
public class LibrarySources implements IDelegateCommandHandler {
    /**
     * m2e's job that configures Maven modules again, a second after a project was deleted: each module whose parent went
     * gets a new classpath container, with the source jars. It is scheduled while the project is being deleted, so
     * waiting for it here leaves nothing that attaches them afterwards. The job belongs to no family, so it is known by
     * its class, which is internal to m2e.
     */
    private static final String MAVEN_REFRESH_JOB = "org.eclipse.m2e.core.internal.project.registry.ProjectRegistryRefreshJob";
    private static final long POLL_MILLIS = 100;

    @Override
    public Object executeCommand(String commandId, List<Object> arguments, IProgressMonitor monitor) throws Exception {
        while (!monitor.isCanceled() && Arrays.stream(Job.getJobManager().find(null)).anyMatch(job -> MAVEN_REFRESH_JOB.equals(job.getClass().getName()))) {
            TimeUnit.MILLISECONDS.sleep(POLL_MILLIS);
        }

        int toReturn = 0;
        for (IJavaProject project : JavaCore.create(ResourcesPlugin.getWorkspace().getRoot()).getJavaProjects()) {
            for (IClasspathEntry entry : project.getRawClasspath()) {
                if (entry.getEntryKind() == IClasspathEntry.CPE_CONTAINER) {
                    toReturn += detach(project, JavaCore.getClasspathContainer(entry.getPath(), project), monitor);
                }
            }
        }
        return toReturn;
    }
    private static int detach(IJavaProject project, IClasspathContainer container, IProgressMonitor monitor) throws JavaModelException {
        IClasspathEntry[] entries = container.getClasspathEntries();
        int toReturn = (int) Arrays.stream(entries).filter(LibrarySources::hasSource).count();
        if (toReturn > 0) {
            IClasspathEntry[] detached = Arrays.stream(entries).map(entry -> hasSource(entry) ? withoutSource(entry) : entry).toArray(IClasspathEntry[]::new);
            JavaCore.setClasspathContainer(container.getPath(), new IJavaProject[] { project }, new IClasspathContainer[] { new Detached(container, detached) }, monitor);
        }
        return toReturn;
    }
    private static boolean hasSource(IClasspathEntry entry) {
        return entry.getEntryKind() == IClasspathEntry.CPE_LIBRARY && Objects.nonNull(entry.getSourceAttachmentPath());
    }
    private static IClasspathEntry withoutSource(IClasspathEntry entry) {
        return JavaCore.newLibraryEntry(entry.getPath(), null, null, entry.getAccessRules(), entry.getExtraAttributes(), entry.isExported());
    }

    /** the container the build tool made, with other entries */
    private static final class Detached implements IClasspathContainer {
        private final IClasspathContainer container;
        private final IClasspathEntry[] entries;

        private Detached(IClasspathContainer container, IClasspathEntry[] entries) {
            this.container = container;
            this.entries = entries;
        }
        @Override
        public IClasspathEntry[] getClasspathEntries() {
            return entries.clone();
        }
        @Override
        public String getDescription() {
            return container.getDescription();
        }
        @Override
        public int getKind() {
            return container.getKind();
        }
        @Override
        public IPath getPath() {
            return container.getPath();
        }
    }
}
