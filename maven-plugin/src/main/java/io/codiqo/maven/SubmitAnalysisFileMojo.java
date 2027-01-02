package io.codiqo.maven;

import java.io.File;
import java.time.Duration;
import java.util.Optional;

import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.snakeyaml.engine.v2.api.LoadSettings;

import com.fasterxml.jackson.annotation.JsonInclude.Include;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.util.StdDateFormat;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;

import io.codiqo.api.RunArgs;
import io.codiqo.client.model.AnalysisAcceptedModel;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.maven.auth.MavenCredentials;
import io.codiqo.maven.logging.MavenMessageReporter;
import io.codiqo.submit.CodiqoAccess;
import io.codiqo.util.Env;

@Mojo(name = "submit-analysis-file",
        requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME,
        threadSafe = true,
        aggregator = true,
        requiresProject = false)
public class SubmitAnalysisFileMojo extends AbstractMojo {
    /**
     * How long the server may take to answer the upload, where every other goal waits RunArgs' minute: the goal sends a
     * whole stored submission in one request, often several times the YAML parser's 3 MB default, and a minute could
     * fail an upload the server is still storing.
     */
    private static final Duration UPLOAD_READ_TIMEOUT = Duration.ofMinutes(5);

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession mavenSession;

    @Parameter(property = "codiqo.apiUrl", defaultValue = RunArgs.DEFAULT_API_URL)
    private String apiUrl;

    @Parameter(property = "codiqo.apiKey")
    private String apiKey;

    @Parameter(property = "codiqo.authUrl", defaultValue = RunArgs.DEFAULT_AUTH_URL)
    private String authUrl;

    @Parameter(property = "codiqo.resourceUrl", defaultValue = RunArgs.DEFAULT_RESOURCE_URL)
    private String resourceUrl;

    @Parameter(property = "codiqo.inputFile", required = true)
    private File inputFile;

    @Parameter(property = "codiqo.connectTimeoutSeconds")
    private Long connectTimeoutSeconds;

    /** unset, the goal waits {@link #UPLOAD_READ_TIMEOUT} for the server's answer rather than RunArgs' minute */
    @Parameter(property = "codiqo.readTimeoutSeconds")
    private Long readTimeoutSeconds;

    /** the descriptor Maven runs this goal with, which names the property each setting's parameter reads */
    @Parameter(defaultValue = "${mojoExecution}", readonly = true, required = true)
    private MojoExecution mojoExecution;

    /** a file written by submit-commit-analysis holds the plain submission; hidden-source mode hides it as it is sent */
    @Parameter(property = "codiqo.sourceHidden")
    private String sourceHidden;

    @Parameter(property = "codiqo.sourceHashKey")
    private String sourceHashKey;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        RunArgs args = MojoSettings.runArgs(this, mojoExecution, defaults -> defaults.setReadTimeout(UPLOAD_READ_TIMEOUT));

        /** read before the login, which may open a browser, so a goal that cannot send the file asks nobody to approve one */
        AnalysisSubmissionModel submission;
        try {
            submission = yamlMapper().readValue(inputFile, AnalysisSubmissionModel.class);
        } catch (Exception err) {
            throw new MojoExecutionException("failed to read submission file: " + inputFile.getAbsolutePath(), err);
        }
        getLog().info("read submission from " + inputFile.getAbsolutePath());

        try {
            AnalysisAcceptedModel response = new CodiqoAccess(
                    apiUrl,
                    resourceUrl,
                    () -> MavenCredentials.resolve(apiKey, authUrl, resourceUrl, getLog()),
                    MojoSettings.sourceHidden(sourceHidden, mojoExecution, mavenSession, project),
                    Optional.ofNullable(sourceHashKey).flatMap(Env::resolve),
                    new MavenMessageReporter(getLog())).server(args, submission.getProject().getCode())
                            .submit(submission, Optional.empty());
            getLog().info(String.format("accepted analysis id: %s status: %s", response.getAnalysisId(), response.getStatus()));
        } catch (MojoExecutionException err) {
            throw err;
        } catch (Exception err) {
            throw new MojoExecutionException(err.getMessage(), err);
        }
    }
    /** reads a submission {@code submit-commit-analysis} wrote, whose size is often several times the YAML parser's default 3 MB limit */
    public static ObjectMapper yamlMapper() {
        LoadSettings loadSettings = LoadSettings.builder().setCodePointLimit(Integer.MAX_VALUE).build();

        YAMLFactory yamlFactory = YAMLFactory.builder().loadSettings(loadSettings).build();

        return YAMLMapper.builder(yamlFactory)
                .changeDefaultPropertyInclusion(incl -> incl.withValueInclusion(Include.NON_NULL))
                .defaultDateFormat(new StdDateFormat().withColonInTimeZone(true))
                .build();
    }
}
