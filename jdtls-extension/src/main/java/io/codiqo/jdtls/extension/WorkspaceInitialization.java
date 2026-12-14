package io.codiqo.jdtls.extension;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;

/**
 * Waits until the language server has initialized the workspace it imported, at most the milliseconds given, and answers
 * whether it did. jdt.ls reports ServiceReady at the start of its "Initialize workspace" job (family
 * java.lsp.initializeWorkspace), which then copies the shared indexes, waits for the build jobs, registers the file
 * watchers and resolves every project's runtime classpath through m2e, which reads each module's POM again and refreshes
 * one that changed on disk. A query asked meanwhile can find the projects still being configured: a name that resolves a
 * moment later resolved to nothing. And codiqo relaxes the POMs only for the import: given back while this job still ran,
 * m2e refreshed a module's POM under another module's scheduling rule and the job failed ("Attempted to beginRule:
 * P/core, does not match outer scope rule: P/app"), leaving the rest of the initialization undone.
 */
public class WorkspaceInitialization implements IDelegateCommandHandler {
    private static final String INITIALIZE_WORKSPACE_FAMILY = "java.lsp.initializeWorkspace";
    private static final long POLL_MILLIS = 100;

    /** the one argument, the milliseconds to wait, arrives as a JSON number, so it is read from its text */
    @Override
    public Object executeCommand(String commandId, List<Object> arguments, IProgressMonitor monitor) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos((long) Double.parseDouble(String.valueOf(arguments.iterator().next())));
        while (Job.getJobManager().find(INITIALIZE_WORKSPACE_FAMILY).length > 0) {
            if (System.nanoTime() >= deadline || monitor.isCanceled()) {
                return false;
            }
            TimeUnit.MILLISECONDS.sleep(POLL_MILLIS);
        }
        return true;
    }
}
