package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.function.Function;

import javax.inject.Inject;

import org.apache.commons.collections4.ListUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.rtinfo.RuntimeInformation;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.jgit.lib.Repository;

import com.google.common.collect.Maps;

import io.codiqo.api.BuildTool;
import io.codiqo.api.RunArgs;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.submit.SourceHiding;
import io.codiqo.util.Env;
import io.codiqo.util.JGit;

public abstract class AbstractAnalyzeMojo extends AbstractMojo implements Function<Artifact, Collection<File>> {
    private static final String JAR_EXTENSION = "jar";

    private static final String LOMBOK_GROUP_ID = "org.projectlombok";
    private static final String LOMBOK_ARTIFACT_ID = "lombok";

    /**
     * The directory in the build's output where the plugin writes what it leaves behind, the review's trace among
     * them: Maven names the build's output directory, so the default comes from the project rather than from RunArgs.
     */
    private static final String CODIQO_BUILD_DIRECTORY = "codiqo";

    /** the extensions the fork of a commit build loads, resolved before the goal runs */
    protected MavenFork.Extensions forkExtensions;

    @Inject
    private RuntimeInformation runtimeInformation;

    @Inject
    protected RepositorySystem repositorySystem;

    @Inject
    protected MavenSession mavenSession;

    @Inject
    protected ProjectBuilder projectBuilder;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    protected MavenProject project;

    @Parameter(defaultValue = "${project.remoteProjectRepositories}", readonly = true)
    protected List<RemoteRepository> remoteRepos;

    @Parameter(defaultValue = "${project.remotePluginRepositories}", readonly = true)
    protected List<RemoteRepository> remotePluginRepos;

    /** the descriptor Maven runs this goal with, which names the property each setting's parameter reads */
    @Parameter(defaultValue = "${mojoExecution}", readonly = true, required = true)
    private MojoExecution mojoExecution;

    @Parameter(property = "codiqo.javaHome")
    private File javaHome;

    @Parameter(property = "codiqo.jdtlsJavaHome")
    private File jdtlsJavaHome;

    @Parameter(property = "codiqo.mavenHome")
    private File mavenHome;

    /**
     * MAVEN_OPTS for the forked per-commit build. Unset, the fork inherits this JVM's MAVEN_OPTS, so the analysis heap
     * and the build heap move together; set it when they need different sizes, as on a reactor whose analysis needs
     * more heap than its build. It replaces the inherited value whole, so repeat any -D the project's build relies on.
     */
    @Parameter(property = "codiqo.forkMavenOpts")
    protected String forkMavenOpts;

    @Parameter(property = "codiqo.preferYaml", defaultValue = "true")
    protected boolean preferYaml;

    @Parameter(property = "codiqo.buildTimeoutMinutes")
    private Long buildTimeoutMinutes;

    /**
     * a file the forked build's event spy appends one line to per reactor module started and finished, for a watcher
     * outside the build to report progress from. the caller owns the file; unset, nothing is written.
     */
    @Parameter(property = "codiqo.buildProgressFile")
    private File buildProgressFile;

    @Parameter(property = "codiqo.testTimeoutMinutes")
    private Long testTimeoutMinutes;

    @Parameter(property = "codiqo.perTestTimeoutMinutes")
    private Long perTestTimeoutMinutes;

    @Parameter(property = "codiqo.importTimeoutMinutes")
    private Long importTimeoutMinutes;

    @Parameter(property = "codiqo.lspQueryTimeoutSeconds")
    private Long lspQueryTimeoutSeconds;

    @Parameter(property = "codiqo.connectTimeoutSeconds")
    private Long connectTimeoutSeconds;

    @Parameter(property = "codiqo.readTimeoutSeconds")
    private Long readTimeoutSeconds;

    @Parameter(property = "codiqo.maxRequests")
    private Integer maxRequests;

    @Parameter(property = "codiqo.maxRequestsPerHost")
    private Integer maxRequestsPerHost;

    @Parameter(property = "codiqo.cpdMinimumTileSize")
    private Integer cpdMinimumTileSize;

