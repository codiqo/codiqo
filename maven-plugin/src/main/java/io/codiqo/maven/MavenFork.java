package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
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

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.mutable.MutableObject;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.shared.invoker.DefaultInvocationRequest;
import org.apache.maven.shared.invoker.InvocationOutputHandler;
import org.apache.maven.shared.invoker.InvocationRequest;
import org.apache.maven.shared.invoker.InvocationResult;
import org.apache.maven.shared.invoker.Invoker;
import org.apache.maven.shared.invoker.PrintStreamHandler;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.EvictingQueue;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.testing.TestRecords;
import io.codiqo.api.testing.TestRun;
import io.codiqo.api.testing.TestRuns;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.llm.SecretRedaction;
import io.codiqo.maven.coverage.CoverageInjectorConfig;
import io.codiqo.maven.eventspy.BuildFailureConfig;
import io.codiqo.maven.eventspy.BuildProgressConfig;
import io.codiqo.maven.eventspy.CompileReport;
import io.codiqo.maven.logging.MavenLogFactory;
import io.codiqo.maven.logging.MavenMessageReporter;
import io.codiqo.maven.surefire.SurefireInjectorConfig;
import io.codiqo.maven.timemachine.TimeMachineConfig;
import io.codiqo.submit.CommitBuildFailedException;
import io.codiqo.submit.outcome.BuildFailureClassifier;
import io.codiqo.submit.outcome.BuildVerdict;
import io.codiqo.submit.outcome.CompileFailure;
import io.codiqo.util.ProgressStage;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Value;

/**
 * The separate Maven process a commit is built in (the Maven fork): one call runs it once, a compile run or a test run,
 * with codiqo's extensions on its {@code maven.ext.class.path}, the time machine's private local repository when it pins
 * the commit's snapshots and the session's own otherwise, and its own deadline, and classifies how it ended.
 */
@RequiredArgsConstructor
public final class MavenFork implements AutoCloseable {
    /** the environment variable the fork inherits its JVM's options from, without codiqo.forkMavenOpts */
    private static final String MAVEN_OPTS_VARIABLE = "MAVEN_OPTS";
    private static final String CODIQO_GROUP_ID = "io.codiqo";
    private static final String TIME_MACHINE_ARTIFACT_ID = "codiqo-maven-time-machine";
    private static final String COVERAGE_INJECTOR_ARTIFACT_ID = "codiqo-maven-coverage-injector";
    private static final String SUREFIRE_INJECTOR_ARTIFACT_ID = "codiqo-maven-surefire-injector";
    private static final String BUILD_EVENTSPY_ARTIFACT_ID = "codiqo-maven-build-eventspy";
    private static final Duration FORK_STOP_GRACE = Duration.ofSeconds(30);
    /** a report quotes whatever its plugins put in their messages, so it is not read whole, yet far past any detail's end */
    private static final int MAX_REPORT_BYTES = 1024 * 1024;

    private static final String JACOCO_GROUP_ID = "org.jacoco";
    private static final String JACOCO_AGENT_ARTIFACT_ID = "org.jacoco.agent";
    private static final String JACOCO_AGENT_CLASSIFIER = "runtime";

    private static final String MAVEN_EXT_CLASS_PATH = "maven.ext.class.path";
    private static final String JAR_EXTENSION = "jar";
    private static final String SOURCES_JAR_SUFFIX = "-sources" + FilenameUtils.EXTENSION_SEPARATOR_STR + JAR_EXTENSION;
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

    private final MavenSession mavenSession;
    private final Extensions extensions;
    private final String forkMavenOpts;
    private final Invoker invoker;
    private final Log log;

    /** where the forked build's coverage guard names the first module whose tests ran without the agent; per build */
    private File uninstrumentedReportFile;

    /** where the test agent in every test JVM of the forked build leaves its record (TestRecords); per build */
    private File testRecordDirectory;

    /** where the build-failure EventSpy writes a failure's structured detail, read before the scraped output; per build */
    private File buildFailureReportFile;

