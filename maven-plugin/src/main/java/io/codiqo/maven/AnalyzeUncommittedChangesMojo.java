package io.codiqo.maven;

import static java.util.function.Predicate.not;

import java.io.File;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.client.model.AnalysisAcceptedModel;
import io.codiqo.client.model.AnalysisResultModel;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.llm.review.ReviewVerdict;
import io.codiqo.maven.auth.MavenCredentials;
import io.codiqo.maven.logging.MavenLogFactory;
import io.codiqo.maven.logging.MavenMessageReporter;
import io.codiqo.maven.populator.ProjectModelPopulator;
import io.codiqo.maven.populator.SubmissionSummaryPrinter;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.CommitExclusions;
import io.codiqo.submit.FullAnalysis;
import io.codiqo.submit.HttpCodiqoServer;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.auth.CodiqoCredential;
import io.codiqo.submit.outcome.AnalysedProject;
import io.codiqo.submit.review.LocalReviewRun;
import io.codiqo.util.Fetch;
import io.codiqo.util.JGit;
import io.codiqo.util.MemoryReport;

/**
 * Scores the working tree as if it were a commit.
 *
 * <p>Submits by default and fails when the server cannot be reached, or when it reports the submitted analysis as
 * failed; {@code codiqo.submit=false} keeps the run entirely local. It is the one goal a developer runs before
 * anything is committed, so it is also where the browser login belongs: with no {@code codiqo.apiKey} configured, the
 * first run authorises the machine and every run after it reuses the stored key.
 */
@Mojo(name = "analyze-uncommitted-changes",
        requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME,
        threadSafe = true,
        aggregator = true)
public class AnalyzeUncommittedChangesMojo extends AbstractAnalyzeMojo {
    /** short enough that an interactive run feels responsive, long enough not to hammer the API while scoring runs */
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(3);
    private static final Map<FullAnalysis.Step, String> MEMORY_CHECKPOINTS = Map.of(
            FullAnalysis.Step.LOADED, "after language server load",
            FullAnalysis.Step.INDEXED, "after index",
            FullAnalysis.Step.IDENTIFIED, "after identify symbols",
            FullAnalysis.Step.CAPTURED, "after collect capture");

    @Parameter(property = "codiqo.include.untracked")
    private Boolean includeUntracked;

    @Parameter(property = "codiqo.apiUrl", defaultValue = RunArgs.DEFAULT_API_URL)
    private String apiUrl;

    @Parameter(property = "codiqo.apiKey")
    private String apiKey;

    @Parameter(property = "codiqo.authUrl", defaultValue = RunArgs.DEFAULT_AUTH_URL)
    private String authUrl;

    @Parameter(property = "codiqo.resourceUrl", defaultValue = RunArgs.DEFAULT_RESOURCE_URL)
    private String resourceUrl;

    /** off keeps the run entirely local — the analysis is only written out, nothing leaves the machine */
    @Parameter(property = "codiqo.submit", defaultValue = "true")
    private boolean submit;

    /**
     * How long to wait for the server to finish scoring. Deliberately not {@link RunArgs#getBuildTimeout()}: that
     * bounds a forked build in CI and is sized for one, so borrowing it here left an interactive terminal blocked for
     * three quarters of an hour whenever the scorer wedged.
     */
    @Parameter(property = "codiqo.scoringTimeoutMinutes", defaultValue = "10")
    private int scoringTimeoutMinutes;

    @Parameter(defaultValue = "${reactorProjects}", readonly = true)
    protected List<MavenProject> reactors;

    /**
     * Made in {@link #doPrepare}, once the run knows whether it hides the source: it keeps that hiding for every model it
     * sends, so a server made before would send the developer's code in plain.
     */
    private CodiqoServer server;
    /** resolved once per run, so the review and the submission share one browser login */
    private CodiqoCredential credential;
    private LocalReviewRun reviewRun;

