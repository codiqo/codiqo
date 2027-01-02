package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.eclipse.jgit.lib.Repository;

import io.codiqo.api.RunArgs;
import io.codiqo.maven.auth.MavenCredentials;
import io.codiqo.maven.logging.MavenMessageReporter;
import io.codiqo.submit.CodiqoAccess;
import io.codiqo.submit.ProjectHalts;
import io.codiqo.util.JGit;

/**
 * Halts the project for a run that ended without halting it itself: one killed from outside its JVM (a runner's
 * out-of-memory killer, a step timeout), which leaves no exception for {@code submit-commit-analysis} to report. The
 * GitHub Action calls it when a submit step fails; the server keeps the first halt, so a run that did halt the project
 * keeps its own, more precise reason.
 */
@Mojo(name = "halt-project",
        threadSafe = true,
        aggregator = true,
        requiresProject = true)
public class HaltProjectMojo extends AbstractMojo {
    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession mavenSession;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(property = "codiqo.apiUrl", defaultValue = RunArgs.DEFAULT_API_URL)
    private String apiUrl;

    @Parameter(property = "codiqo.apiKey")
    private String apiKey;

    @Parameter(property = "codiqo.authUrl", defaultValue = RunArgs.DEFAULT_AUTH_URL)
    private String authUrl;

    @Parameter(property = "codiqo.resourceUrl", defaultValue = RunArgs.DEFAULT_RESOURCE_URL)
    private String resourceUrl;

    @Parameter(property = "codiqo.commitId", required = true)
    private String commitId;

    @Parameter(property = "codiqo.haltReason", required = true)
    private String reason;

    /** the failed run's log, whose tail travels as the halt's detail */
    @Parameter(property = "codiqo.haltLogFile")
    private File logFile;

    @Parameter(property = "codiqo.connectTimeoutSeconds")
    private Long connectTimeoutSeconds;

    @Parameter(property = "codiqo.readTimeoutSeconds")
    private Long readTimeoutSeconds;

    /** the descriptor Maven runs this goal with, which names the property each setting's parameter reads */
    @Parameter(defaultValue = "${mojoExecution}", readonly = true, required = true)
    private MojoExecution mojoExecution;

    /** hidden-source mode drops the log tail, a build log quoting the code it compiled, and needs no key to do it */
    @Parameter(property = "codiqo.sourceHidden")
    private String sourceHidden;

    @Override
    public void execute() throws MojoExecutionException {
        RunArgs args = MojoSettings.runArgs(this, mojoExecution);

        try (Repository repo = JGit.openRepository(project.getBasedir())) {
            boolean halted = new CodiqoAccess(
                    apiUrl,
                    resourceUrl,
                    () -> MavenCredentials.resolve(apiKey, authUrl, resourceUrl, getLog()),
                    MojoSettings.sourceHidden(sourceHidden, mojoExecution, mavenSession, project),
                    Optional.empty(),
                    new MavenMessageReporter(getLog())).halt(
                            args,
                            project.getGroupId() + ":" + project.getArtifactId(),
                            JGit.resolveCommit(repo, commitId),
                            reason,
                            detail());
            if (halted) {
                return;
            }
        } catch (MojoExecutionException err) {
            throw err;
        } catch (Exception err) {
            throw new MojoExecutionException("cannot halt the project: " + err.getMessage(), err);
        }
        throw new MojoExecutionException("cannot halt the project: the server did not record the halt, see the error above");
    }
    private String detail() throws IOException {
        if (Objects.nonNull(logFile) && logFile.isFile()) {
            return ProjectHalts.tailOf(logFile);
        }
        return StringUtils.EMPTY;
    }
}