    /** where the compile-report EventSpy writes the compile run's module results, read for a failed build's compile errors */
    private File compileReportFile;

    /**
     * A copy of the last report a compile run wrote, for the source-only index of a failed build: a compile that failed,
     * or one that passed before the test run failed. A later time-machine rung that wrote none (it timed out, or failed
     * while Maven built its models on newer snapshots) keeps the copy of the rung before it: every rung builds the same
     * commit's POMs, and the failed build's verdict, its compile errors included, comes from the first, commit-faithful
     * attempt. It is copied rather than parsed, and parsed only when a failed build asks for its modules: the event spy
     * that writes it is resolved apart from this plugin, so on a snapshot it can be another build's, whose report this
     * plugin may not read, and parsing every report would fail commits whose build passed.
     */
    private File reactorReport;

    /**
     * The snapshot pin of the last run, both set together by a time-machine run and cleared by one that pins nothing: the
     * private local repository (privateLocalRepository) and the directory where the time-machine extension records which
     * snapshot timestamp each dependency resolved to.
     */
    private File localRepository;
    private File metaDir;
    /**
     * The local repository the last run built into, the private one when it pinned the commit's snapshots and the
     * session's otherwise, and the settings file the language server is started with, which names it.
     */
    private File buildRepository;
    private File userSettings;