    @Parameter(property = "codiqo.cpdIgnoreIdentifiers")
    private Boolean cpdIgnoreIdentifiers;

    @Parameter(property = "codiqo.diffContextLines")
    private Integer diffContextLines;

    @Parameter(property = "codiqo.jdtlsVersion")
    private String jdtlsVersion;

    @Parameter(property = "codiqo.jdtlsUseSnapshot")
    private Boolean jdtlsUseSnapshot;

    @Parameter(property = "codiqo.dumpAnalysis")
    private Boolean dumpAnalysis;

    @Parameter(property = "codiqo.ignoreCoverage")
    private Boolean ignoreCoverage;

    @Parameter(property = "codiqo.failOnUninstrumentedModule")
    private Boolean failOnUninstrumentedModule;

    /** overrides RunArgs.testFailureHoldShare when set; 1 or more turns the check off for a project whose tests need what CI lacks */
    @Parameter(property = "codiqo.testFailureHoldShare")
    private Double testFailureHoldShare;

    @Parameter(property = "codiqo.testFailureHoldMinTests")
    private Integer testFailureHoldMinTests;

    @Parameter(property = "codiqo.ignoreCpd")
    private Boolean ignoreCpd;

    @Parameter(property = "codiqo.ignoreDiagnostics")
    private Boolean ignoreDiagnostics;

    @Parameter(property = "codiqo.ignoreComplexity")
    private Boolean ignoreComplexity;

    @Parameter(property = "codiqo.hotspots")
    private Boolean hotspots;

    @Parameter(property = "codiqo.hotspotsCommitId")
    private String hotspotsCommitId;

    @Parameter(property = "codiqo.failOnJdtlsError")
    private Boolean failOnJdtlsError;

    @Parameter(property = "codiqo.skipOnBuildFailure")
    private Boolean skipOnBuildFailure;

    /**
     * Hidden-source mode: nothing sent to Codiqo carries source code, and identifiers are hashed with
     * {@link #sourceHashKey}, which the organization keeps to itself. The commit is scored as it would be in plain text;
     * the dashboard shows the numbers without the files, methods and texts behind them.
     */
    @Parameter(property = "codiqo.sourceHidden")
    private Boolean sourceHidden;

    /** the hidden-source mode's HMAC key, the same for every run of the project; pass it from a CI secret */
    @Parameter(property = "codiqo.sourceHashKey")
    private String sourceHashKey;

    /** resolved first in {@link #doPrepare}, before an exclusion, a review or a submission could be sent */
    private SourceHiding hiding = SourceHiding.NONE;

    /**
     * Local mode, the one review switch: agents review and assess the commit next to the analysis, judge its static
     * findings after the build and leave a trace, and the server scores the commit from that assessment alone. The
     * agents read the analysis clone, which holds exactly the commit, so every analysed commit is reviewed, a backlog of
     * historical ones included; each one is a review the organization pays for. A review that fails excludes the commit.
     */
    @Parameter(property = "codiqo.review")
    private Boolean review;

    /** each review setting left unset keeps its {@link RunArgs} default */
    @Parameter(property = "codiqo.review.executable")
    private String reviewExecutable;

    @Parameter(property = "codiqo.review.baseUrl")
    private String reviewBaseUrl;

    @Parameter(property = "codiqo.review.coordinatorModel")
    private String reviewCoordinatorModel;

    @Parameter(property = "codiqo.review.reviewerModel")
    private String reviewReviewerModel;

    @Parameter(property = "codiqo.review.timeoutMinutes")
    private Integer reviewTimeoutMinutes;

    /** the review agents' sampling, which the relay sets on every call; a direct endpoint's model may want its own */
    @Parameter(property = "codiqo.review.temperature")
    private Double reviewTemperature;

    @Parameter(property = "codiqo.review.topP")
    private Double reviewTopP;

    /** retries of a call through the relay, to the Codiqo proxy or a direct endpoint, that failed on the way (network error, timeout, 429 or 5xx) */
    @Parameter(property = "codiqo.review.relayRetries")
    private Integer reviewRelayRetries;

