package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.io.FileUtils;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.maven.auth.MavenCredentials;
import io.codiqo.maven.logging.MavenLogFactory;
import io.codiqo.maven.logging.MavenMessageReporter;
import io.codiqo.maven.populator.MavenModuleDependencies;
import io.codiqo.maven.populator.SubmissionSummaryPrinter;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.HttpCodiqoServer;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.outcome.AnalysedProject;
import io.codiqo.submit.outcome.LanguageStarter;
import io.codiqo.submit.outcome.ReviewStarter;
import io.codiqo.submit.outcome.UncommittedOutcome;
import io.codiqo.submit.outcome.UncommittedRun;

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
                () -> MavenCredentials.resolve(apiKey, authUrl, resourceUrl, getLog()),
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

        LogFactory logFactory = new MavenLogFactory(getLog());
        UncommittedOutcome outcome = UncommittedRun.builder()
                .args(args)
                .server(server)
                .submit(submit)
                .scoringTimeout(Duration.ofMinutes(scoringTimeoutMinutes))
                .modules(() -> MavenProjects.scan(getLog(), args, reactors))
                .project(new AnalysedProject(project.getGroupId() + ":" + project.getArtifactId(), project.getName(), clientInfo()))
                .reviews(ReviewStarter.UNCOMMITTED)
                .languages(this::startLanguages)
                .dependencies(new MavenModuleDependencies(Optional.empty()))
                .summary(new SubmissionSummaryPrinter(getLog()))
                .output(new OutputSerializer(preferYaml, logFactory.getLogger(OutputSerializer.class)))
                .logFactory(logFactory)
                .build()
                .run();
        switch (outcome) {
            case UncommittedOutcome.ReviewFailed failed -> throw new MojoFailureException(
                    "the uncommitted changes were not reviewed, so nothing was submitted: " + failed.getVerdict().getReason(), failed.getVerdict().getError());
            /**
             * The server accepted the submission and could not score it, so the goal fails too: a script or IDE task
             * reading only the exit code would otherwise treat it as a clean run. A run that stopped waiting stays a
             * success, since the analysis is still running server-side.
             */
            case UncommittedOutcome.ScoringFailed failed -> throw new MojoFailureException(String.format(
                    "analysis %s was accepted but failed server-side — nothing was scored", failed.getAccepted().getAnalysisId()));
            case UncommittedOutcome.NothingToSubmit nothing -> getLog().warn("nothing to submit: " + nothing.getReason());
            case UncommittedOutcome.Scored _, UncommittedOutcome.StillScoring _, UncommittedOutcome.KeptLocal _ -> getLog().debug("uncommitted run ended as " + outcome.getClass().getSimpleName());
        }
    }
    /** the language servers, on a local repository and settings readied for their import of the reactor this session built */
    private LanguageStarter.Languages startLanguages(RunArgs args, LogFactory logFactory) throws IOException {
        File localRepository = mavenSession.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir();
        if (MavenProjects.purgeNonJavaSourceJars(getLog(), mavenSession, localRepository, jdtSourceExclusions, reactors)) {
            MavenProjects.invalidateSharedIndex(getLog(), args);
        }

        /** before the settings are written: a start that failed after would leave their server credentials on disk */
        LanguageStarter.Languages local = LanguageStarter.LOCAL.start(args, logFactory);

        /**
         * The language server's Maven import resolves the reactor again in a process of its own, and without a settings
         * file of codiqo's it reads ~/.m2/settings.xml and ~/.m2/repository, while this session resolved the reactor with
         * the -s and -gs files and the -Dmaven.repo.local it was started with. A profile active in the user's file with a
         * repository only a build extension's wagon reaches then failed m2e on an annotation processor's dependency, and
         * most modules of the reactor were imported without a Java project, which leaves every caller lookup in them
         * empty; the source jars purged above were purged from a repository the server did not read. It gets the
         * session's settings with the session's local repository, as a commit's build gives it the fork's.
         */
        File settings = LanguageServerMavenSettings.ofSession(mavenSession, localRepository, getLog());
        args.setMavenUserSettings(settings);

        return new LanguageStarter.Languages() {
            @Override
            public LanguageProcessors processors() {
                return local.processors();
            }
            @Override
            public void download() throws IOException {
                local.download();
            }
            /** the file carries the session's server credentials, and the language server is stopped by now */
            @Override
            public void close() throws IOException {
                try {
                    local.close();
                } finally {
                    FileUtils.deleteQuietly(settings);
                }
            }
        };
    }
}
