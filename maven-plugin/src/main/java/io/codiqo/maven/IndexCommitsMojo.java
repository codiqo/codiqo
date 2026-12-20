package io.codiqo.maven;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import javax.inject.Inject;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Scm;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.jgit.lib.Repository;

import com.google.common.collect.Maps;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.maven.auth.MavenCredentials;
import io.codiqo.maven.logging.MavenMessageReporter;
import io.codiqo.maven.timemachine.TimeMachineConfig;
import io.codiqo.submit.CommitIndexRun;
import io.codiqo.submit.HttpCodiqoServer;
import io.codiqo.submit.SourceHiding;
import io.codiqo.submit.auth.CodiqoCredential;
import io.codiqo.util.Env;
import io.codiqo.util.JGit;

@Mojo(name = "index-commits",
        threadSafe = true,
        aggregator = true,
        requiresProject = true)
public class IndexCommitsMojo extends AbstractMojo {
    @Inject
    private RepositorySystem repositorySystem;

    @Inject
    private MavenSession mavenSession;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${project.remoteProjectRepositories}", readonly = true)
    private List<RemoteRepository> remoteRepos;

    @Parameter(defaultValue = "${project.remotePluginRepositories}", readonly = true)
    private List<RemoteRepository> remotePluginRepos;

    @Parameter(property = "codiqo.apiUrl", defaultValue = RunArgs.DEFAULT_API_URL)
    private String apiUrl;

    @Parameter(property = "codiqo.apiKey")
    private String apiKey;

    @Parameter(property = "codiqo.authUrl", defaultValue = RunArgs.DEFAULT_AUTH_URL)
    private String authUrl;

    @Parameter(property = "codiqo.resourceUrl", defaultValue = RunArgs.DEFAULT_RESOURCE_URL)
    private String resourceUrl;

    @Parameter(property = "codiqo.indexRef")
    private String indexRef;

    @Parameter(property = "codiqo.commitWindow")
    private String commitWindow;

    @Parameter(property = "codiqo.indexBatchSize")
    private Integer batchSize;

    @Parameter(property = "codiqo.branch")
    private String branch;

    @Parameter(property = "codiqo.includeBranches")
    private String includeBranches;

    @Parameter(property = "codiqo.includeAuthorEmails")
    private String includeAuthorEmails;

    @Parameter(property = "codiqo.excludeAuthorEmails")
    private String excludeAuthorEmails;

    /** the index step stores the exclusion of an excluded author's commit, and hidden-source mode hides it as it is sent */
    @Parameter(property = "codiqo.sourceHidden")
    private Boolean sourceHidden;

    @Parameter(property = "codiqo.sourceHashKey")
    private String sourceHashKey;

    @Parameter(property = "codiqo.missingAnalysesOutputFile", defaultValue = "${project.build.directory}/codiqo/missing-analyses.txt")
    private File missingAnalysesOutputFile;

    @Parameter(property = "codiqo.missingAnalysesLimit")
    private Integer missingAnalysesLimit;

    @Parameter(property = "codiqo.connectTimeoutSeconds")
    private Long connectTimeoutSeconds;

    @Parameter(property = "codiqo.readTimeoutSeconds")
    private Long readTimeoutSeconds;

    @Parameter(property = "codiqo.firstParentOnly")
    private Boolean firstParentOnly;

    @Parameter(property = "codiqo.jdtlsVersion")
    private String jdtlsVersion;

    @Parameter(property = "codiqo.jdtlsUseSnapshot")
    private Boolean jdtlsUseSnapshot;

    /** the descriptor Maven runs this goal with, which names the property each setting's parameter reads */
    @Parameter(defaultValue = "${mojoExecution}", readonly = true, required = true)
    private MojoExecution mojoExecution;

    /**
     * Where the resolved language-server version lands for the job's cache key; the GitHub Action
     * reads it before restoring its download cache.
     */
    @Parameter(property = "codiqo.indexMetadataFile", defaultValue = "${project.build.directory}/codiqo/index-metadata.properties")
    private File indexMetadataFile;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (StringUtils.isNotBlank(mavenSession.getSystemProperties().getProperty(TimeMachineConfig.PROP_SNAPSHOT_LOCK))) {
            MavenFork.Extensions.resolveForTheJob(artifact -> Maven.resolveWithPluginRepositories(repositorySystem, mavenSession.getRepositorySession(), remoteRepos, remotePluginRepos, artifact),
                    mojoExecution.getMojoDescriptor().getPluginDescriptor().getVersion(), getLog());
        }
        try (Repository repo = JGit.openRepository(project.getBasedir())) {
            CodiqoCredential credential = MavenCredentials.resolve(apiKey, authUrl, resourceUrl, getLog());
            RunArgs args = MojoSettings.runArgs(this, mojoExecution);
            Log log = new MavenMessageReporter(getLog());
            String projectCode = project.getGroupId() + ":" + project.getArtifactId();

            CommitIndexRun.builder()
                    .repository(repo)
                    .args(args)
                    .projectCode(projectCode)
                    .projectName(Optional.ofNullable(project.getName()).filter(StringUtils::isNotBlank).orElse(project.getArtifactId()))
                    .fallbackRepositoryUrls(scmUrls())
                    .server(Optional.of(new HttpCodiqoServer(apiUrl, resourceUrl, () -> credential, args.getConnectTimeout().toSeconds(),
                            args.getReadTimeout().toSeconds(), projectCode,
                            SourceHiding.of(BooleanUtils.isTrue(sourceHidden), Env.resolve(sourceHashKey)), log)))
                    .outputFile(missingAnalysesOutputFile.toPath())
                    .metadataFile(indexMetadataFile.toPath())
                    .log(log)
                    .build()
                    .run();
        } catch (MojoExecutionException | MojoFailureException err) {
            throw err;
        } catch (Exception err) {
            throw new MojoFailureException(err.getMessage(), err);
        }
    }
    private Map<String, String> scmUrls() {
        Map<String, String> toReturn = Maps.newLinkedHashMap();
        Scm scm = project.getScm();
        if (Objects.nonNull(scm)) {
            toReturn.put("project.scm.developerConnection", scm.getDeveloperConnection());
            toReturn.put("project.scm.connection", scm.getConnection());
            toReturn.put("project.scm.url", scm.getUrl());
        }
        return toReturn;
    }
}