    /** how long a call through the relay, to the Codiqo proxy or a direct endpoint, may take to start answering */
    @Parameter(property = "codiqo.review.relayTimeoutSeconds")
    private Integer reviewRelayTimeoutSeconds;

    /** where the review's trace of every session and tool call goes */
    @Parameter(property = "codiqo.review.traceDirectory")
    private File reviewTraceDirectory;

    @Parameter(property = "codiqo.excludeRevertedCommits")
    private Boolean excludeRevertedCommits;

    @Parameter(property = "codiqo.buildErrorCaptureLimit")
    private Integer buildErrorCaptureLimit;

    @Parameter(property = "codiqo.pmdMinPriority")
    private String pmdMinPriority;

    @Parameter(property = "codiqo.pmdRules")
    private String pmdRules;

    @Parameter(property = "codiqo.spotbugsPriorityThreshold")
    private Integer spotbugsPriorityThreshold;

    @Parameter(property = "codiqo.spotbugsOmitVisitors")
    private String spotbugsOmitVisitors;

    @Parameter(property = "codiqo.llm.temperature")
    private Double llmTemperature;

    @Parameter(property = "codiqo.llm.conventionFiles")
    private String llmConventionFiles;

    @Parameter(property = "codiqo.llm.autoDiscoveryAgentInstructions")
    private Boolean autoDiscoveryAgentInstructions;

    /** maximum characters of convention files sent to the LLM; 0 disables instruction loading */
    @Parameter(property = "codiqo.llm.conventionFilesMaxChars")
    private Integer llmConventionFilesMaxChars;

    @Parameter(property = "codiqo.llm.seed")
    private Integer llmSeed;

    @Parameter(property = "codiqo.outputDirectory")
    private File outputDirectory;

    @Parameter(property = "codiqo.includeBranches")
    private String includeBranches;

    @Parameter(property = "codiqo.includeAuthorEmails")
    private String includeAuthorEmails;

    @Parameter(property = "codiqo.excludeAuthorEmails")
    private String excludeAuthorEmails;

    @Parameter(property = "codiqo.excludeProjects")
    private String excludeProjects;

    @Parameter(property = "codiqo.excludePaths")
    private String excludePaths;

    @Parameter(property = "codiqo.jdtUseSharedIndex")
    private Boolean jdtUseSharedIndex;

    @Parameter(property = "codiqo.jdtLombokAgent")
    private Boolean jdtLombokAgent;

    @Parameter(property = "codiqo.jdtDebugPort")
    private Integer jdtDebugPort;

    @Parameter(property = "codiqo.jdtSourceExclusions",
            defaultValue = "org.scala-lang, org.apache.kafka, org.apache.pekko, org.apache.spark, org.apache.flink, com.typesafe.akka, com.typesafe, io.gatling, com.lightbend.lagom, com.twitter, org.json4s, org.scalactic, org.scalatest, org.jetbrains.kotlin, org.jetbrains.kotlinx, com.squareup.okhttp3, com.squareup.okio, org.junit.jupiter, org.springframework")
    protected String jdtSourceExclusions;

    @Parameter(property = "codiqo.driverScoreCapMultiplier")
    private Double driverScoreCapMultiplier;

    @Parameter(property = "codiqo.driverFactorMaxDeviation")
    private Double driverFactorMaxDeviation;

    @Parameter(property = "codiqo.driverScoreCapDryRun")
    private Boolean driverScoreCapDryRun;

    @Parameter(property = "codiqo.timeMachineEnabled")
    private Boolean timeMachineEnabled;

    @Parameter(property = "codiqo.moveDetectionEnabled")
    private Boolean moveDetectionEnabled;

    @Parameter(property = "codiqo.moveSimilarityThreshold")
    private Double moveSimilarityThreshold;

