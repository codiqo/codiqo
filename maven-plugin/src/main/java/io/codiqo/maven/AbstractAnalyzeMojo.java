package io.codiqo.maven;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

import javax.inject.Inject;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.input.BoundedReader;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingRequest;
import org.apache.maven.project.ProjectBuildingResult;
import org.apache.maven.rtinfo.RuntimeInformation;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.io.xpp3.SettingsXpp3Writer;
import org.apache.maven.shared.invoker.DefaultInvocationRequest;
import org.apache.maven.shared.invoker.DefaultInvoker;
import org.apache.maven.shared.invoker.InvocationOutputHandler;
import org.apache.maven.shared.invoker.InvocationRequest;
import org.apache.maven.shared.invoker.InvocationResult;
import org.apache.maven.shared.invoker.Invoker;
import org.apache.maven.shared.invoker.PrintStreamHandler;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.LocalRepositoryManager;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.transport.HttpTransport;
import org.eclipse.jgit.transport.TagOpt;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.EvictingQueue;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;

import io.codiqo.api.BuildTool;
import io.codiqo.api.ClassGraphSpec;
import io.codiqo.api.MavenProjectSpec;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.logging.Log;
import io.codiqo.api.testing.TestRecords;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.core.ClassGraphWrapper;
import io.codiqo.maven.coverage.CoverageInjectorConfig;
import io.codiqo.maven.eventspy.BuildFailureConfig;
import io.codiqo.maven.eventspy.BuildProgressConfig;
import io.codiqo.maven.eventspy.CompileReport;
import io.codiqo.maven.logging.MavenLogFactory;
import io.codiqo.maven.surefire.SurefireInjectorConfig;
import io.codiqo.maven.timemachine.TimeMachineConfig;
import io.codiqo.submit.CommitBuildFailedException;
import io.codiqo.submit.SourceHiding;
import io.codiqo.submit.outcome.BuildFailureClassifier;
import io.codiqo.submit.outcome.CompileFailure;
import io.codiqo.util.Env;
import io.codiqo.util.JGit;
import io.codiqo.util.ProgressStage;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Value;

public abstract class AbstractAnalyzeMojo extends AbstractMojo implements Function<Artifact, Collection<File>> {
    private static final Set<String> NON_CODE_PACKAGINGS = Set.of("pom", "bom");
    private static final String JAR_EXTENSION = "jar";
    /** the environment variable the fork inherits its JVM's options from, without codiqo.forkMavenOpts */
    private static final String MAVEN_OPTS_VARIABLE = "MAVEN_OPTS";

    private static final String LOMBOK_GROUP_ID = "org.projectlombok";
    private static final String LOMBOK_ARTIFACT_ID = "lombok";

    private static final String CODIQO_GROUP_ID = "io.codiqo";
    private static final String TIME_MACHINE_ARTIFACT_ID = "codiqo-maven-time-machine";
    private static final String COVERAGE_INJECTOR_ARTIFACT_ID = "codiqo-maven-coverage-injector";
    private static final String SUREFIRE_INJECTOR_ARTIFACT_ID = "codiqo-maven-surefire-injector";
    private static final String BUILD_EVENTSPY_ARTIFACT_ID = "codiqo-maven-build-eventspy";
    private static final Duration FORK_STOP_GRACE = Duration.ofSeconds(30);

    private static final String JACOCO_GROUP_ID = "org.jacoco";
    private static final String JACOCO_AGENT_ARTIFACT_ID = "org.jacoco.agent";
    private static final String JACOCO_AGENT_CLASSIFIER = "runtime";
    private static final String JACOCO_EXEC_FILE = "jacoco.exec";

    private static final String MAVEN_EXT_CLASS_PATH = "maven.ext.class.path";
    private static final String SOURCES_CLASSIFIER = "sources";
    private static final String SOURCES_JAR_SUFFIX = "-" + SOURCES_CLASSIFIER + FilenameUtils.EXTENSION_SEPARATOR_STR + JAR_EXTENSION;
    /**
     * protocols the language server's resolver can actually transport, read off the two transporters Maven ships:
     * FileTransporter accepts "file", HttpTransporter accepts "http" and "https", both by equalsIgnoreCase on
     * RemoteRepository.getProtocol(). WagonTransporter would accept more, but only for wagons registered in that
     * process — which is precisely what m2e lacks, so it cannot be counted on.
     */
    private static final Set<String> M2E_TRANSPORTABLE_PROTOCOLS = Set.of("file", "http", "https");
    private static final String PRIVATE_REPOSITORY_PREFIX = "codiqo-m2-";

    /**
     * how long surefire waits for a forked test JVM to exit after it is done with it. tests that leak non-daemon
     * threads (a Spring context, a scheduler, a connection pool) keep the process alive past the last test, and
     * surefire cannot force-kill it until this elapses. it has to be generous enough for such a context to unwind and
     * run the JaCoCo agent's dumponexit hook, or the module yields no coverage data at all; surefire's own default of
     * 30s is too tight for a large reactor. NOTE the user property is `surefire.exitTimeout` — the parameter name
     * (forkedProcessExitTimeoutInSeconds) is NOT accepted on the command line and is silently ignored.
     */
    private static final long FORK_EXIT_GRACE_SECONDS = 120L;
    /**
     * How long before the build's own deadline surefire must end a test JVM: its exit grace plus a minute for the rest of
     * the build (forkTimeoutSeconds)
     */
    private static final Duration TEST_FORK_DEADLINE_MARGIN = Duration.ofSeconds(FORK_EXIT_GRACE_SECONDS).plusMinutes(1);
    private static final long MIN_TEST_FORK_SECONDS = 60L;

    /**
     * The directory in the build's output where the plugin writes what it leaves behind, the review's trace among
     * them: Maven names the build's output directory, so the default comes from the project rather than from RunArgs.
     */
    private static final String CODIQO_BUILD_DIRECTORY = "codiqo";

    private Collection<File> timeMachineExtensionJars;
    private Collection<File> coverageInjectorJars;
    private Collection<File> surefireInjectorJars;
    private Collection<File> buildEventSpyJars;
    private File jacocoAgentJar;
    /** where the forked build's coverage guard names the first module whose tests ran without the agent; per build */
    private File uninstrumentedReportFile;
    /** where the test agent in every test JVM of the forked build leaves its record (TestRecords); per build */
    protected File testRecordDirectory;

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

    @Parameter(property = "codiqo.jdtIncludeDecompiledSources")
    private Boolean jdtIncludeDecompiledSources;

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
            String codiqoVersion = requiredVersion(versions, "codiqo.version");

            if (args.isJdtLombokAgent()) {
                args.getAgents().addAll(apply(new DefaultArtifact(LOMBOK_GROUP_ID, LOMBOK_ARTIFACT_ID, JAR_EXTENSION, requiredVersion(versions, "lombok.version"))));
            }
            timeMachineExtensionJars = apply(new DefaultArtifact(CODIQO_GROUP_ID, TIME_MACHINE_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));

            /**
             * best-effort: the build-failure EventSpy is a purely diagnostic extension injected on every fork. if it
             * cannot be resolved (offline build, private mirror without the artifact), leave the jars null — buildProject
             * then falls back to scraping the console log instead of aborting the whole analysis.
             */
            try {
                buildEventSpyJars = apply(new DefaultArtifact(CODIQO_GROUP_ID, BUILD_EVENTSPY_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));
            } catch (Exception err) {
                getLog().debug("build-failure eventspy resolution failed", err);
            }