    /**
     * For a goal that forks the commit's build. Without the agent no module records coverage, so a run that requires it
     * would build, test and review the commit and only then fail at coverage capture. Called before the review starts,
     * the failure costs nothing, and every later run fails the same way until the artifacts resolve.
     */
    public void requireCoverageAgent(RunArgs args) throws MojoExecutionException {
        if (BooleanUtils.and(new boolean[] { BooleanUtils.negate(args.isIgnoreCoverage()), args.isFailOnUninstrumentedModule(), Objects.isNull(extensions.getJacocoAgent()) })) {
            throw new MojoExecutionException(String.format("could not resolve %s:%s:%s or the codiqo coverage injector, and coverage is required (codiqo.failOnUninstrumentedModule)",
                    JACOCO_GROUP_ID,
                    JACOCO_AGENT_ARTIFACT_ID,
                    JACOCO_AGENT_CLASSIFIER));
        }
    }
    /**
     * The compile run: the commit's production code and tests compiled and packaged, without running a test. A build
     * the author broke, or the environment failed, is the failed verdict; a failure on codiqo's side throws.
     */
    public BuildVerdict compile(RunArgs args, boolean timeMachineRequested, Duration offset, Duration timeout) throws Exception {
        return invoke(args, invocationRequest(args, timeMachineRequested, offset, BuildPhase.COMPILE, timeout), BuildPhase.COMPILE, timeout, List.of());
    }
    /**
     * The test run, on the compile run's classes, and its test run read from the JUnit reports in the report
     * directories the build tool names. A run the deadline cut short after its tests started is a test run cut short,
     * read from what its tests wrote.
     */
    public BuildVerdict test(RunArgs args, boolean timeMachineRequested, Duration offset, Duration timeout, Collection<File> reportDirectories) throws Exception {
        return invoke(args, invocationRequest(args, timeMachineRequested, offset, BuildPhase.TESTS, timeout), BuildPhase.TESTS, timeout, reportDirectories);
    }
    /** the snapshot pin the last run built with; empty after a run that pinned nothing */
    public Optional<SnapshotPin> snapshotPin() {
        return Optional.ofNullable(localRepository).map(repository -> new SnapshotPin(repository, metaDir));
    }
    /** the local repository the last run built into, and so the one the language server resolves from */
    public File buildRepository() {
        return buildRepository;
    }
    /**
     * The settings file the language server is started with, naming the repository the last run built into. It is
     * written when first asked for, once a compile run passed, rather than for every run: it carries the session's server
     * credentials, and a run the job's deadline kills never reaches close() to delete it.
     */
    public File languageServerSettings() throws IOException {
        if (Objects.isNull(userSettings)) {
            userSettings = LanguageServerMavenSettings.ofForkedBuild(mavenSession, buildRepository, log);
        }
        return userSettings;
    }
    /**
     * The reactor's modules as a compile run's event spy reported them, every module the build would have built included,
     * or none when no compile run wrote a report (a fork without the event spy, or a build that failed before Maven built
     * its reactor) or the report cannot be read. An unreadable report is the event spy of another codiqo build, whose
     * format can break the reader in any way it changed (a value it does not know, a key it does not write), so every
     * failure to read it is logged and leaves no module out, as no report does, rather than failing a commit whose source
     * can still be indexed.
     */
    public List<ReactorBuild.Module> reactorModules() {
        if (Objects.nonNull(reactorReport)) {
            try {
                return ReactorBuild.read(reactorReport.toPath());
            } catch (IOException | RuntimeException err) {
                log.warn("the compile report cannot be read, so the failed build's source-only index leaves no module out", err);
            }
        }
        return List.of();
    }
    /**
     * The snapshot metadata directory is deleted with the fork: the commit's project model reads it until the submission
     * is assembled. The fork's other temporary files are deleted when a later run replaces them or the JVM exits, and the
     * private local repository stays for the project's next commit.
     */
    @Override
    public void close() {
        FileUtils.deleteQuietly(metaDir);
        /** the settings file carries the session's server credentials, and the language server is stopped by now */
        FileUtils.deleteQuietly(userSettings);
    }
    public void warnIfHostTimeMachineMissing() {
        /**
         * the extension's core realm is not visible from the plugin realm, so a Class.forName probe always fails
         * even when the extension is active; detect it the same way the re-launch hint loads it — via the host
         * Maven's maven.ext.class.path
         */
        if (Strings.CS.contains(System.getProperty(MAVEN_EXT_CLASS_PATH), TIME_MACHINE_ARTIFACT_ID)) {
            return;
        }
        log.warn(String.format(
                "codiqo-maven-time-machine is not loaded in the host Maven — host-side POM model building resolves LATEST snapshots and may fail on historical commits whose POMs no longer interpolate against them. relaunch with: -Dmaven.ext.class.path=%s",
                Joiner.on(File.pathSeparator).join(extensionJarPaths(extensions.getTimeMachine()))));
    }
    @SuppressWarnings("deprecation")
    private InvocationRequest invocationRequest(RunArgs args, boolean timeMachineRequested, Duration targetOffset, BuildPhase phase, Duration deadline) throws IOException {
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
        boolean injectJacocoAgent = BooleanUtils.and(new boolean[] { BooleanUtils.negate(args.isIgnoreCoverage()), Objects.nonNull(extensions.getJacocoAgent()) });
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

        if (CollectionUtils.isNotEmpty(extensions.getBuildEventSpy())) {
            extensionClasspath.addAll(extensionJarPaths(extensions.getBuildEventSpy()));

            File reportFile = File.createTempFile("codiqo-buildfail-", ".log");
            reportFile.deleteOnExit();
            buildFailureReportFile = reportFile;
            props.setProperty(BuildFailureConfig.PROP_REPORT_FILE, reportFile.getAbsolutePath());
            if (BuildPhase.COMPILE == phase) {
                if (Objects.nonNull(compileReportFile)) {
                    Files.deleteIfExists(compileReportFile.toPath());
                }
                compileReportFile = File.createTempFile("codiqo-compile-", ".properties");
                compileReportFile.deleteOnExit();
                props.setProperty(CompileReport.PROP_REPORT_FILE, compileReportFile.getAbsolutePath());
            }
            if (Objects.nonNull(args.getBuildProgressFile())) {
                props.setProperty(BuildProgressConfig.PROP_PROGRESS_FILE, args.getBuildProgressFile().getAbsolutePath());
            }
        }

        if (timeMachineActive) {
            extensionClasspath.addAll(extensionJarPaths(extensions.getTimeMachine()));

            Instant ts = TimeMachineSupport.resolveCommitTimestamp(args);
            FileUtils.deleteQuietly(metaDir);
            metaDir = Files.createTempDirectory("codiqo-tm-").toFile();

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
            localRepository = privateLocalRepository();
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
                seedReleaseArtifacts(new File(mavenSession.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir().getAbsolutePath()), localRepository, new MavenLogFactory(log).getLogger(MavenFork.class));
            }

            buildRepository = localRepository;

            props.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, DateTimeFormatter.ISO_INSTANT.format(ts));
            props.setProperty(TimeMachineConfig.PROP_META_DIR, metaDir.getAbsolutePath());
            if (targetOffset.compareTo(Duration.ZERO) > 0) {
                props.setProperty(TimeMachineConfig.PROP_TARGET_OFFSET, targetOffset.toString());
            }
            log.info(String.format("time-machine enabled for commit %s (timestamp: %s, offset: %s, metaDir: %s, localRepository: %s)",
                    args.getCommitId(),
                    ts,
                    targetOffset,
                    metaDir.getAbsolutePath(),
                    localRepository.getAbsolutePath()));
        } else {
            /**
             * a non-time-machine attempt may follow a failed time-machine attempt; drop the failed attempt's
             * sidecar dir so MavenModuleDependencies never attaches its metadata to this build's submission, and
             * build into the session's own local repository instead of the private one, so the fallback resolves LATEST
             * from the shared one; no snapshot is pinned here, so the JDT import stays online against that repository.
             * The private repository itself is left on disk: its seeded releases are immutable and the next commit
             * reuses them, and its snapshots are cleared before they are ever read again.
             */
            FileUtils.deleteQuietly(metaDir);
            metaDir = null;
            localRepository = null;
            buildRepository = mavenSession.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir();
            /**
             * maven-invoker refuses a local repository that is not a directory yet, as an exception the fork reports as a
             * failure on codiqo's side, and a session that found everything in a read-only -Dmaven.repo.local.tail never
             * wrote to its own repository, so never created it
             */
            FileUtils.forceMkdir(buildRepository);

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
                extensionClasspath.addAll(extensionJarPaths(extensions.getTimeMachine()));

                Instant ts = TimeMachineSupport.resolveCommitTimestamp(args);
                props.setProperty(TimeMachineConfig.PROP_COMMIT_TIMESTAMP, DateTimeFormatter.ISO_INSTANT.format(ts));
                props.setProperty(TimeMachineConfig.PROP_LATEST_SNAPSHOTS, Boolean.TRUE.toString());
                log.info(String.format("time-machine pins versionless build plugins to commit %s (timestamp: %s); snapshots resolve to their latest deploy", args.getCommitId(), ts));
            }
        }

        /**
         * The fork, the language server and the purge of the source jars the server hangs on all use the repository the
         * run built into, which the fork is therefore told rather than left to find. Left to their defaults, a run that
         * pinned nothing built into whatever repository the fork's own settings name, the language server read
         * ~/.m2/settings.xml (m2e reads its own user settings, never the forked build's -Dmaven.repo.local or the
         * session's -s file), and the purge cleaned the session's repository: a session started with
         * -Dmaven.repo.local or with a settings file naming another repository purged a copy the server never read, and
         * the server hung on the very source jar jdtSourceExclusions names. The server's settings are the session's own,
         * so it also keeps their mirrors and credentials and drops the repositories it cannot transport, as on a pinned
         * run.
         *
         * A compile run drops the settings file of the run before it, which may name another repository. The test run
         * keeps the compile run's, which names the same one: the language server imports the work tree between the two
         * runs and was started with that file, which m2e reads again whenever it resolves, and a file deleted under it
         * would leave m2e on the user's own settings.
         */
        if (BuildPhase.COMPILE == phase) {
            FileUtils.deleteQuietly(userSettings);
            userSettings = null;
        }
        request.setLocalRepositoryDirectory(buildRepository);

        if (injectJacocoAgent) {
            extensionClasspath.addAll(extensionJarPaths(extensions.getCoverageInjector()));

            props.setProperty(CoverageInjectorConfig.PROP_AGENT_JAR, extensions.getJacocoAgent().getAbsolutePath());
            log.info("JaCoCo agent injection enabled: " + extensions.getJacocoAgent().getAbsolutePath());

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
                    () -> log.warn("codiqo's test agent is not packaged as a jar here, so a test JVM the test-run timeout kills loses its coverage"));
        }

        if (perTestTimeoutActive) {
            if (CollectionUtils.isNotEmpty(extensions.getSurefireInjector())) {
                extensionClasspath.addAll(extensionJarPaths(extensions.getSurefireInjector()));

                long perTestSeconds = args.getPerTestTimeout().getSeconds();
                props.setProperty(SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS, String.valueOf(perTestSeconds));
                log.info(String.format(Locale.ROOT, "per-test timeout injection enabled: %ds per JUnit 5 test method (SAME_THREAD)", perTestSeconds));
            } else {
                log.warn("per-test timeout requested but codiqo-maven-surefire-injector could not be resolved — per-test timeout not applied");
            }
        }

        if (CollectionUtils.isNotEmpty(extensionClasspath)) {
            props.setProperty(MAVEN_EXT_CLASS_PATH, Joiner.on(File.pathSeparator).join(extensionClasspath.stream().distinct().toList()));
            request.setProperties(props);
        }
        return request;
    }
    private BuildVerdict invoke(RunArgs args, InvocationRequest request, BuildPhase phase, Duration timeout, Collection<File> reportDirectories) throws Exception {
        CapturingOutputHandler sysout = new CapturingOutputHandler(new PrintStreamHandler(System.out, false));
        CapturingOutputHandler syserr = new CapturingOutputHandler(new PrintStreamHandler(System.err, false));
        request.setOutputHandler(sysout);
        request.setErrorHandler(syserr);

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
                log.warn(String.format(Locale.ROOT, "fork build reached its deadline, stopped %d process(es)", stopped));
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

        if (BuildPhase.COMPILE == phase && Objects.nonNull(compileReportFile) && compileReportFile.length() > 0L) {
            if (Objects.isNull(reactorReport)) {
                reactorReport = File.createTempFile("codiqo-reactor-", ".properties");
                reactorReport.deleteOnExit();
            }
            Files.copy(compileReportFile.toPath(), reactorReport.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }

        if (BooleanUtils.or(new boolean[] { timedOut, result.getExitCode() != 0 })) {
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
                    log.warn(reason + "; the commit is scored from the tests that finished");
                    return ended(args, phase, took.getDuration(), compilerFindings(args, sysout), Optional.of("the test run reached the build's deadline (" + timeout + ")"), reportDirectories);
                }
                if (args.isSkipOnBuildFailure()) {
                    log.warn(reason + ", skipping with category " + AnalysisExcludeCategory.BUILD_FAILURE);
                    return failed(args, reason, AnalysisExcludeCategory.BUILD_FAILURE, true, CompileFailure.none(), sysout, syserr);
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
                /**
                 * The report is read past its detail, since a failed download can be the last cause of a long stack trace. The
                 * console is not: there a parallel build's second failure, a download, would excuse the author's first.
                 */
                AnalysisExcludeCategory category = Maven.classifyForkFailure(helpLines, readBuildFailureReport()
                        .or(() -> buildFailureOutput(sysout, syserr).map(output -> StringUtils.abbreviate(output, args.getBuildErrorCaptureLimit())))
                        .orElse(reason));
                log.warn(String.format(Locale.ROOT, "fork build failed (exit code %d), skipping with category %s: %s", result.getExitCode(), category, reason));
                return failed(args, reason, category, false, compileFailure(args, phase), sysout, syserr);
            } else {
                throw new CommitBuildFailedException("maven build failed in fork, and codiqo.skipOnBuildFailure is false", result.getExecutionException());
            }
        }

        return ended(args, phase, took.getDuration(), compilerFindings(args, sysout), Optional.empty(), reportDirectories);
    }
    /**
     * How a run that built ended: a compile run, or a test run without coverage, passed in the time its fork took; a test
     * run with coverage is read from its reports and its test agent's records, as cut short when the deadline ended it.
     */
    private BuildVerdict ended(RunArgs args, BuildPhase phase, Duration took, List<CompilerFinding> compilerFindings, Optional<String> cutShort, Collection<File> reportDirectories) {
        if (BooleanUtils.or(new boolean[] { BuildPhase.COMPILE == phase, args.isIgnoreCoverage() })) {
            return BuildVerdict.passed(Optional.of(took), compilerFindings);
        }
        TestRun run = TestRuns.read(reportDirectories, Optional.ofNullable(testRecordDirectory).map(List::of).orElse(List.of()), new MavenMessageReporter(log));
        /** the directory was only registered for deletion while empty, and a record left in it would outlive the run */
        FileUtils.deleteQuietly(testRecordDirectory);
        return BuildVerdict.tested(cutShort.map(reason -> TestRuns.cutShort(run, reason)).orElse(run), Optional.of(took), compilerFindings);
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
                log.warn(String.format("could not inspect %s while clearing snapshots: %s", file, err.getMessage()));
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
        log.info(String.format(Locale.ROOT, "cleared %d snapshot versions from %s", cleared.get(), localRepository.getAbsolutePath()));
    }
    /** the Error Prone warnings this run printed, which its verdict carries */
    private List<CompilerFinding> compilerFindings(RunArgs args, CapturingOutputHandler sysout) throws IOException {
        List<CompilerFinding> toReturn = Lists.newArrayList(Sets.newLinkedHashSet(ErrorProneWarnings.findings(sysout.errorProneWarningLines(), args.getGit().getWorkTree())));
        if (CollectionUtils.isNotEmpty(toReturn)) {
            log.info(String.format(Locale.ROOT, "the build reported %d Error Prone findings", toReturn.size()));
        }
        return toReturn;
    }
    /** as it was printed: whose failure it is depends on the URL it names, which may be one of the secrets a detail loses */
    private Optional<String> buildFailureOutput(CapturingOutputHandler sysout, CapturingOutputHandler syserr) {
        return readBuildFailureReport()
                .or(sysout::capturedOutput)
                .or(syserr::capturedOutput);
    }
    private BuildVerdict.Failed failed(RunArgs args, String reason, AnalysisExcludeCategory category, boolean timedOut,
            CompileFailure compileFailure, CapturingOutputHandler sysout, CapturingOutputHandler syserr) {
        BuildVerdict.Failed.FailedBuilder toReturn = BuildVerdict.Failed.builder()
                .reason(SecretRedaction.redactText(reason, SecretRedaction.environment()))
                .category(category)
                .timedOut(timedOut)
                .compileFailure(compileFailure);
        buildFailureOutput(sysout, syserr).map(output -> BuildFailureClassifier.detail(output, args.getBuildErrorCaptureLimit())).ifPresent(toReturn::detail);
        return toReturn.build();
    }
    private Optional<String> readBuildFailureReport() {
        File reportFile = buildFailureReportFile;
        if (Objects.nonNull(reportFile) && reportFile.isFile() && reportFile.length() > 0L) {
            try (InputStream report = Files.newInputStream(reportFile.toPath())) {
                return Optional.of(new String(report.readNBytes(MAX_REPORT_BYTES), StandardCharsets.UTF_8));
            } catch (IOException err) {
                log.debug("failed to read build-failure report " + reportFile, err);
            }
        }
        return Optional.empty();
    }
    /**
     * The compile failure a failed build sends, which {@link CompilerErrors#checked} reads from the fork's
     * {@link ReactorBuild} report, or none. Only the compile run is read: it is the run that compiles, while a test run fails
     * on a test or on a plugin bound after it, whose output can quote another build's compile errors.
     */
    private CompileFailure compileFailure(RunArgs args, BuildPhase phase) throws IOException {
        if (BuildPhase.COMPILE == phase) {
            if (Objects.nonNull(compileReportFile) && compileReportFile.length() > 0L) {
                return CompilerErrors.checked(ReactorBuild.read(compileReportFile.toPath()), args.getGit(), args.getCommitId());
            }
        }
        return CompileFailure.none();
    }
    @VisibleForTesting
    public static void applyForkMavenOpts(InvocationRequest request, String forkMavenOpts) {
        if (StringUtils.isNotBlank(forkMavenOpts)) {
            request.setMavenOpts(forkMavenOpts.trim());
        }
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
    public static void seedReleaseArtifacts(File source, File target, io.codiqo.api.logging.Log log) throws IOException {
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
    private static List<String> extensionJarPaths(Collection<File> jars) {
        return jars.stream().map(File::getAbsolutePath).toList();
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
     * The jars the fork puts on its {@code maven.ext.class.path}, and the JaCoCo agent the coverage injector attaches. The
     * time machine is required; each other one is null when it could not be resolved, which turns its feature off.
     */
    @Value
    public static class Extensions {
        Collection<File> timeMachine;
        Collection<File> coverageInjector;
        Collection<File> surefireInjector;
        Collection<File> buildEventSpy;
        File jacocoAgent;

        public static Extensions resolve(Function<Artifact, Collection<File>> resolver, Properties versions, RunArgs args, Log log) {
            String codiqoVersion = AbstractAnalyzeMojo.requiredVersion(versions, "codiqo.version");
            Collection<File> buildEventSpy = null;
            Collection<File> coverageInjector = null;
            Collection<File> surefireInjector = null;
            MutableObject<File> jacocoAgent = new MutableObject<>();

            Collection<File> timeMachine = resolver.apply(new DefaultArtifact(CODIQO_GROUP_ID, TIME_MACHINE_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));

            /**
             * best-effort: the build-failure EventSpy is a purely diagnostic extension injected on every fork. if it
             * cannot be resolved (offline build, private mirror without the artifact), leave the jars null — buildProject
             * then falls back to scraping the console log instead of aborting the whole analysis.
             */
            try {
                buildEventSpy = resolver.apply(new DefaultArtifact(CODIQO_GROUP_ID, BUILD_EVENTSPY_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));
            } catch (Exception err) {
                log.debug("build-failure eventspy resolution failed", err);
            }

            if (BooleanUtils.negate(args.isIgnoreCoverage())) {
                /**
                 * agent resolution is best-effort: apply() sneaky-throws on an unresolvable artifact (offline build,
                 * private mirror without the runtime classifier), so catch it here and leave the jar null — coverage
                 * auto-injection then stays off instead of aborting the whole analysis. resolve the injector extension
                 * before the agent so a non-null agent jar always implies the injector jars are present too.
                 */
                try {
                    coverageInjector = resolver.apply(new DefaultArtifact(CODIQO_GROUP_ID, COVERAGE_INJECTOR_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));
                    resolver.apply(new DefaultArtifact(JACOCO_GROUP_ID, JACOCO_AGENT_ARTIFACT_ID, JACOCO_AGENT_CLASSIFIER, JAR_EXTENSION, AbstractAnalyzeMojo.requiredVersion(versions, "jacoco.version")))
                            .stream()
                            .filter(jar -> BooleanUtils.and(new boolean[]{
                                    jar.getName().startsWith(JACOCO_AGENT_ARTIFACT_ID + "-"),
                                    jar.getName().endsWith("-" + JACOCO_AGENT_CLASSIFIER + FilenameUtils.EXTENSION_SEPARATOR_STR + JAR_EXTENSION)}))
                            .findFirst()
                            .ifPresent(jacocoAgent::setValue);
                } catch (Exception err) {
                    log.warn("coverage auto-injection artifact resolution failed", err);
                }
                if (Objects.isNull(jacocoAgent.get())) {
                    log.warn(String.format("could not resolve %s:%s:%s; coverage auto-injection disabled", JACOCO_GROUP_ID, JACOCO_AGENT_ARTIFACT_ID, JACOCO_AGENT_CLASSIFIER));
                }

                /**
                 * best-effort like the other extensions: apply() sneaky-throws on an unresolvable artifact, so catch it
                 * and leave the jars null — the per-test timeout then stays off instead of aborting the analysis. only
                 * resolved when the timeout is actually going to be applied (tests run only on this coverage path).
                 */
                Duration perTestTimeout = args.getPerTestTimeout();
                if (Objects.nonNull(perTestTimeout) && perTestTimeout.compareTo(Duration.ZERO) > 0) {
                    try {
                        surefireInjector = resolver.apply(new DefaultArtifact(CODIQO_GROUP_ID, SUREFIRE_INJECTOR_ARTIFACT_ID, JAR_EXTENSION, codiqoVersion));
                    } catch (Exception err) {
                        log.warn("per-test timeout injector artifact resolution failed", err);
                    }
                }
            }

            return new Extensions(timeMachine, coverageInjector, surefireInjector, buildEventSpy, jacocoAgent.get());
        }
        /**
         * Resolves every codiqo jar {@link #resolve} can inject, and keeps none of the files, for a CI job that keeps
         * codiqo's snapshot deploys (the time machine's snapshot lock): the job keeps each deploy the first call to
         * resolve it took. The index call loads the plugin, while these jars were first resolved by the first commit's
         * call, a minute or more later, so a publish of codiqo in between paired the plugin with the next deploy's
         * injected jars for every commit of the job. Each is best-effort, as in {@link #resolve}: one that fails here is
         * resolved again by the commit's call, which reports it.
         */
        public static void resolveForTheJob(Function<Artifact, Collection<File>> resolver, String codiqoVersion, Log log) {
            for (String artifactId : List.of(TIME_MACHINE_ARTIFACT_ID, BUILD_EVENTSPY_ARTIFACT_ID, COVERAGE_INJECTOR_ARTIFACT_ID, SUREFIRE_INJECTOR_ARTIFACT_ID)) {
                try {
                    resolver.apply(new DefaultArtifact(CODIQO_GROUP_ID, artifactId, JAR_EXTENSION, codiqoVersion));
                } catch (Exception err) {
                    log.warn(String.format("%s:%s:%s did not resolve for the job; the first commit's build resolves it again, possibly from a later deploy of codiqo", CODIQO_GROUP_ID, artifactId, codiqoVersion), err);
                }
            }
        }
    }
    /**
     * What pins a commit's build to the snapshots of its time: the private local repository holding one timestamp per
     * snapshot, and the directory where the time-machine extension records which snapshot timestamp each dependency
     * resolved to.
     */
    public static final class SnapshotPin extends ImmutablePair<File, File> {
        private static final long serialVersionUID = 1L;

        public SnapshotPin(File localRepository, File metadataDirectory) {
            super(localRepository, metadataDirectory);
        }
        public File getLocalRepository() {
            return getLeft();
        }
        public File getMetadataDirectory() {
            return getRight();
        }
    }
    /**
     * The forked build runs twice. The compile run proves the commit compiles and lets the coverage injector check its
     * preconditions before any test runs; only then does the commit's paid local review start, so a build that cannot
     * resolve its dependencies or cannot be measured costs no review. The test run reuses the compiled classes.
     */
    @Getter
    @RequiredArgsConstructor
    private enum BuildPhase {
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
    @RequiredArgsConstructor
    private static final class CapturingOutputHandler implements InvocationOutputHandler {
        private static final Pattern HELP_LINE = Pattern.compile("\\[ERROR\\]\\s+\\[Help\\s+\\d+\\]\\s+");
        /** the banner surefire and failsafe print when a test JVM starts its tests */
        private static final String SUREFIRE_TESTS_BANNER = " T E S T S";
        private static final int MAX_CAPTURED_ERROR_LINES = 500;

        private final InvocationOutputHandler delegate;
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
        public Optional<String> capturedOutput() {
            return capturedLines.isEmpty() ? Optional.empty() : Optional.of(Joiner.on(CharUtils.LF).join(capturedLines));
        }
    }
}