    @Override
    protected void doPrepare(RunArgs args) throws Exception {
        super.doPrepare(args);

        /**
         * codiqo.javaHome names the JDK the commit path forks each commit's build on and pins that build's models to. This
         * goal builds nothing: it analyses the reactor Maven built on the JVM it runs on, Java 25 or newer since the
         * plugin needs it, so a {@code <jdk>} or {@code <property>} profile that activates only on the project's own JDK
         * is not part of its models. Building the reactor again on that JDK loses what the session holds and the POMs do
         * not: the modules -pl and -rf selected, properties a build extension set (os-maven-plugin's
         * os.detected.classifier), source roots a plugin added (build-helper, generators), and a dependency that failed
         * to resolve would leave a module's classpath short without failing anything. Left set, the setting would only
         * start the language server on that JDK, which jdt.ls 1.62 and later refuse below Java 25, so it is set aside.
         */
        if (Objects.nonNull(args.getJavaHome())) {
            getLog().info(String.format("codiqo.javaHome (%s) is not used: analyze-uncommitted-changes builds nothing and analyses the modules Maven built on Java %d",
                    args.getJavaHome(),
                    Runtime.version().feature()));
            args.setJavaHome(null);
        }

        server = new HttpCodiqoServer(
                apiUrl,
                resourceUrl,
                this::credential,
                args.getConnectTimeout().toSeconds(),
                args.getReadTimeout().toSeconds(),
                project.getGroupId() + ":" + project.getArtifactId(),
                sourceHiding(),
                new MavenMessageReporter(getLog()));
    }
    @Override
    protected void doExecute(RunArgs args) throws Exception {
        /**
         * Before the review is paid for: the analysis that follows it starts the language server, so a JDK the server
         * cannot start on would fail the goal only after the review had been paid for.
         */
        DefaultLanguageProcessors.requireRuntime(args);
        requireIdentity(args);
        try (ModuleSet modules = MavenProjects.scan(getLog(), args, reactors)) {
            /**
             * One commit object of the working tree, which the analysis reads as it reads any commit and the review
             * reads with git, so both judge the same snapshot. Diffed against HEAD by the commit path, a rename is a
             * rename, a re-indent is cosmetic and an untracked file counts only when the run includes untracked files.
             */
            args.setCommitId(WorkingTreeCommit.create(args.getGit(), args.isIncludeUntracked()));
            startReview(args);
            Optional<SubmissionContext> analysed = analyse(args, modules);
            if (analysed.isPresent()) {
                submit(analysed.get());
            }
        } finally {
            if (Objects.nonNull(reviewRun)) {
                reviewRun.close();
            }
        }
    }
    /**
     * The server attributes an uncommitted analysis to the developer by the commit's author address, and refuses one it
     * cannot map. A submitted run whose git has no identity at all therefore fails here, before the review is paid
     * for; an address git has that the organization never mapped is still refused by the server, after the review.
     */
    private void requireIdentity(RunArgs args) throws Exception {
        if (BooleanUtils.and(new boolean[] { submit, BooleanUtils.negate(WorkingTreeCommit.hasIdentity(args.getGit())) })) {
            throw new MojoFailureException("git has no identity to attribute the uncommitted changes to: set user.email to the address "
                    + "Codiqo knows you by (git config user.email), or run with -Dcodiqo.submit=false to keep the analysis local");
        }
    }
    /**
     * The changes are reviewed as a commit object of the working tree, beside the analysis, so a developer's work in
     * progress is judged the way a submitted commit is. Only a submitted run is reviewed: the review spends the
     * organization's LLM budget through the proxy, which a local run has no reason to.
     */
    private void startReview(RunArgs args) throws Exception {
        if (BooleanUtils.and(new boolean[] { submit, args.isReviewEnabled() })) {
            String sha = args.getCommitId();
            if (CommitExclusions.hasAnalyzableFile(JGit.changedFileNames(args.getGit(), sha), DefaultLanguageProcessors.supportedExtensions())) {
                /**
                 * Here, while the developer is at the terminal: the review asks for the project's tags on its own
                 * thread, and a browser login opened there, for a review that calls its model directly, would wait
                 * unnoticed while the analysis runs.
                 */
                credential();
                reviewRun = LocalReviewRun.start(
                        args,
                        args.getGit().getWorkTree().toPath(),
                        sha,
                        server.reviewEndpoint(args),
                        LocalReviewGuidance.read(args, getLog()),
                        server::projectTags,
                        List::of,
                        DefaultLanguageProcessors.reviewLanguages(),
                        Optional.empty(),
                        new MavenLogFactory(getLog()));
                getLog().info("local review of the uncommitted changes started next to the analysis");
            } else {
                getLog().info("local review skipped: the uncommitted changes touch no file the analysis reads");
            }
        }
    }
    private CodiqoCredential credential() throws Exception {
        if (Objects.isNull(credential)) {
            credential = MavenCredentials.resolve(apiKey, authUrl, resourceUrl, getLog());
        }
        return credential;
    }
    /**
     * The working tree's full analysis, empty when it changes nothing analysable. The host build already resolved the
     * reactor, so nothing is built or forked here.
     */
    private Optional<SubmissionContext> analyse(RunArgs args, ModuleSet modules) throws Exception {
        File localRepository = mavenSession.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir();
        MavenProjects.purgeNonJavaSourceJars(getLog(), mavenSession, localRepository, jdtSourceExclusions, args, reactors);

        /**
         * The language server's Maven import resolves the reactor again in a process of its own, and without a settings
         * file of codiqo's it reads ~/.m2/settings.xml and ~/.m2/repository, while this session resolved the reactor with
         * the -s and -gs files and the -Dmaven.repo.local it was started with. A profile active in the user's file with a
         * repository only a build extension's wagon reaches then failed m2e on an annotation processor's dependency, and
         * most modules of the reactor were imported without a Java project, which leaves every caller lookup in them
         * empty; the source jars purged above were purged from a repository the server did not read. It gets the
         * session's settings with the session's local repository, as a commit's build gives it the fork's.
         */
        File languageServerSettings = LanguageServerMavenSettings.ofSession(mavenSession, localRepository, getLog());
        args.setMavenUserSettings(languageServerSettings);

        LogFactory logFactory = new MavenLogFactory(getLog());
        try (Fetch fetch = new Fetch(args)) {
            try (LanguageProcessors registry = new DefaultLanguageProcessors(logFactory, args, fetch)) {
                getLog().info(MemoryReport.snapshot("before language server load"));
                /**
                 * A capture failure in the full analysis is a broken measurement on Codiqo's side, never the
                 * developer's, so the goal fails; doExecute closes the review it started.
                 */
                FullAnalysis.Result analysed = FullAnalysis.builder()
                        .args(args)
                        .modules(modules)
                        .languages(registry)
                        .logFactory(logFactory)
                        .project(new AnalysedProject(project.getGroupId() + ":" + project.getArtifactId(), project.getName(), clientInfo()))
                        /**
                         * No branch contains the working tree's commit, which nothing references: the changes are on
                         * the branch checked out, and on none at a detached HEAD, where git names the commit in place
                         * of a branch.
                         */
                        .checkedOutBranch(Optional.ofNullable(args.getGit().getBranch()).filter(not(JGit::isDetachedHead)))
                        .afterStep(step -> Optional.ofNullable(MEMORY_CHECKPOINTS.get(step)).ifPresent(checkpoint -> getLog().info(MemoryReport.snapshot(checkpoint))))
                        .projectModel(new ProjectModelPopulator(getLog(), Optional.empty()))
                        .summary(new SubmissionSummaryPrinter(getLog()))
                        .output(new OutputSerializer(preferYaml, logFactory.getLogger(OutputSerializer.class)))
                        .build()
                        .run();
                switch (analysed) {
                    case FullAnalysis.Analysed submission -> {
                        return Optional.of(submission.getContext());
                    }
                    case FullAnalysis.Excluded excluded -> getLog().warn(String.format("nothing to submit: %s", excluded.getExclusion().getReason()));
                }
            }
        } finally {
            /** the file carries the session's server credentials, and the language server is stopped by now */
            FileUtils.deleteQuietly(languageServerSettings);
        }
        return Optional.empty();
    }
    private void submit(SubmissionContext ctx) throws Exception {
        if (submit) {
            /** a review that failed leaves the changes unjudged: the developer is told, and nothing is sent */
            if (Objects.nonNull(reviewRun) && reviewRun.attachTo(ctx) instanceof ReviewVerdict.Failed failed) {
                throw new MojoFailureException("the uncommitted changes were not reviewed, so nothing was submitted: " + failed.getReason(), failed.getError());
            }
            AnalysisAcceptedModel response = server.submitUncommitted(ctx.getSubmissionModel());
            getLog().info(String.format("accepted uncommitted analysis id: %s status: %s",
                    response.getAnalysisId(),
                    response.getStatus()));

            AnalysisResultModel result = server.awaitCompletion(response.getAnalysisId(), Duration.ofMinutes(scoringTimeoutMinutes), POLL_INTERVAL);

            /**
             * a terminal FAILED is the server saying it accepted the submission and could not score it, so the goal
             * must fail too — a script or IDE task reading only the exit code would otherwise treat it as a clean
             * run. A poll timeout stays a success: the analysis is still running server-side, and awaitCompletion
             * already logged where to read the result.
             */
            if (AnalysisResultModel.StatusEnum.FAILED == result.getStatus()) {
                throw new MojoFailureException(String.format(
                        "analysis %s was accepted but failed server-side — nothing was scored", response.getAnalysisId()));
            }
        }
    }
}