    @Parameter(property = "codiqo.movedLineCoefficient")
    private Double movedLineCoefficient;
    @Override
    @SuppressWarnings("deprecation")
    public final Collection<File> apply(Artifact artifact) {
        for (;;) {
            try {
                /**
                 * codiqo extension artifacts (time-machine, coverage-injector, eventspy) are hosted on the repository
                 * the plugin itself was resolved from (a pluginRepository, e.g. central-snapshots), which the analyzed
                 * project's <repositories> typically does not list — so plugin repositories are consulted as fallback
                 */
                Map<String, RemoteRepository> repositories = Maps.newLinkedHashMap();
                for (RemoteRepository repo : ListUtils.union(remoteRepos, remotePluginRepos)) {
                    repositories.putIfAbsent(repo.getId(), repo);
                }

                CollectRequest collect = new CollectRequest();
                collect.setRoot(new Dependency(artifact, null));
                collect.setRepositories(List.copyOf(repositories.values()));
                DependencyRequest req = new DependencyRequest(collect, null);
                DependencyResult result = repositorySystem.resolveDependencies(mavenSession.getRepositorySession(), req);
                return result
                        .getArtifactResults()
                        .stream()
                        .map(ArtifactResult::getArtifact)
                        .map(Artifact::getFile)
                        .toList();
            } catch (Exception err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }
    @Override
    public final void execute() throws MojoExecutionException, MojoFailureException {
        RunArgs args = MojoSettings.runArgs(this, mojoExecution, defaults -> {
            defaults.setBuildTool(BuildTool.MAVEN);
            defaults.setReviewTraceDirectory(new File(project.getBuild().getDirectory(), CODIQO_BUILD_DIRECTORY));
        });
        try (InputStream stream = getClass().getClassLoader().getResourceAsStream("codiqo.versions")) {
            if (Objects.isNull(stream)) {
                throw new MojoExecutionException("resource not found on plugin classpath: codiqo.versions");
            }
            Properties versions = new Properties();
            versions.load(stream);
            if (args.isJdtLombokAgent()) {
                args.getAgents().addAll(apply(new DefaultArtifact(LOMBOK_GROUP_ID, LOMBOK_ARTIFACT_ID, JAR_EXTENSION, requiredVersion(versions, "lombok.version"))));
            }
            forkExtensions = MavenFork.Extensions.resolve(this, versions, args, getLog());
        } catch (IOException err) {
            throw new MojoExecutionException(err);
        }
        try (Repository orig = JGit.openRepository(project.getBasedir())) {
            args.setGit(orig);
            doPrepare(args);
            doExecute(args);
        } catch (Exception err) {
            throw new MojoFailureException(err);
        } finally {
            args.getProjects().forEach(prj -> {
                try {
                    prj.close();
                } catch (IOException e) {
                    getLog().warn("failed to close project: " + project.getName(), e);
                }
            });
            FileUtils.deleteQuietly(args.getTimeMachineMetaDir());
        }
    }
    protected void doPrepare(RunArgs args) throws Exception {
        hiding = SourceHiding.of(BooleanUtils.isTrue(sourceHidden), Env.resolve(sourceHashKey));
        if (StringUtils.isEmpty(args.getDefaultBranch())) {
            JGit.detectDefaultBranch(args.getGit()).ifPresent(args::setDefaultBranch);
        }
        if (args.getRemoteUrls().isEmpty()) {
            args.setRemoteUrls(JGit.detectRemoteUrls(args.getGit()));
        }
    }
    /** the goal's work, once the run's settings are in place ({@link #doPrepare}) */
    protected abstract void doExecute(RunArgs args) throws Exception;
    protected ClientInfoModel clientInfo() {
        ClientInfoModel toReturn = new ClientInfoModel();
        toReturn.setBuildTool(ClientInfoModel.BuildToolEnum.MAVEN);
        toReturn.setVersion(runtimeInformation.getMavenVersion());
        toReturn.setName("codiqo-maven-plugin");
        return toReturn;
    }
    protected SourceHiding sourceHiding() {
        return hiding;
    }
    /** Aether normalises a null version to the empty string, so a missing entry resolves to nothing with no signal why */
    public static String requiredVersion(Properties versions, String key) {
        return Objects.requireNonNull(versions.getProperty(key), key + " missing from codiqo.versions on the plugin classpath");
    }
}