            if (BooleanUtils.negate(args.isIgnoreCoverage())) {
                /**
                 * agent resolution is best-effort: apply() sneaky-throws on an unresolvable artifact (offline build,
                 * private mirror without the runtime classifier), so catch it here and leave the jar null — coverage
                 * auto-injection then stays off instead of aborting the whole analysis. resolve the injector extension
                 * before the agent so a non-null agent jar always implies the injector jars are present too.
                 */
                try {
                    coverageInjectorJars = apply(new DefaultArtifact(CODIQO_GROUP_ID, COVERAGE_INJECTOR_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));
                    apply(new DefaultArtifact(JACOCO_GROUP_ID, JACOCO_AGENT_ARTIFACT_ID, JACOCO_AGENT_CLASSIFIER, JAR_EXTENSION, requiredVersion(versions, "jacoco.version")))
                            .stream()
                            .filter(jar -> BooleanUtils.and(new boolean[]{
                                    jar.getName().startsWith(JACOCO_AGENT_ARTIFACT_ID + "-"),
                                    jar.getName().endsWith("-" + JACOCO_AGENT_CLASSIFIER + FilenameUtils.EXTENSION_SEPARATOR_STR + JAR_EXTENSION)}))
                            .findFirst()
                            .ifPresent(jar -> jacocoAgentJar = jar);
                } catch (Exception err) {
                    getLog().warn("coverage auto-injection artifact resolution failed", err);
                }
                if (Objects.isNull(jacocoAgentJar)) {
                    getLog().warn(String.format("could not resolve %s:%s:%s; coverage auto-injection disabled", JACOCO_GROUP_ID, JACOCO_AGENT_ARTIFACT_ID, JACOCO_AGENT_CLASSIFIER));
                }

                /**
                 * best-effort like the other extensions: apply() sneaky-throws on an unresolvable artifact, so catch it
                 * and leave the jars null — the per-test timeout then stays off instead of aborting the analysis. only
                 * resolved when the timeout is actually going to be applied (tests run only on this coverage path).
                 */
                Duration perTestTimeout = args.getPerTestTimeout();
                if (Objects.nonNull(perTestTimeout) && perTestTimeout.compareTo(Duration.ZERO) > 0) {
                    try {
                        surefireInjectorJars = apply(new DefaultArtifact(CODIQO_GROUP_ID, SUREFIRE_INJECTOR_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));
                    } catch (Exception err) {
                        getLog().warn("per-test timeout injector artifact resolution failed", err);
                    }
                }
            }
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
    protected ClassGraphSpec scanProjects(RunArgs args, Collection<MavenProject> projects) {
        Set<URI> jars = Sets.newLinkedHashSet();
        projects.stream()
                .filter(reactor -> BooleanUtils.negate(NON_CODE_PACKAGINGS.contains(reactor.getPackaging())))
                .filter(reactor -> {
                    if (args.isExcludedProject(reactor.getGroupId(), reactor.getArtifactId())) {
                        getLog().info("excluding module " + reactor.getGroupId() + ":" + reactor.getArtifactId() + " (codiqo.excludeProjects)");
                        args.getExcludedProjectDirs().add(reactor.getBasedir());
                        return false;
                    }
                    return true;
                })
                .filter(reactor -> CollectionUtils.isEmpty(reactor.getModules())).filter(reactor -> {
                    for (;;) {
                        try {
                            return BooleanUtils.or(new boolean[] {
                                    CollectionUtils.isNotEmpty(reactor.getCompileClasspathElements()),
                                    CollectionUtils.isNotEmpty(reactor.getTestClasspathElements()),
                            });
                        } catch (Exception err) {
                            ExceptionUtils.wrapAndThrow(err);
                        }
                    }
                }).forEach(prj -> {
                    MavenProjectWrapper toReturn = new MavenProjectWrapper();
                    toReturn.setId(prj.getId());
                    toReturn.setCode(prj.getGroupId() + ":" + prj.getArtifactId());
                    toReturn.setGroupId(prj.getGroupId());
                    toReturn.setArtifactId(prj.getArtifactId());
                    toReturn.setName(prj.getName());
                    toReturn.setPackaging(prj.getPackaging());
                    toReturn.setDescription(prj.getDescription());
                    toReturn.setVersion(prj.getVersion());
                    toReturn.setBaseDirectory(prj.getBasedir());
                    toReturn.setOutputDirectory(new File(prj.getBuild().getOutputDirectory()));
                    for (Entry<Object, Object> entry : prj.getProperties().entrySet()) {
                        toReturn.getProperties().put(entry.getKey().toString(), entry.getValue().toString());
                    }
                    if (Objects.nonNull(prj.getParent())) {
                        toReturn.setParent(Optional.of(prj.getParent().getId()));
                    }
                    File jacocoDestFile = new File(prj.getBuild().getDirectory(), JACOCO_EXEC_FILE);
                    if (jacocoDestFile.exists()) {
                        toReturn.setCoverage(Optional.of(jacocoDestFile));
                    }

                    toReturn.getTestReportDirectories().addAll(TestReportDirectories.resolve(prj));
                    try {
                        prj.getCompileSourceRoots().forEach(root -> {
                            File file = new File(root);
                            toReturn.getDeclaredSourceRoots().add(file);
                            if (file.exists()) {
                                toReturn.getCompileSourceRoots().add(file);
                            }
                        });
                        prj.getCompileClasspathElements().forEach(element -> {
                            File file = new File(element);
                            if (file.exists()) {
                                toReturn.getCompileClasspathElements().add(file);
                                jars.add(file.toURI());
                            }
                        });
                    } catch (DependencyResolutionRequiredException err) {
                        ExceptionUtils.wrapAndThrow(err);
                    }
                    try {
                        prj.getTestCompileSourceRoots().forEach(root -> {
                            File file = new File(root);
                            toReturn.getDeclaredTestSourceRoots().add(file);
                            if (file.exists()) {
                                toReturn.getTestCompileSourceRoots().add(file);
                            }
                        });
                        prj.getTestClasspathElements().forEach(element -> {
                            File file = new File(element);
                            if (file.exists()) {
                                toReturn.getTestClasspathElements().add(file);
                                jars.add(file.toURI());
                            }
                        });
                    } catch (DependencyResolutionRequiredException err) {
                        ExceptionUtils.wrapAndThrow(err);
                    }
                    prj.getArtifacts().forEach(artifact -> {
                        File file = artifact.getFile();
                        if (Objects.nonNull(file) && file.exists()) {
                            toReturn.getArtifacts().forcePut(artifact, file);
                        }
                    });
                    args.getProjects().add(toReturn);
                });

        StopWatch stopWatch = StopWatch.createStarted();
        ClassGraphSpec graphSpec = ClassGraphWrapper.scan(jars);
        args.getProjects().forEach(spec -> {
            if (spec instanceof MavenProjectWrapper wrapper) {
                wrapper.setScan(graphSpec);
            }
        });

        stopWatch.stop();
        getLog().info(String.format(Locale.ROOT, "configured maven projects in %s, classgraph classes: %d", stopWatch, graphSpec.getAllClasses().size()));
        return graphSpec;
    }
    protected void requireResolvableCommit(RunArgs args, String commitId) throws Exception {
        if (Objects.isNull(args.getGit().resolve(commitId))) {
            try (Git git = Git.wrap(args.getGit())) {
                git.fetch()
                        .setRemote(Constants.DEFAULT_REMOTE_NAME)
                        .setTagOpt(TagOpt.NO_TAGS)
                        .setTimeout((int) args.getReadTimeout().getSeconds())
                        .setRefSpecs(Constants.R_HEADS + "*", Constants.R_REMOTES + Constants.DEFAULT_REMOTE_NAME + "/" + "*")
                        .setTransportConfigCallback(transport -> {
                            if (transport instanceof HttpTransport http) {
                                http.setTimeout((int) args.getReadTimeout().getSeconds());
                            }
                        }).call();
                if (Objects.isNull(args.getGit().resolve(commitId))) {
                    throw new MojoFailureException("failed to resolve commit ID: " + commitId);
                }
            }
        }
    }
    @VisibleForTesting
    public static void applyForkMavenOpts(InvocationRequest request, String forkMavenOpts) {
        if (StringUtils.isNotBlank(forkMavenOpts)) {
            request.setMavenOpts(forkMavenOpts.trim());
        }
    }
    @SuppressWarnings("deprecation")
    protected InvocationRequest invocationRequest(RunArgs args, boolean timeMachineRequested, Duration targetOffset, BuildPhase phase, Duration deadline) throws IOException {
        File rootPom = new File(args.getGit().getWorkTree(), "pom.xml");
        InvocationRequest request = new DefaultInvocationRequest();
        request.setPomFile(rootPom);
        if (BuildPhase.COMPILE == phase) {
            request.addArgs(List.of(
                    "clean",
                    "package",
                    "-DskipTests=true",
                    "-Djacoco.skip=true",
                    "-Dmaven.javadoc.skip=true",
                    "-Dmdep.analyze.skip=true"));
        } else if (args.isIgnoreCoverage()) {
            request.addArgs(List.of(
                    "verify",
                    "-DskipTests=true",
                    "-Djacoco.skip=true",
                    "-Dmaven.javadoc.skip=true",
                    "-Dmdep.analyze.skip=true"));
        } else {
            long surefireTimeout = forkTimeoutSeconds(args.getTestTimeout(), deadline);
            /**
             * jacoco.skip=true is deliberate: codiqo owns coverage in the fork. the injector extension attaches its
             * own agent to every module (uniform per-module destfile), points the test argLine's agent-property
             * references at the values the POM gives those properties and removes the JaCoCo agents it names, so the
             * project's jacoco — whatever its shape: per-module, aggregated destFile, or misconfigured argLine — puts
             * no agent of its own on a test JVM through them. It also pins skip on the project's own jacoco-maven-plugin,
             * since a POM's own skip setting ({@code <skip>${skipTests}</skip>}) overrides this property.
             */
            request.addArgs(List.of(
                    "verify",
                    "-DskipTests=false",
                    "-DfailIfNoTests=false",
                    "-Djacoco.skip=true",
                    "-Dmaven.test.failure.ignore=true",
                    "-Dmaven.javadoc.skip=true",
                    "-Dmdep.analyze.skip=true",
                    "-Dsurefire.timeout=" + surefireTimeout,
                    "-Dsurefire.exitTimeout=" + FORK_EXIT_GRACE_SECONDS));
        }
        request.setBatchMode(true);
        request.setThreads(String.valueOf(mavenSession.getRequest().getDegreeOfConcurrency()));
        if (Objects.nonNull(args.getJavaHome())) {
            request.setJavaHome(args.getJavaHome());
        }
        if (Objects.nonNull(args.getMavenHome())) {
            request.setMavenHome(args.getMavenHome());
        }
        applyForkMavenOpts(request, forkMavenOpts);

        boolean timeMachineActive = BooleanUtils.and(new boolean[] { StringUtils.isNotBlank(args.getCommitId()), timeMachineRequested });
        boolean injectJacocoAgent = BooleanUtils.and(new boolean[] { BooleanUtils.negate(args.isIgnoreCoverage()), Objects.nonNull(jacocoAgentJar) });
        boolean perTestTimeoutActive = BooleanUtils.negate(args.isIgnoreCoverage())
                && Objects.nonNull(args.getPerTestTimeout())
                && args.getPerTestTimeout().compareTo(Duration.ZERO) > 0;

        /**
         * codiqo core extensions are loaded on the forked build's maven.ext.class.path. the build-failure EventSpy is
         * injected on every run so structured failure detail is always captured (its jar also demotes Error Prone's
         * errors to warnings, see ErrorProneWarnings); the time-machine snapshot resolver
         * (codiqo-maven-time-machine, with the Google/Aether stack), the JaCoCo agent injector
         * (codiqo-maven-coverage-injector), and the per-test timeout injector (codiqo-maven-surefire-injector) are
         * added only when their own feature is active — so a coverage-only run never puts the time-machine resolver on
         * the extension realm, and vice versa.
         */
        List<String> extensionClasspath = Lists.newArrayList();
        Properties props = Optional.ofNullable(request.getProperties()).orElseGet(Properties::new);

        if (CollectionUtils.isNotEmpty(buildEventSpyJars)) {
            extensionClasspath.addAll(extensionJarPaths(buildEventSpyJars));

            File reportFile = File.createTempFile("codiqo-buildfail-", ".log");
            reportFile.deleteOnExit();
            args.setBuildFailureReportFile(reportFile);
            props.setProperty(BuildFailureConfig.PROP_REPORT_FILE, reportFile.getAbsolutePath());
            if (BuildPhase.COMPILE == phase) {
                if (Objects.nonNull(args.getCompileReportFile())) {
                    Files.deleteIfExists(args.getCompileReportFile().toPath());
                }
                File compileReport = File.createTempFile("codiqo-compile-", ".properties");
                compileReport.deleteOnExit();
                args.setCompileReportFile(compileReport);
                props.setProperty(CompileReport.PROP_REPORT_FILE, compileReport.getAbsolutePath());
            }
            if (Objects.nonNull(args.getBuildProgressFile())) {
                props.setProperty(BuildProgressConfig.PROP_PROGRESS_FILE, args.getBuildProgressFile().getAbsolutePath());
            }
        }

        if (timeMachineActive) {
            extensionClasspath.addAll(extensionJarPaths(timeMachineExtensionJars));

            Instant ts = TimeMachineSupport.resolveCommitTimestamp(args);
            FileUtils.deleteQuietly(args.getTimeMachineMetaDir());
            File metaDir = Files.createTempDirectory("codiqo-tm-").toFile();
            args.setTimeMachineMetaDir(metaDir);

            /**
             * a private local repository holding one timestamp per snapshot. Maven maps a -SNAPSHOT to a timestamp
             * through maven-metadata-<repoId>.xml and the -SNAPSHOT alias file in the version directory, and both are
             * overwritten by whichever attempt resolved last — so a repository shared across the back-off ladder
             * accumulates the pins of every rung, and the language server's m2e, which resolves independently, can
             * pick a version this build never used. Clearing every snapshot before each attempt leaves exactly the
             * successful attempt's pins behind, which is what the JDT import then reads.
             *
             * The path is stable per project rather than a fresh temp directory: JDT's shared index is keyed by the
             * absolute path of the jar it indexed, so a new path per commit would miss on every dependency and
             * re-index the whole set each time. Releases are immutable, so they are seeded once and survive; only
             * snapshots are volatile and only they are cleared.
             */
            File localRepository = privateLocalRepository();
            if (localRepository.isDirectory()) {
                /**
                 * the test run builds on the snapshots the compile run pinned at this same offset; clearing them would
                 * make it resolve them all again for nothing
                 */
                if (BuildPhase.COMPILE == phase) {
                    clearSnapshots(localRepository);
                }
            } else {
                FileUtils.forceMkdir(localRepository);
                seedReleaseArtifacts(new File(mavenSession.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir().getAbsolutePath()), localRepository, new MavenLogFactory(getLog()).getLogger(AbstractAnalyzeMojo.class));
            }
            args.setLocalRepositoryDir(localRepository);

            /**
             * The test run keeps the compile run's settings file, which names the same local repository: the language
             * server imports the work tree between the two runs and was started with that file, which m2e reads again
             * whenever it resolves, and a file deleted under it would leave m2e on the user's own settings.
             */
            if (BooleanUtils.or(new boolean[] { BuildPhase.COMPILE == phase, Objects.isNull(args.getMavenUserSettings()) })) {
                FileUtils.deleteQuietly(args.getMavenUserSettings());
                args.setMavenUserSettings(writeLocalRepositorySettings(localRepository));
            }
            request.setLocalRepositoryDirectory(localRepository);

            props.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, DateTimeFormatter.ISO_INSTANT.format(ts));
            props.setProperty(TimeMachineConfig.PROP_META_DIR, metaDir.getAbsolutePath());
            if (targetOffset.compareTo(Duration.ZERO) > 0) {
                props.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, targetOffset.toString());
            }
            getLog().info(String.format("time-machine enabled for commit %s (timestamp: %s, offset: %s, metaDir: %s, localRepository: %s)",
                    args.getCommitId(),
                    ts,
                    targetOffset,
                    metaDir.getAbsolutePath(),
                    localRepository.getAbsolutePath()));
        } else {
            /**
             * a non-time-machine attempt may follow a failed time-machine attempt; drop the failed attempt's
             * sidecar dir so ProjectModelPopulator never attaches its metadata to this build's submission, and
             * stop pointing at the private repository so the fallback resolves LATEST from the shared one —
             * no snapshot is pinned here, so the JDT import stays online against the default local repository. The
             * private repository itself is left on disk: its seeded releases are immutable and the next commit
             * reuses them, and its snapshots are cleared before they are ever read again.
             */
            FileUtils.deleteQuietly(args.getTimeMachineMetaDir());
            args.setTimeMachineMetaDir(null);

            FileUtils.deleteQuietly(args.getMavenUserSettings());
            args.setLocalRepositoryDir(null);
            args.setMavenUserSettings(null);

            /**
             * The latest-snapshots fallback, and the test run that builds on it, give up only the commit's snapshots: a
             * build plugin the POM names without a version must still resolve to the newest release published by the
             * commit. Without the time machine Maven takes the newest release of the day the analysis runs. Spring AI's
             * snapshot repository keeps no old snapshots, so every older commit comes here, and its POM names
             * maven-enforcer-plugin without a version: 3.7.0, released after those commits, fails their builds on a
             * BannedDependencies rule stricter than the 3.6.3 their own builds ran, and each is then excluded as a
             * dependency resolution failure. The extension is therefore loaded with the commit's timestamp and told to
             * leave snapshots to Maven; a run with the time machine disabled pins nothing.
             */
            if (BooleanUtils.and(new boolean[] { StringUtils.isNotBlank(args.getCommitId()), args.isTimeMachineEnabled() })) {
                extensionClasspath.addAll(extensionJarPaths(timeMachineExtensionJars));

                Instant ts = TimeMachineSupport.resolveCommitTimestamp(args);
                props.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, DateTimeFormatter.ISO_INSTANT.format(ts));
                props.setProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS, Boolean.TRUE.toString());
                getLog().info(String.format("time-machine pins versionless build plugins to commit %s (timestamp: %s); snapshots resolve to their latest deploy", args.getCommitId(), ts));
            }
        }

        if (injectJacocoAgent) {
            extensionClasspath.addAll(extensionJarPaths(coverageInjectorJars));

            props.setProperty(CoverageInjectorConfig.PROP_AGENT_JAR, jacocoAgentJar.getAbsolutePath());
            getLog().info("JaCoCo agent injection enabled: " + jacocoAgentJar.getAbsolutePath());

            if (args.isFailOnUninstrumentedModule()) {
                FileUtils.deleteQuietly(uninstrumentedReportFile);
                uninstrumentedReportFile = File.createTempFile("codiqo-uninstrumented-", ".log");
                uninstrumentedReportFile.deleteOnExit();
                props.setProperty(CoverageInjectorConfig.PROP_UNINSTRUMENTED_REPORT, uninstrumentedReportFile.getAbsolutePath());
            }

            FileUtils.deleteQuietly(testRecordDirectory);
            testRecordDirectory = Files.createTempDirectory("codiqo-test-records-").toFile();
            FileUtils.forceDeleteOnExit(testRecordDirectory);
            TestRecords.jvmArgument(testRecordDirectory).ifPresentOrElse(
                    argument -> props.setProperty(CoverageInjectorConfig.PROP_TEST_AGENT, argument),
                    () -> getLog().warn("codiqo's test agent is not packaged as a jar here, so a test JVM the test-run timeout kills loses its coverage"));
        }

        if (perTestTimeoutActive) {
            if (CollectionUtils.isNotEmpty(surefireInjectorJars)) {
                extensionClasspath.addAll(extensionJarPaths(surefireInjectorJars));

                long perTestSeconds = args.getPerTestTimeout().getSeconds();
                props.setProperty(SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS, String.valueOf(perTestSeconds));
                getLog().info(String.format(Locale.ROOT, "per-test timeout injection enabled: %ds per JUnit 5 test method (SAME_THREAD)", perTestSeconds));
            } else {
                getLog().warn("per-test timeout requested but codiqo-maven-surefire-injector could not be resolved — per-test timeout not applied");
            }
        }

        if (CollectionUtils.isNotEmpty(extensionClasspath)) {
            props.setProperty(MAVEN_EXT_CLASS_PATH, Joiner.on(File.pathSeparator).join(extensionClasspath.stream().distinct().toList()));
            request.setProperties(props);
        }
        return request;
    }
    /**
     * surefire's own limit for a test JVM, capped below the build's deadline for this run. A test stuck where no
     * interrupt reaches runs until a limit kills its JVM; surefire's kill ends only that JVM, and the build finishes and
     * is scored, while the build's deadline kills the whole forked build, maybe in the middle of a compile or a jar. Left
     * at testTimeout, a test run started late got surefire's limit after the deadline, so the deadline's kill came first.
     */
    @VisibleForTesting
    public static long forkTimeoutSeconds(Duration testTimeout, Duration deadline) {
        return Math.max(MIN_TEST_FORK_SECONDS, Math.min(testTimeout.getSeconds(), deadline.minus(TEST_FORK_DEADLINE_MARGIN).getSeconds()));
    }
    /** Aether normalises a null version to the empty string, so a missing entry resolves to nothing with no signal why */
    @VisibleForTesting
    public static String requiredVersion(Properties versions, String key) {
        return Objects.requireNonNull(versions.getProperty(key), key + " missing from codiqo.versions on the plugin classpath");
    }
    private static List<String> extensionJarPaths(Collection<File> jars) {
        return jars.stream().map(File::getAbsolutePath).toList();
    }
    /**
     * one repository per analyzed project, stable across commits so JDT's path-keyed shared index keeps hitting,
     * and distinct per project so two analyses on one machine cannot interleave their pins.
     */
    private File privateLocalRepository() {
        String key = DigestUtils.sha1Hex(mavenSession.getTopLevelProject().getBasedir().getAbsolutePath()).substring(0, 12);
        return new File(FileUtils.getTempDirectory(), PRIVATE_REPOSITORY_PREFIX + key);
    }
    /**
     * remove every snapshot from the private repository, leaving the seeded releases in place. Releases are
     * immutable so re-seeding them per attempt would only cost I/O; snapshots are the volatile part, and a stale
     * one is exactly what would let m2e resolve a version this build never used.
     */
    private void clearSnapshots(File localRepository) throws IOException {
        AtomicInteger cleared = new AtomicInteger();

        Files.walkFileTree(localRepository.toPath(), new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFileFailed(Path file, IOException err) {
                getLog().warn(String.format("could not inspect %s while clearing snapshots: %s", file, err.getMessage()));
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (ArtifactUtils.isSnapshot(dir.getFileName().toString())) {
                    FileUtils.deleteDirectory(dir.toFile());
                    cleared.incrementAndGet();
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        getLog().info(String.format(Locale.ROOT, "cleared %d snapshot versions from %s", cleared.get(), localRepository.getAbsolutePath()));
    }
    /**
     * Aether parses the protocol with a regex that also understands compound schemes such as dav:http, so the
     * repository is built and asked rather than the URL being split on "://" — a naive split misreads those and
     * returns the whole string for a URL with no scheme at all.
     */
    private static boolean isUntransportableByM2e(String url) {
        String protocol = new RemoteRepository.Builder("probe", "default", url).build().getProtocol();
        return BooleanUtils.negate(M2E_TRANSPORTABLE_PROTOCOLS.contains(StringUtils.lowerCase(protocol)));
    }
    /**
     * the four resolution-bookkeeping artifacts the local repository layout writes alongside a downloaded file,
     * matched by name because Maven exposes no API that classifies a repository path. Source JARs go too: a hard
     * link would survive purgeNonJavaSourceJars and hand the language server the very file that purge removes.
     */
    private static boolean isSeedable(String fileName) {
        return BooleanUtils.negate(BooleanUtils.or(new boolean[] {
                Strings.CS.startsWith(fileName, "maven-metadata"),
                Strings.CS.endsWith(fileName, ".lastUpdated"),
                Strings.CS.equals(fileName, "resolver-status.properties"),
                Strings.CS.equals(fileName, "_remote.repositories"),
                Strings.CS.endsWith(fileName, SOURCES_JAR_SUFFIX) }));
    }
    /**
     * m2e reads its own user settings, not the forked build's -Dmaven.repo.local, so the only way to point the
     * language server at this attempt's private repository is a settings file naming it. That file must EXTEND the
     * host settings rather than replace them: jdt.ls treats userSettings as the whole user configuration, and the
     * mirrors, servers and registry properties in ~/.m2/settings.xml exist precisely because m2e is a separate
     * process — drop them and a project whose POMs declare ${artifact.registry.url} has no way to interpolate or
     * reach that repository, which is the zero-callers failure this whole mechanism is meant to remove. The
     * session's effective settings are already the merge of global and user files, so clone them (mutating the
     * session's own instance would leak the private repository into the host build) and override one field.
     */
    private File writeLocalRepositorySettings(File localRepository) throws IOException {
        File settingsFile = File.createTempFile("codiqo-m2-settings-", ".xml");
        settingsFile.deleteOnExit();

        /**
         * m2e gets the host settings with the local repository redirected, because it must be able to fetch what
         * the fork did not happen to leave behind — plugin descriptors read for lifecycle mapping, a parent reached
         * before the POM's own <repositories>. Denying it that produces a workspace with no Java project at all,
         * which is the zero-callers failure this mechanism exists to remove. Snapshot pinning does not depend on
         * the network being closed: the private repository holds one timestamp per snapshot in freshly written
         * maven-metadata, and updateSnapshots stays off, so m2e resolves the pins the fork built against.
         *
         * Repositories m2e cannot transport are dropped rather than passed through. Aether ships http/https/file
         * only, and a URL like artifactregistry:// is served by a .mvn/extensions.xml wagon that m2e never loads;
         * left in, every resolution through it fails and the import collapses. Dropping them costs nothing it
         * could have used, and the clone keeps the mirrors and credentials for the ones it can.
         */
        Settings settings = mavenSession.getSettings().clone();
        settings.setLocalRepository(localRepository.getAbsolutePath());
        settings.getMirrors().removeIf(mirror -> isUntransportableByM2e(mirror.getUrl()));
        settings.getProfiles().forEach(profile -> {
            profile.getRepositories().removeIf(repository -> isUntransportableByM2e(repository.getUrl()));
            profile.getPluginRepositories().removeIf(repository -> isUntransportableByM2e(repository.getUrl()));
        });

        try (Writer writer = Files.newBufferedWriter(settingsFile.toPath(), StandardCharsets.UTF_8)) {
            new SettingsXpp3Writer().write(writer, settings);
        }
        /**
         * the clone carries the host's server credentials, so the file is restricted to this user. The owner grant
         * is attempted whatever the deny returned: leaving the file unreadable by its owner too would stop the
         * language server reading its own settings. Warned rather than thrown because Windows and FAT/CIFS mounts
         * cannot deny read at all; on POSIX createTempFile has already created it owner-only.
         */
        boolean deniedForAll = settingsFile.setReadable(false, false);
        if (BooleanUtils.negate(settingsFile.setReadable(true, true))) {
            getLog().warn("could not grant owner read on " + settingsFile.getAbsolutePath()
                    + ", which the language server has to read — its permissions are whatever the filesystem left");
        } else if (BooleanUtils.negate(deniedForAll)) {
            getLog().warn("could not restrict permissions on " + settingsFile.getAbsolutePath()
                    + ", which carries the host's server credentials — the filesystem does not support it");
        }
        return settingsFile;
    }
    protected void warnIfHostTimeMachineMissing() {
        /**
         * the extension's core realm is not visible from the plugin realm, so a Class.forName probe always fails
         * even when the extension is active; detect it the same way the re-launch hint loads it — via the host
         * Maven's maven.ext.class.path
         */
        if (Strings.CS.contains(System.getProperty(MAVEN_EXT_CLASS_PATH), TIME_MACHINE_ARTIFACT_ID)) {
            return;
        }
        getLog().warn(String.format(
                "codiqo-maven-time-machine is not loaded in the host Maven — host-side POM model building resolves LATEST snapshots and may fail on historical commits whose POMs no longer interpolate against them. relaunch with: -Dmaven.ext.class.path=%s",
                Joiner.on(File.pathSeparator).join(extensionJarPaths(timeMachineExtensionJars))));
    }
    protected ForkRun buildProject(
            RunArgs args,
            InvocationRequest request,
            ProjectBuildingRequest buildingRequest,
            BuildPhase phase,
            Duration timeout) throws Exception {
        File rootPom = new File(args.getGit().getWorkTree(), "pom.xml");
        if (BuildPhase.COMPILE == phase) {
            args.setCompilerFindings(Lists.newArrayList());
        }

        CapturingOutputHandler sysout = new CapturingOutputHandler(new PrintStreamHandler(System.out, false), args.getBuildErrorCaptureLimit());
        CapturingOutputHandler syserr = new CapturingOutputHandler(new PrintStreamHandler(System.err, false), args.getBuildErrorCaptureLimit());
        request.setOutputHandler(sysout);
        request.setErrorHandler(syserr);

        Invoker invoker = new DefaultInvoker();
        Set<Long> beforeFork = ForkProcessTree.snapshot();
        boolean timedOut = false;
        InvocationResult result;
        /**
         * the deadline is enforced here rather than with the request's own timeout, which kills only the launching
         * shell and leaves the forked Maven and its test JVMs running — see ForkProcessTree
         */
        StopWatch took = StopWatch.createStarted();
        try (ExecutorService runner = Executors.newSingleThreadExecutor(); ProgressStage stage = ProgressStage.start(args, phase.getStage())) {
            Future<InvocationResult> run = runner.submit(() -> invoker.execute(request));
            try {
                result = run.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException err) {
                timedOut = true;
                int stopped = ForkProcessTree.stop(beforeFork, FORK_STOP_GRACE);
                getLog().warn(String.format(Locale.ROOT, "fork build reached its deadline, stopped %d process(es)", stopped));
                result = run.get();
            } catch (ExecutionException err) {
                throw err.getCause() instanceof Exception cause ? cause : err;
            }
            if (timedOut) {
                stage.detail("timed out after " + timeout);
            } else if (result.getExitCode() == 0) {
                stage.succeeded();
            } else {
                stage.detail("exit code " + result.getExitCode());
            }
        }
        took.stop();

        if (timedOut || result.getExitCode() != 0) {
            /**
             * A module whose tests ran without the coverage agent is codiqo's failure, not the commit's: classified as a
             * build failure it would be scored in degraded mode as one the author broke, as a production commit once was,
             * and retried down the time-machine ladder for nothing. The run fails instead, which cancels the review.
             */
            if (Objects.nonNull(uninstrumentedReportFile) && uninstrumentedReportFile.length() > 0L) {
                throw new MojoExecutionException("coverage is required (codiqo.failOnUninstrumentedModule) and the analysis build cannot measure it: "
                        + Joiner.on("; ").join(FileUtils.readLines(uninstrumentedReportFile, StandardCharsets.UTF_8)));
            }
            /**
             * A fork whose JVM could not start on the options codiqo gave it is the machine's failure, not the commit's:
             * Maven printed nothing, the launcher's last words are that the JVM could not be created
             * (BuildFailureClassifier.isJvmNotCreated), and the fork's JDK refuses codiqo.forkMavenOpts or the inherited
             * MAVEN_OPTS on their own (Maven.refusesForkOptions), most often over an option the older Java of
             * codiqo.javaHome does not know. Read as a failed build it would be scored as one the author broke, on every
             * commit, and down the whole time-machine ladder. The run fails instead, quoting the refused options by name.
             * A JVM that starts on those options alone failed on the commit's own .mvn/jvm.config, which is its author's
             * build: halting on it would hold back the commit that fixes it.
             */
            if (BooleanUtils.and(new boolean[] { sysout.printedNothing(), syserr.jvmNotCreated() })
                    && Maven.refusesForkOptions(Optional.ofNullable(args.getJavaHome()).orElseGet(SystemUtils::getJavaHome),
                            StringUtils.defaultIfBlank(forkMavenOpts, System.getenv(MAVEN_OPTS_VARIABLE)))) {
                throw new MojoExecutionException(String.format(Locale.ROOT,
                        "the analysis build's JVM could not start, which is not the commit's doing (refused: %s); it is started on codiqo.javaHome with codiqo.forkMavenOpts or, without them, MAVEN_OPTS",
                        StringUtils.defaultIfEmpty(Joiner.on("; ").join(syserr.refusedJvmOptions()), "no option named")));
            }
            /**
             * javac or Error Prone crashing is the toolchain failing, not the commit: the fork runs Error Prone's checks as
             * warnings, so only the plugin itself breaking (an Error Prone release that does not support the JDK) ends a
             * compile this way. Classified as a build failure it would be scored as one the author broke. Only the
             * compile run is read for it: the test run compiles nothing the compile run did not, and it prints the tests'
             * own output, where a test of an annotation processor or of a build plugin prints the same words, which would
             * halt the project over a test run that failed for any other reason.
             */
            if (BuildPhase.COMPILE == phase) {
                Optional<String> compilerCrash = sysout.compilerCrashLine().or(syserr::compilerCrashLine);
                if (compilerCrash.isPresent()) {
                    throw new MojoExecutionException("the compiler crashed in the analysis build, which is not the commit's doing: " + compilerCrash.get());
                }
            }
            if (timedOut) {
                String reason = "fork build timed out after " + timeout;
                /**
                 * A test run that reached the deadline after its tests started is scored from what it wrote: the compile
                 * run built every module, and a test the commit hangs where no interrupt reaches would time out on every
                 * run of a commit that cannot change. One that never started a test JVM (no budget left, or stuck
                 * downloading a provider) or ran without coverage tells nothing about the tests and stays the timeout it
                 * was. surefire.timeout is capped below this deadline (forkTimeout), so a hung test JVM is usually ended by
                 * surefire first and the build finishes; this kill lands only when the rest of the build overruns.
                 */
                if (BooleanUtils.and(new boolean[] { BuildPhase.TESTS == phase, BooleanUtils.negate(args.isIgnoreCoverage()), sysout.testsStarted() })) {
                    getLog().warn(reason + "; the commit is scored from the tests that finished");
                    addCompilerFindings(args, sysout);
                    return new ForkRun(
                            new BuildOutcome.TestsCutShort(TimeMachineSupport.withHostPinning(args, getLog(), () -> projectBuilder.build(rootPom, buildingRequest)),
                                    "the test run reached the build's deadline (" + timeout + ")"),
                            took.getDuration());
                }
                if (args.isSkipOnBuildFailure()) {
                    getLog().warn(reason + ", skipping with category " + AnalysisExcludeCategory.BUILD_FAILURE);
                    return new ForkRun(skipped(args, reason, AnalysisExcludeCategory.BUILD_FAILURE, true, CompileFailure.none(), sysout, syserr), took.getDuration());
                }
                /**
                 * proceeding here would score a reactor whose `clean` already wiped target/ for every module the
                 * timeout stopped from building — missing coverage and missing classes read as a small, clean commit
                 * rather than as the failure it is. skipOnBuildFailure=false asks for a hard error, so raise one.
                 */
                throw new MojoExecutionException(reason, result.getExecutionException());
            } else if (args.isSkipOnBuildFailure()) {
                String reason = sysout.firstErrorLine()
                        .or(syserr::firstErrorLine)
                        .orElse("fork build failed (exit code " + result.getExitCode() + ")");
                List<String> helpLines = Lists.newArrayList();
                helpLines.addAll(sysout.helpUrlLines());
                helpLines.addAll(syserr.helpUrlLines());
                AnalysisExcludeCategory category = Maven.classifyForkFailure(helpLines, buildFailureDetail(args, sysout, syserr).orElse(reason));
                getLog().warn(String.format(Locale.ROOT, "fork build failed (exit code %d), skipping with category %s: %s", result.getExitCode(), category, reason));
                return new ForkRun(skipped(args, reason, category, false, compileFailure(args, phase), sysout, syserr), took.getDuration());
            } else {
                throw new CommitBuildFailedException("maven build failed in fork, and codiqo.skipOnBuildFailure is false", result.getExecutionException());
            }
        }

        addCompilerFindings(args, sysout);
        return new ForkRun(
                new BuildOutcome.Proceeded(TimeMachineSupport.withHostPinning(args, getLog(), () -> projectBuilder.build(rootPom, buildingRequest))),
                took.getDuration());
    }
    /**
     * The compile run prints every Error Prone warning; the test run prints them again only for the modules it
     * recompiles, so its findings are added to the compile run's rather than replacing them.
     */
    private void addCompilerFindings(RunArgs args, CapturingOutputHandler sysout) throws IOException {
        Set<CompilerFinding> findings = Sets.newLinkedHashSet(args.getCompilerFindings());
        findings.addAll(ErrorProneWarnings.findings(sysout.errorProneWarningLines(), args.getGit().getWorkTree()));
        args.setCompilerFindings(Lists.newArrayList(findings));
        if (CollectionUtils.isNotEmpty(args.getCompilerFindings())) {
            getLog().info(String.format(Locale.ROOT, "the build reported %d Error Prone findings", args.getCompilerFindings().size()));
        }
    }
    private Optional<String> buildFailureDetail(RunArgs args, CapturingOutputHandler sysout, CapturingOutputHandler syserr) {
        return readBuildFailureReport(args)
                .or(sysout::capturedDetail)
                .or(syserr::capturedDetail);
    }
    /**
     * The builder is chained rather than held in a variable, because its type must not be named in this file. PMD reads
     * {@link BuildOutcome} from this source, where Lombok has not generated {@code Skipped.SkippedBuilder}, and a
     * variable of that type stopped PMD 7.29 on this whole file with "Disambiguation pass should resolve everything
     * except qualified ctor calls", so none of the build's PMD rules checked it.
     */
    private BuildOutcome.Skipped skipped(RunArgs args, String reason, AnalysisExcludeCategory category, boolean timedOut,
            CompileFailure compileFailure, CapturingOutputHandler sysout, CapturingOutputHandler syserr) {
        return buildFailureDetail(args, sysout, syserr)
                .map(detail -> BuildOutcome.Skipped.builder().detail(detail))
                .orElseGet(BuildOutcome.Skipped::builder)
                .reason(reason)
                .category(category)
                .timedOut(timedOut)
                .compileFailure(compileFailure)
                .build();
    }
    private Optional<String> readBuildFailureReport(RunArgs args) {
        File reportFile = args.getBuildFailureReportFile();
        if (Objects.nonNull(reportFile) && reportFile.isFile() && reportFile.length() > 0L) {
            try (BoundedReader reader = new BoundedReader(Files.newBufferedReader(reportFile.toPath()), args.getBuildErrorCaptureLimit())) {
                String content = IOUtils.toString(reader);
                return StringUtils.isNotEmpty(content) ? Optional.of(content) : Optional.empty();
            } catch (IOException err) {
                getLog().debug("failed to read build-failure report " + reportFile, err);
            }
        }
        return Optional.empty();
    }
    protected BuildOutcome resolveDependenciesOffline(RunArgs args) throws Exception {
        File rootPom = new File(args.getGit().getWorkTree(), "pom.xml");

        ProjectBuildingRequest request = Maven.buildingRequest(mavenSession);
        Properties systemProperties = new Properties();
        if (Objects.nonNull(request.getSystemProperties())) {
            systemProperties.putAll(request.getSystemProperties());
        }
        systemProperties.putAll(Maven.detectOsProperties());
        request.setSystemProperties(systemProperties);
        Maven.pinMultiModuleProjectDirectory(request, args.getGit().getWorkTree());
        if (Objects.nonNull(args.getJavaHome())) {
            Maven.pinJdk(request, args.getJavaHome());
        }

        if (StringUtils.isNotBlank(args.getCommitId())) {
            request.setResolveDependencies(false);
        }
        if (Objects.nonNull(args.getTimeMachineTargetOffset())) {
            Maven.isolateRepositorySession(request);
        }
        if (Objects.nonNull(args.getLocalRepositoryDir())) {
            Maven.pinLocalRepository(repositorySystem, request, args.getLocalRepositoryDir());
        }

        try {
            return new BuildOutcome.Proceeded(TimeMachineSupport.withHostPinning(args, getLog(), () -> projectBuilder.build(rootPom, request)));
        } catch (ProjectBuildingException pbe) {
            return classifyProjectBuildingException(pbe);
        }
    }
    protected Optional<BuildOutcome.Skipped> buildAndCollectModules(
            MavenProject parent,
            File baseDir,
            ProjectBuildingRequest buildingRequest,
            RunArgs args,
            Collection<MavenProject> collected) throws Exception {
        ReactorWorkspaceReader reactor = ReactorWorkspaceReader.fromPoms(parent.getFile(), getLog()::warn);

        ProjectBuildingRequest reactorRequest = new DefaultProjectBuildingRequest(buildingRequest);
        reactorRequest.setResolveDependencies(false);
        Maven.isolateRepositorySession(reactorRequest);
        if (Objects.nonNull(args.getLocalRepositoryDir())) {
            Maven.pinLocalRepository(repositorySystem, reactorRequest, args.getLocalRepositoryDir());
        }
        Maven.attachReactor(reactorRequest, reactor);
        reactor.add(parent);
        readReactor(parent, baseDir, reactorRequest, args, reactor, visitedFrom(parent.getFile()));

        /**
         * One isolated session for the whole walk, each module building on a fresh cache of its own (below). The
         * session's data records the remote checks the session made (a repository's prefix file, a snapshot's
         * metadata, the verification of an artifact cached from a repository the module does not name) and holds the
         * dependency collector's thread pool. Isolated per module, every module made those checks again, and retried
         * every one that had failed, since the isolated session caches no failure: on spring-ai's 184 modules the host
         * loaded a prefix file 394 times between the test run and the language server, which took 5.5 to 6.7 minutes
         * instead of 33 to 47 seconds, and left 183 collector pools (915 threads) behind; on a GitHub runner it fetched
         * 125 snapshot metadata files 1,672 times, each answered "429 Too Many Requests" by Central's snapshot
         * repository. Shared, each check is made once per walk, as the fork's own build makes it. The walk works on a
         * copy of the caller's request, so the caller's session is left as it was.
         */
        ProjectBuildingRequest walkRequest = new DefaultProjectBuildingRequest(buildingRequest);
        Maven.isolateRepositorySession(walkRequest);
        if (Objects.nonNull(args.getLocalRepositoryDir())) {
            Maven.pinLocalRepository(repositorySystem, walkRequest, args.getLocalRepositoryDir());
        }
        Maven.attachReactor(walkRequest, reactor);

        List<MavenProject> leaves = Lists.newArrayList();
        Optional<BuildOutcome.Skipped> toReturn = buildAndCollectModules(parent, baseDir, walkRequest, args, reactor, visitedFrom(parent.getFile()), leaves);
        if (toReturn.isEmpty()) {
            collectLeaves(leaves, collected);
        }
        return toReturn;
    }
    /**
     * Walks each module POM once. The host builds these models with the host session's profiles and properties, and the
     * fork's build with its own, so a profile the fork left inactive can be active here. A {@code <module>} entry in such
     * a profile can name a POM already walked (a POM file that lists itself, as pom-shade.xml copies of an aggregator
     * do), which the fork's Maven never had to reject as an aggregation cycle, and following it would recurse until the
     * stack overflowed.
     */
    private Optional<BuildOutcome.Skipped> buildAndCollectModules(
            MavenProject parent,
            File baseDir,
            ProjectBuildingRequest walkRequest,
            RunArgs args,
            ReactorWorkspaceReader reactor,
            Set<Path> walked,
            Collection<MavenProject> leaves) throws Exception {
        if (CollectionUtils.isEmpty(parent.getModules())) {
            leaves.add(parent);
            return Optional.empty();
        }
        for (String moduleName : parent.getModules()) {
            File modulePom = Maven.modulePom(baseDir, moduleName);
            if (modulePom.isFile() && walked.contains(Maven.inRealDirectory(modulePom))) {
                getLog().warn(String.format("module %s, listed again by %s, was already walked and is walked once", modulePom, parent.getFile()));
            } else if (modulePom.isFile()) {
                walked.add(Maven.inRealDirectory(modulePom));
                ProjectBuildingResult moduleResult;
                try {
                    moduleResult = TimeMachineSupport.withHostPinning(args, getLog(), () -> buildModule(modulePom, walkRequest));
                } catch (ProjectBuildingException pbe) {
                    return Optional.of(classifyProjectBuildingException(pbe));
                }

                MavenProject moduleProject = moduleResult.getProject();
                if (CollectionUtils.isEmpty(moduleProject.getModules())) {
                    leaves.add(moduleProject);
                } else {
                    Optional<BuildOutcome.Skipped> nested = buildAndCollectModules(
                            moduleProject,
                            modulePom.getParentFile(),
                            walkRequest,
                            args,
                            reactor,
                            walked,
                            leaves);
                    if (nested.isPresent()) {
                        return nested;
                    }
                }
            }
        }
        return Optional.empty();
    }
    /**
     * Collects the leaves the module walk built, leaving out each one named by its POM file that shares its directory
     * with another leaf: the directory's own pom.xml or another variant ({@code <module>tools/pom-java21.xml</module>}
     * beside {@code <module>tools</module>}). Codiqo tells the collected modules apart by their directories:
     * codiqo.excludeProjects drops every file below an excluded module's directory, and a file no module declares belongs
     * to the deepest module directory holding it, so two leaves in one directory would claim each other's files. An
     * aggregator is never collected and owns no files, so a leaf beside the aggregator that lists it
     * ({@code <module>pom-service.xml</module>}) is analysed, and an aggregator variant's own modules are walked. Only
     * leaves of a code packaging count, the ones scanProjects keeps: a pom or bom leaf owns no files either.
     * <p>
     * The decision is made once the walk has built every module, from the walk's own models, so it depends neither on the
     * order of the entries nor on which modules the reactor pre-read could build. Directories are compared as real paths,
     * so a symlinked directory or another case spelling of one is the same directory, as PathContainment sees it when it
     * assigns files to modules. A module named by its directory is never left out.
     */
    private void collectLeaves(List<MavenProject> leaves, Collection<MavenProject> collected) throws IOException {
        SetMultimap<Path, Path> codeByDirectory = MultimapBuilder.hashKeys().hashSetValues().build();
        for (MavenProject leaf : leaves) {
            if (isCode(leaf)) {
                Path pom = Maven.inRealDirectory(leaf.getFile());
                codeByDirectory.put(pom.getParent(), pom);
            }
        }

        for (MavenProject leaf : leaves) {
            Path pom = Maven.inRealDirectory(leaf.getFile());
            boolean namedByFile = BooleanUtils.negate(Maven.POM_FILE.equals(leaf.getFile().getName()));
            if (BooleanUtils.and(new boolean[] { namedByFile, isCode(leaf), codeByDirectory.get(pom.getParent()).stream().anyMatch(not(pom::equals)) })) {
                getLog().warn(String.format("module %s shares its directory with another module the analysis collects and is left out of it: codiqo tells modules apart by their directories", leaf.getFile()));
            } else {
                collected.add(leaf);
            }
        }
    }
    /**
     * One module's build, on a fresh cache over the walk's session: resolveDependencies=true on an earlier module reads
     * REMOTE sibling POMs (latest snapshot deploys) whose lineage shares GAVs with the local checkout — those raw models
     * would enter a shared model cache and a later module's parent/import chain then assembles against the anachronistic
     * remote lineage, dropping managed versions ('dependencies.dependency.version is missing' broken-POM failures). An
     * unpinned retry after a pinned attempt failed builds on a fresh cache too, so it reads none of the pinned attempt's
     * models. The module's session is derived from the walk's session itself, never from the previous module's, so the
     * sessions do not chain.
     *
     * <p>A built module's cache still stays reachable for as long as the walk's session data: Resolver 2.0's remote
     * repository filter manager keeps, in the session data, the filters of every session asking for one (keyed by the
     * session's identity), each holding its session, and with it the cache it had when Maven copied it. On spring-ai,
     * 187 caches were live when the language server started, whether or not the module's own session let go of its
     * cache. Renewing the session data per module would release them, at the cost this walk shares the data to avoid.
     */
    private ProjectBuildingResult buildModule(File modulePom, ProjectBuildingRequest walkRequest) throws ProjectBuildingException {
        return projectBuilder.build(modulePom, new DefaultProjectBuildingRequest(walkRequest).setRepositorySession(Maven.withFreshCache(walkRequest.getRepositorySession())));
    }
    /**
     * Registers the effective model of every module, so the jar lookups of the real per-module builds know each sibling's
     * interpolated output directories before that sibling is built. The walk is the one {@link #buildAndCollectModules}
     * makes, so both see the same modules, and the reader is already attached: a reactor POM in a parent or imported-BOM
     * chain resolves from the clone, never from a remote snapshot. Dependencies are not resolved here.
     *
     * <p>
     * A module whose model cannot be built here is reported and left unregistered, together with its sub-modules: they
     * resolve from the repository as they did before the reader existed. The real per-module build still decides whether
     * the commit can be analyzed, so this pass can never fail an analysis that would otherwise succeed.
     *
     * <p>
     * A module named by its POM file is registered as soon as it is read, so a reactor BOM or parent named that way
     * resolves from the clone for the modules read after it, but only for coordinates no effective module registered
     * yet: such a file is often a variant of the directory's own module (one per JDK profile) with the same coordinates,
     * and the host can activate a profile the fork's build did not. Registered like any module, the variant would replace
     * the module the fork built, and its siblings would resolve that module from the variant's output directory, which
     * the fork never wrote. A module named by its directory and read later still replaces it, as add() always does.
     */
    private void readReactor(MavenProject parent, File baseDir, ProjectBuildingRequest request, RunArgs args, ReactorWorkspaceReader reactor, Set<Path> read) throws Exception {
        for (String moduleName : parent.getModules()) {
            File modulePom = Maven.modulePom(baseDir, moduleName);
            /**
             * Each module POM is read once, for the reason the module walk walks each once: a profile active on the host
             * and not in the fork can list a POM already read, the listing POM itself included.
             */
            if (modulePom.isFile() && read.add(Maven.inRealDirectory(modulePom))) {
                try {
                    MavenProject module = TimeMachineSupport.withHostPinning(args, getLog(), () -> projectBuilder.build(modulePom, request)).getProject();
                    if (Maven.POM_FILE.equals(modulePom.getName())) {
                        reactor.add(module);
                    } else {
                        reactor.addIfAbsent(module);
                    }
                    readReactor(module, modulePom.getParentFile(), request, args, reactor, read);
                } catch (ProjectBuildingException err) {
                    getLog().warn(String.format("reactor module %s not readable, it resolves from the repository: %s", modulePom, err.getMessage()));
                }
            }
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
    /**
     * For a goal that forks the commit's build. Without the agent no module records coverage, so a run that requires it
     * would build, test and review the commit and only then fail at coverage capture. Called before the review starts,
     * the failure costs nothing, and every later run fails the same way until the artifacts resolve.
     */
    protected void requireCoverageAgent(RunArgs args) throws MojoExecutionException {
        if (BooleanUtils.and(new boolean[] { BooleanUtils.negate(args.isIgnoreCoverage()), args.isFailOnUninstrumentedModule(), Objects.isNull(jacocoAgentJar) })) {
            throw new MojoExecutionException(String.format("could not resolve %s:%s:%s or the codiqo coverage injector, and coverage is required (codiqo.failOnUninstrumentedModule)",
                    JACOCO_GROUP_ID,
                    JACOCO_AGENT_ARTIFACT_ID,
                    JACOCO_AGENT_CLASSIFIER));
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
    @SuppressWarnings("deprecation")
    protected void purgeNonJavaSourceJars(RunArgs args, Collection<MavenProject> projects) throws IOException {
        List<String> exclusions = Splitter.on(',').trimResults().omitEmptyStrings().splitToList(StringUtils.defaultString(jdtSourceExclusions));
        if (CollectionUtils.isNotEmpty(exclusions)) {
            LocalRepositoryManager localRepoManager = mavenSession.getRepositorySession().getLocalRepositoryManager();
            AtomicInteger purged = new AtomicInteger();

            for (MavenProject prj : projects) {
                prj.getArtifacts().forEach(artifact -> {
                    boolean matches = exclusions.stream().anyMatch(prefix -> artifact.getGroupId().startsWith(prefix));
                    if (matches) {
                        for (;;) {
                            try {
                                DefaultArtifact sources = new DefaultArtifact(
                                        artifact.getGroupId(),
                                        artifact.getArtifactId(),
                                        SOURCES_CLASSIFIER,
                                        JAR_EXTENSION,
                                        artifact.getVersion());
                                File sourceJar = new File(
                                        localRepoManager.getRepository().getBasedir(),
                                        localRepoManager.getPathForLocalArtifact(sources));
                                if (sourceJar.exists()) {
                                    getLog().info("purging source JAR: " + sourceJar.getAbsolutePath());
                                    if (sourceJar.delete()) {
                                        purged.incrementAndGet();
                                    } else {
                                        getLog().warn("could not delete source JAR " + sourceJar.getAbsolutePath()
                                                + " — the language server may hang resolving it");
                                    }
                                }
                                return;
                            } catch (Exception err) {
                                ExceptionUtils.wrapAndThrow(err);
                            }
                        }
                    }
                });
            }

            if (purged.get() > 0) {
                getLog().info("purged " + purged.get() + " non-Java source JARs from local repository");

                File sharedIndex = RunArgs.JDT_SHARED_INDEX.resolve(args.effectiveJdtlsVersion()).toFile();
                if (sharedIndex.exists()) {
                    FileUtils.deleteDirectory(sharedIndex);
                    getLog().info("invalidated JDT shared index cache: " + sharedIndex.getAbsolutePath());
                }
            }
        }
    }
    private static BuildOutcome.Skipped classifyProjectBuildingException(ProjectBuildingException pbe) throws MojoExecutionException {
        List<String> unresolved = Maven.unresolvedDependencyCoords(pbe);
        if (CollectionUtils.isNotEmpty(unresolved)) {
            return BuildOutcome.Skipped.builder()
                    .reason("host model building: unresolved dependencies: " + Joiner.on(", ").join(unresolved))
                    .category(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE)
                    .build();
        }

        Optional<String> structural = Maven.severeProblem(Maven.modelProblems(pbe));
        if (structural.isPresent()) {
            return BuildOutcome.Skipped.builder()
                    .reason("host model building: " + structural.get())
                    .category(AnalysisExcludeCategory.BUILD_FAILURE)
                    .build();
        }

        throw new MojoExecutionException("project build failed: " + Objects.toString(pbe.getMessage(), pbe.getClass().getSimpleName()), pbe);
    }
    /**
     * The visit-once set of a walk over the reactor, holding its root. The root is added on its own:
     * Sets.newHashSet(path) would take Guava's Iterable overload, since a Path iterates over its name elements, and fill
     * the set with those instead of the root, so an entry naming the root POM (../pom.xml from a module) would build and
     * walk the whole reactor again.
     */
    private static Set<Path> visitedFrom(File rootPom) throws IOException {
        Set<Path> toReturn = Sets.newHashSet();
        toReturn.add(Maven.inRealDirectory(rootPom));
        return toReturn;
    }
    private static boolean isCode(MavenProject project) {
        return BooleanUtils.negate(NON_CODE_PACKAGINGS.contains(project.getPackaging()));
    }
    /**
     * Hard-link every release artifact from the host's local repository into this attempt's private one. A release
     * is immutable, so sharing the inode costs no disk and spares re-downloading the bulk of a reactor's
     * dependencies into an otherwise cold repository. Everything mutable is deliberately left behind: -SNAPSHOT
     * directories, so the time-machine resolves the commit's own pins onto a clean slate rather than finding a
     * newer timestamp already cached, and all resolution metadata, since it records what today's registry offered.
     * _remote.repositories goes too — without it Maven treats a cached artifact as locally installed and always
     * serves it, instead of refusing one whose recording repository id is out of scope.
     *
     * <p>The walk follows symbolic links. A CI cache usually puts the repository, or part of it, in place as a link (a
     * GitLab job cannot cache the home directory, so ~/.m2/repository points into the project directory), and a walk
     * that does not follow them visits such a link as one file: the root link was "seeded" as the private repository's
     * own root, the copy fallback failed with FileAlreadyExistsException, and every commit of the run failed and halted
     * the project; a link further down linked the host's own directory, snapshots and metadata included, into the
     * private repository. A file that is itself a symbolic link is hard-linked by its real path, since a hard link to
     * a symbolic link would be a second symbolic link on Linux; a link among its directories is resolved by the
     * filesystem anyway.
     *
     * <p>Seeding is best-effort throughout, since whatever it leaves out is downloaded again: a repository, directory or
     * file that cannot be read or seeded (a dangling link, a loop, an entry another build removed mid-walk) is logged
     * and skipped, and never fails the commit.
     */
    @VisibleForTesting
    public static void seedReleaseArtifacts(File source, File target, Log log) throws IOException {
        Path sourceRoot = source.toPath();
        Path targetRoot = target.toPath();
        AtomicBoolean copyFallback = new AtomicBoolean();
        AtomicInteger skipped = new AtomicInteger();

        Files.walkFileTree(sourceRoot, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFileFailed(Path file, IOException err) {
                if (skipped.getAndIncrement() == 0) {
                    log.warn(String.format("could not seed %s into the private local repository: %s", file, err));
                }
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                /**
                 * ArtifactUtils rather than a "-SNAPSHOT" suffix test: it is Maven's own definition, and it also
                 * recognises an already-timestamped version, so a repository that happens to hold one is skipped
                 * too instead of being seeded as if it were a release
                 */
                if (ArtifactUtils.isSnapshot(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }
            /**
             * a directory whose listing breaks off midway (another build removing entries while it is read) arrives
             * here with the error, which SimpleFileVisitor rethrows and which would fail the commit over a cache
             */
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException err) {
                if (Objects.nonNull(err)) {
                    visitFileFailed(dir, err);
                }
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (isSeedable(file.getFileName().toString())) {
                    /**
                     * Following links, the walk hands over a link's own attributes only when nothing is behind it: a
                     * cache link whose target was not restored yet, or an artifact link whose target was removed.
                     * Nothing can be seeded from it, so it is counted and logged as every other entry left out is.
                     */
                    if (attrs.isSymbolicLink()) {
                        return visitFileFailed(file, new NoSuchFileException(file.toString(), null, "a symbolic link to nothing"));
                    }
                    if (attrs.isRegularFile()) {
                        try {
                            seed(file, targetRoot.resolve(sourceRoot.relativize(file)));
                        } catch (IOException err) {
                            return visitFileFailed(file, err);
                        }
                    }
                }
                return FileVisitResult.CONTINUE;
            }
            /**
             * a hard link fails across filesystems (the temp dir and the local repository need not share one), on
             * filesystems that do not support them, and where the kernel refuses to link another user's file
             * (protected_hardlinks) — copy is correct in every case, just slower, so it stays the fallback
             */
            private void seed(Path file, Path link) throws IOException {
                Files.createDirectories(link.getParent());
                try {
                    Files.createLink(link, Files.isSymbolicLink(file) ? file.toRealPath() : file);
                } catch (IOException | UnsupportedOperationException err) {
                    if (copyFallback.compareAndSet(false, true)) {
                        log.warn(String.format(
                                "cannot hard-link %s into %s (%s), so seeding copies the release set instead, which duplicates it on disk;"
                                        + " across filesystems, point java.io.tmpdir at the local repository's",
                                file,
                                targetRoot,
                                err));
                    }
                    Files.copy(file, link, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        });
        if (skipped.get() > 0) {
            log.warn(String.format(Locale.ROOT, "%d entries of %s were not seeded; the build downloads what it needs of them again", skipped.get(), sourceRoot));
        }
    }
    /**
     * The compile failure a failed build sends, which {@link CompilerErrors#checked} reads from the fork's
     * {@link ReactorBuild} report, or none. Only the compile run is read: it is the run that compiles, while a test run fails
     * on a test or on a plugin bound after it, whose output can quote another build's compile errors.
     */
    private static CompileFailure compileFailure(RunArgs args, BuildPhase phase) throws IOException {
        if (BuildPhase.COMPILE == phase) {
            File report = args.getCompileReportFile();
            if (Objects.nonNull(report) && report.length() > 0L) {
                return CompilerErrors.checked(ReactorBuild.read(report.toPath()), args.getGit(), args.getCommitId());
            }
        }
        return CompileFailure.none();
    }
    /**
     * The forked build runs twice. The compile run proves the commit compiles and lets the coverage injector check its
     * preconditions before any test runs; only then does the commit's paid local review start, so a build that cannot
     * resolve its dependencies or cannot be measured costs no review. The test run reuses the compiled classes.
     */
    @Getter
    @RequiredArgsConstructor
    protected enum BuildPhase {
        /**
         * clean package, without running tests: the tests are compiled, and every sibling module's artifact exists. A run
         * that stopped at test-compile could not give a module what only package makes, a sibling's zip or classified
         * jar or a dependency:unpack of it, so a commit that built under clean verify failed its compile run.
         */
        COMPILE("compile"),
        /** verify without clean: the tests, on the classes the compile run left */
        TESTS("tests");

        private final String stage;
    }
    protected sealed interface BuildOutcome {
        /**
         * timedOut separates a fork the deadline killed from a fork that genuinely failed: only the latter is worth
         * another time-machine rung, because a timeout carries no evidence about which snapshots were picked.
         */
        @Value
        @Builder
        @AllArgsConstructor
        final class Skipped implements BuildOutcome {
            String reason;
            AnalysisExcludeCategory category;
            String detail;
            boolean timedOut;

            @Builder.Default
            CompileFailure compileFailure = CompileFailure.none();

            public Skipped(String reason, AnalysisExcludeCategory category, String detail) {
                this(reason, category, detail, false, CompileFailure.none());
            }
        }
        @Value
        final class Proceeded implements BuildOutcome {
            ProjectBuildingResult result;
        }
        /**
         * The test run reached the build's deadline after a compile run that passed, so every module's classes exist,
         * and the reports, coverage and test records written before the deadline are read as a test run cut short.
         * Excluded as a timeout, a commit whose own test hangs where an interrupt cannot reach it was never scored: the
         * same test hangs on every run, and the commit cannot be changed.
         */
        final class TestsCutShort extends ImmutablePair<ProjectBuildingResult, String> implements BuildOutcome {
            private static final long serialVersionUID = 1L;

            public TestsCutShort(ProjectBuildingResult result, String reason) {
                super(result, reason);
            }
            public ProjectBuildingResult getResult() {
                return getLeft();
            }
            public String getReason() {
                return getRight();
            }
        }
    }
    /**
     * A fork run of the commit's build and how long the fork itself ran. The host's building of the root model after the
     * fork is left out: the test run gets what the compile run left of the build timeout, and counting the host's model
     * building, which can resolve parent and BOM POMs over the network, could leave it a negative timeout.
     */
    protected static final class ForkRun extends ImmutablePair<BuildOutcome, Duration> {
        private static final long serialVersionUID = 1L;

        public ForkRun(BuildOutcome outcome, Duration took) {
            super(outcome, took);
        }
        public BuildOutcome getOutcome() {
            return getLeft();
        }
        public Duration getTook() {
            return getRight();
        }
    }
    @RequiredArgsConstructor
    private static final class CapturingOutputHandler implements InvocationOutputHandler {
        private static final Pattern HELP_LINE = Pattern.compile("\\[ERROR\\]\\s+\\[Help\\s+\\d+\\]\\s+");
        /** the banner surefire and failsafe print when a test JVM starts its tests */
        private static final String SUREFIRE_TESTS_BANNER = " T E S T S";
        private static final int MAX_CAPTURED_ERROR_LINES = 500;

        private final InvocationOutputHandler delegate;
        private final int captureLimit;
        private final List<String> helpUrlLines = Lists.newArrayList();
        private final Queue<String> capturedLines = EvictingQueue.create(MAX_CAPTURED_ERROR_LINES);
        private final List<String> errorProneWarningLines = Lists.newArrayList();
        private String firstErrorLine;
        private String compilerCrashLine;
        private final List<String> refusedJvmOptions = Lists.newArrayList();
        private boolean printed;
        private boolean jvmNotCreated;
        private boolean capturing;
        private boolean testsStarted;

        @Override
        public void consumeLine(String line) throws IOException {
            delegate.consumeLine(line);
            printed = true;
            if (BuildFailureClassifier.isJvmNotCreated(line)) {
                jvmNotCreated = true;
            }
            BuildFailureClassifier.refusedJvmOption(line).ifPresent(refusedJvmOptions::add);
            if (Strings.CS.startsWithAny(line, "[FATAL]", "[ERROR]")) {
                if (Objects.isNull(firstErrorLine)) {
                    firstErrorLine = line;
                }
                capturing = true;
            }
            if (capturing) {
                capturedLines.add(line);
            }
            if (HELP_LINE.matcher(line).find()) {
                helpUrlLines.add(line);
            }
            if (ErrorProneWarnings.isWarning(line)) {
                errorProneWarningLines.add(line);
            }
            if (BooleanUtils.and(new boolean[] { Objects.isNull(compilerCrashLine), BuildFailureClassifier.isCompilerCrash(line) })) {
                compilerCrashLine = line;
            }
            if (Strings.CS.contains(line, SUREFIRE_TESTS_BANNER)) {
                testsStarted = true;
            }
        }
        /** whether surefire or failsafe started a test JVM: both print their banner before its first test */
        public boolean testsStarted() {
            return testsStarted;
        }
        public Optional<String> compilerCrashLine() {
            return Optional.ofNullable(compilerCrashLine);
        }
        /** whether the stream carried no line at all */
        public boolean printedNothing() {
            return BooleanUtils.negate(printed);
        }
        /** whether the launcher said it could not start the JVM */
        public boolean jvmNotCreated() {
            return jvmNotCreated;
        }
        /** the lines in which the JVM named an option it refused, without the options' values */
        public List<String> refusedJvmOptions() {
            return refusedJvmOptions;
        }
        public Optional<String> firstErrorLine() {
            return Optional.ofNullable(firstErrorLine);
        }
        public List<String> helpUrlLines() {
            return helpUrlLines;
        }
        public List<String> errorProneWarningLines() {
            return errorProneWarningLines;
        }
        public Optional<String> capturedDetail() {
            return capturedLines.isEmpty() ? Optional.empty() : Optional.of(StringUtils.abbreviate(Joiner.on(CharUtils.LF).join(capturedLines), captureLimit));
        }
    }
}
