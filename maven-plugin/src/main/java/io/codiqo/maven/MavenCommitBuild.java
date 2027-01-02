package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuildingRequest;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.RefSpec;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.Lists;

import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.maven.populator.MavenModuleDependencies;
import io.codiqo.maven.populator.SubmissionSummaryPrinter;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.outcome.BuildFailureClassifier;
import io.codiqo.submit.outcome.BuildVerdict;
import io.codiqo.submit.outcome.CommitBuild;
import io.codiqo.util.JGit;
import io.codiqo.util.MemoryReport;
import lombok.Builder;

/**
 * The commit's build as Maven runs it: the commit is checked out in a clone of the developer's repository, then built in
 * a forked Maven twice, its production code and then its tests, with the time machine pinning each dependency's snapshot
 * to the commit's date.
 */
public final class MavenCommitBuild implements CommitBuild {
    /**
     * Back-off ladder mirroring how stale a developer's local snapshot copy may have been when the commit was built:
     * Maven's default updatePolicy is daily, so the snapshot the author compiled against can be up to a day older than
     * the commit. Each rung steps the snapshot resolution target further back from the commit instant, so a commit
     * that only compiled against such a stale copy still finds the snapshot it was built with.
     */
    private static final List<Duration> TIME_MACHINE_BACKOFF_LADDER = List.of(
            Duration.ZERO,
            Duration.ofMinutes(15),
            Duration.ofHours(1),
            Duration.ofHours(4),
            Duration.ofDays(1));
    /**
     * per-attempt excerpt of the structured failure detail kept in the exclusion history — enough to carry the
     * actual compiler/model errors (not just the first line) without ballooning the persisted detail
     */
    private static final int ATTEMPT_DETAIL_LIMIT = 4096;
    private static final String ATTEMPT_SEPARATOR = StringUtils.repeat(CharUtils.LF, 2);

    private final RunArgs args;
    private final MavenFork fork;
    private final MavenReactorWalk walk;
    private final MavenSession mavenSession;
    private final MavenProject project;
    private final String jdtSourceExclusions;
    private final Log log;
    private final Collection<MavenProject> reactors = Lists.newLinkedList();
    private ProjectBuildingRequest buildingRequest;
    /**
     * How far before the commit instant the build resolves its snapshots: the rung of the time-machine ladder the compile
     * run is on, then the one that compiled, and empty when the time machine is off or the build fell back to the latest
     * snapshots. The host's model building (pre-flight, root model, module walk) pins to the same offset and the test run
     * builds at it, so neither resolves other snapshots than the run that compiled.
     */
    private Optional<Duration> offset = Optional.empty();
    /**
     * How long the fork of the compile run that compiled ran, the last rung of the time-machine ladder when it ran. The
     * test run gets what that run left of the build timeout, and the time travels in the test-run record. The host's
     * root model, built after the fork, is left out: it can resolve parent and BOM POMs over the network, and counting it
     * could leave the test run a negative timeout.
     */
    private Duration compileTook = Duration.ZERO;
    /** the root model as the host built it after the compile run that compiled, which the module models are read from */
    private MavenProject compiledProject;
    /** the clone's POMs relaxed for the import, given back after it and, whatever is left, before the tests */
    private final OutOfModuleResources outOfModuleResources;
    /** whether the work tree was readied before, so that a language server may be running (see {@link #importable()}) */
    private boolean readied;

    @Builder
    private MavenCommitBuild(RunArgs args, MavenFork fork, MavenReactorWalk walk, MavenSession mavenSession, MavenProject project, String jdtSourceExclusions, Log log) {
        this.args = Objects.requireNonNull(args);
        this.fork = fork;
        this.walk = walk;
        this.mavenSession = mavenSession;
        this.project = project;
        this.jdtSourceExclusions = jdtSourceExclusions;
        this.log = log;
        this.outOfModuleResources = new OutOfModuleResources(log);
    }
    /**
     * A clone keeps the developer's working directory untouched and keeps uncommitted files out of the analysis; it is
     * cleaned and hard reset before the commit is checked out, so the commit is analysed exactly as it was. Closing it
     * deletes the clone: by then the commit's outcome is decided and reported, so a clone that will not delete is left
     * behind rather than failing the run. The private local repository deliberately outlives it, since every commit of
     * the project shares it and its seeded releases are what make the next commit cheap.
     */
    @Override
    public AutoCloseable checkout() throws Exception {
        File temp = Files.createTempDirectory("codiqo").toFile();
        temp.deleteOnExit();

        StopWatch stopWatch = StopWatch.createStarted();
        StoredConfig originalConfig = args.getGit().getConfig();

        Repository original = args.getGit();
        String sourceUri = original.getDirectory().toURI().toString();
        ObjectId sourceHead = original.resolve(Constants.HEAD);

        Repository clone = new FileRepositoryBuilder().setGitDir(new File(temp, ".git")).build();
        /** the run's repository is the developer's again once the clone is gone, so nothing reads a deleted one */
        AutoCloseable toReturn = () -> {
            args.setGit(original);
            clone.close();
            try {
                FileUtils.deleteDirectory(temp);
            } catch (IOException err) {
                log.warn("could not delete the analysis checkout " + temp + ", leaving it behind: " + err);
            }
        };
        try {
            clone.create(false);

            StoredConfig initialConfig = clone.getConfig();
            initialConfig.setString("remote", "origin", "url", sourceUri);
            initialConfig.save();

            try (Git git = Git.wrap(clone)) {
                git.fetch()
                        .setRemote("origin")
                        .setRefSpecs(new RefSpec("+refs/*:refs/*"))
                        .call();
            }

            JGit.copyShallowBoundary(args.getGit(), clone);

            RefUpdate headUpdate = clone.updateRef(Constants.HEAD, true);
            headUpdate.setNewObjectId(sourceHead);
            headUpdate.forceUpdate();

            stopWatch.stop();
            log.info(String.format("cloned directory: %s for analysis in %s", temp.getAbsolutePath(), stopWatch.toString()));

            /** The clone needs the original remote URLs, or relative URLs in the build no longer resolve. */
            StoredConfig cloneConfig = clone.getConfig();
            try {
                for (String remote : originalConfig.getSubsections("remote")) {
                    String url = originalConfig.getString("remote", remote, "url");
                    String fetch = originalConfig.getString("remote", remote, "fetch");
                    if (StringUtils.isNotEmpty(url)) {
                        cloneConfig.setString("remote", remote, "url", url);
                        args.getRemoteUrls().add(url);
                    }
                    if (StringUtils.isNotEmpty(fetch)) {
                        cloneConfig.setString("remote", remote, "fetch", fetch);
                    }
                }
            } finally {
                cloneConfig.save();
            }

            args.setGit(clone);
            try (Git git = Git.wrap(clone)) {
                git.clean().setCleanDirectories(true).setForce(true).call();
                git.reset().setMode(ResetCommand.ResetType.HARD).call();

                git.checkout().setForced(true).setName(args.getCommitId()).call();
                log.info(String.format("checked out commit ID: %s", args.getCommitId()));
            }
            return toReturn;
        } catch (Exception err) {
            toReturn.close();
            throw err;
        }
    }
    /**
     * The compile run, with the time-machine snapshot resolver first, pinning each dependency's snapshot deploy closest
     * to the commit date. If that fails, because the commit-date snapshot is unavailable or the source no longer compiles
     * against it, the resolution target steps back through the ladder, then falls back to latest snapshots. A missing
     * coverage agent fails before anything is built: a commit with nothing to measure was excluded before this, and the
     * failure halts the project, where checked earlier it halted nothing and every scheduled run failed the same way.
     */
    @Override
    public BuildVerdict compile() throws Exception {
        fork.requireCoverageAgent(args);

        /**
         * host-side ProjectBuilder calls (pre-flight, root and module model building) resolve snapshot parents and BOM
         * imports in THIS JVM, where the time machine only applies when the extension is loaded via the host
         * maven.ext.class.path. Pin those calls to the commit instant, shifted by the successful attempt's back-off
         * offset, so a later snapshot deploy that breaks historical POM interpolation cannot fail the analysis of an
         * older commit.
         */
        if (args.isTimeMachineEnabled()) {
            offset = Optional.of(Duration.ZERO);
            fork.warnIfHostTimeMachineMissing();
        }

        buildingRequest = Maven.buildingRequest(mavenSession);
        Maven.pinMultiModuleProjectDirectory(buildingRequest, args.getGit().getWorkTree());
        if (Objects.nonNull(args.getJavaHome())) {
            Maven.pinJdk(buildingRequest, args.getJavaHome());
        }
        if (offset.isPresent()) {
            Maven.isolateRepositorySession(buildingRequest);
        }
        /**
         * pre-flight host model building is advisory only: the host JVM lacks the analyzed project's
         * .mvn/extensions.xml environment, so its resolution failures are not authoritative — the fork build decides,
         * and a genuine dependency problem resurfaces there
         */
        walk.preFlight(args, offset).ifPresent(failed -> log.warn(String.format("pre-flight host model building failed (%s), deferring to fork build", failed.getReason())));

        BuildVerdict compiled;
        if (args.isTimeMachineEnabled()) {
            compiled = buildWithBackoff();
        } else {
            compiled = fork.compile(args, false, Duration.ZERO, args.getBuildTimeout());
        }
        if (compiled instanceof BuildVerdict.Passed passed) {
            compileTook = passed.getTook().orElseThrow();
            args.setMavenUserSettings(fork.languageServerSettings());
            compiledProject = walk.rootModel(args, offset, buildingRequest);
        }
        return compiled;
    }
    /**
     * The host builds the module models from the compile run's root model: the test run builds the same POMs at
     * the same offset, so its models would be the same, and the language server's import needs them before it.
     */
    @Override
    public BuildVerdict modules() throws Exception {
        Optional<BuildVerdict.Failed> modules = walk.buildAndCollectModules(
                compiledProject,
                args.getGit().getWorkTree(),
                buildingRequest,
                args,
                offset,
                fork.snapshotPin().map(MavenFork.SnapshotPin::getLocalRepository),
                reactors);
        if (modules.isPresent()) {
            return modules.get();
        }
        return BuildVerdict.passed(Optional.empty());
    }
    /**
     * Source JARs the language server hangs on are purged, and the clone's POMs relaxed so it can import every
     * module, until the import is done.
     */
    @Override
    public AutoCloseable importable() throws IOException {
        /**
         * The source jars are purged from the repository the language server reads, which is the one the fork built into
         * and its settings file names: the private repository when the time machine pinned the build's snapshots, the
         * session's otherwise. Purged from another, the jars the fork downloaded stay, and the server hangs on the very
         * source jar jdtSourceExclusions names.
         *
         * <p>Every readying purges, since the test run can download such a jar again, but only the first drops the shared
         * index: the analysis readies the work tree again while the server runs and the review still asks it.
         */
        boolean purged = MavenProjects.purgeNonJavaSourceJars(log, mavenSession, fork.buildRepository(), jdtSourceExclusions, reactors);
        if (BooleanUtils.and(new boolean[] { purged, BooleanUtils.isFalse(readied) })) {
            MavenProjects.invalidateSharedIndex(log, args);
        }
        readied = true;
        return outOfModuleResources.relax(args.getGit().getWorkTree());
    }
    /**
     * The test run builds on the compile run's pinned snapshots, at the offset that compiled, within what that compile
     * run left of the build timeout. Only the run that compiled counts: every rung of the time-machine ladder has a whole
     * build timeout of its own, so measuring from the first rung left a commit that needed the ladder a test run of a
     * few minutes, or a negative timeout that killed the fork at once. A POM relaxed for the import that a failed
     * readying could not give back is given back first: the run holds that failure until the tests ran, as it holds a
     * failed import, and a POM that still cannot be written fails the run here instead of being built as the commit's.
     */
    @Override
    public BuildVerdict test() throws Exception {
        outOfModuleResources.giveBack();

        return fork.test(
                args,
                offset.isPresent(),
                offset.orElse(Duration.ZERO),
                args.getBuildTimeout().minus(compileTook),
                reactors.stream().flatMap(reactor -> TestReportDirectories.resolve(reactor).stream()).distinct().toList());
    }
    /**
     * The reactor's modules as the host model built them, scanned into one class graph once the tests ran, since each
     * module's coverage file is read here.
     */
    @Override
    public ModuleSet projects() throws Exception {
        ModuleSet toReturn = MavenProjects.scan(log, args, reactors);
        log.info(MemoryReport.snapshot("after classgraph scan"));
        return toReturn;
    }
    /**
     * The modules codiqo.excludeProjects names are read from the compile run's report, and only when it names any. A
     * build that failed before Maven built its reactor (a POM that does not parse, a module the commit lists but did not
     * add) reported none, so its source-only index leaves no module out, and the run says so; the commit's POMs are not
     * walked instead, since that walk can itself fail or download on a tree whose build just failed.
     */
    @Override
    public ModuleSet sourceOnlyModules() throws IOException {
        List<File> excludedDirectories = List.of();
        if (StringUtils.isNotBlank(args.getExcludeProjects())) {
            List<ReactorBuild.Module> modules = fork.reactorModules();
            if (CollectionUtils.isEmpty(modules)) {
                log.warn("codiqo.excludeProjects is set, but the failed build reported no modules, so its source-only index leaves none out");
            }
            excludedDirectories = MavenProjects.excludedDirectories(log, args, modules);
        }
        return ModuleSet.ofWorkTree(SourceOnlyProjectSpec.forWorkTree(args.getGit().getWorkTree(), project), excludedDirectories);
    }
    @Override
    public ModuleDependencies dependencies() {
        return new MavenModuleDependencies(fork.snapshotPin().map(MavenFork.SnapshotPin::getMetadataDirectory));
    }
    @Override
    public void printSummary(SubmissionContext ctx) {
        new SubmissionSummaryPrinter(log).accept(ctx);
    }
    @VisibleForTesting
    public BuildVerdict buildWithBackoff() throws Exception {
        Instant commitTimestamp = TimeMachineSupport.resolveCommitTimestamp(args);
        List<String> attemptFailures = Lists.newArrayList();
        BuildVerdict.Failed firstSkipped = null;
        Duration rung = Duration.ZERO;
        for (;;) {
            offset = Optional.of(rung);
            BuildVerdict outcome = fork.compile(args, true, rung, args.getBuildTimeout());
            if (outcome instanceof BuildVerdict.Passed) {
                return outcome;
            }

            /**
             * sidecars must be read before the next invocationRequest call, which deletes the superseded meta dir.
             * A dependency-resolution failure cannot be fixed by stepping further back, so the ladder short-circuits
             * to the latest-snapshots attempt.
             */
            BuildVerdict.Failed skipped = (BuildVerdict.Failed) outcome;
            if (Objects.isNull(firstSkipped)) {
                firstSkipped = skipped;
            }
            attemptFailures.add(attemptEntry("offset " + rung, skipped));

            /**
             * a timeout is the one failure the ladder must not answer with another attempt: it is no evidence that
             * the snapshot picks were wrong, and every further rung costs another full buildTimeout — more than the
             * deadline wrapping the whole commit can absorb.
             */
            if (skipped.isTimedOut()) {
                log.warn(String.format("commit %s: time-machine build timed out at offset %s, not retrying", args.getCommitId(), rung));
                return new BuildVerdict.Failed(
                        firstSkipped.getReason(), firstSkipped.getCategory(), attemptHistoryDetail(attemptFailures), true, firstSkipped.getCompileFailure());
            }

            Optional<Duration> next;
            if (AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE == skipped.getCategory()) {
                next = Optional.empty();
            } else {
                List<Instant> pickedDeploys = TimeMachineBackoff.readPickedDeploys(fork.snapshotPin().map(MavenFork.SnapshotPin::getMetadataDirectory).orElseThrow());
                next = TimeMachineBackoff.nextOffset(TIME_MACHINE_BACKOFF_LADDER, rung, commitTimestamp, pickedDeploys);
            }
            if (next.isEmpty()) {
                log.warn(String.format("commit %s: time-machine build failed at offset %s (%s), retrying with latest snapshots", args.getCommitId(), rung, skipped.getReason()));
                offset = Optional.empty();
                BuildVerdict latest = fork.compile(args, false, Duration.ZERO, args.getBuildTimeout());
                if (latest instanceof BuildVerdict.Failed lastSkipped) {
                    attemptFailures.add(attemptEntry("latest snapshots", lastSkipped));
                    /**
                     * the first attempt is the commit-faithful build, so its failure describes the commit's true
                     * state; later attempts fail against increasingly anachronistic picks. Headline the first, and
                     * keep the full ladder in the detail. A last attempt that timed out says so, as a timeout at any
                     * other rung does: without it the timeout read as the author's broken build, whose commit is
                     * reviewed and scored as degraded, where a build that ran out of time is the environment's.
                     */
                    return new BuildVerdict.Failed(firstSkipped.getReason(), firstSkipped.getCategory(), attemptHistoryDetail(attemptFailures), lastSkipped.isTimedOut(),
                            firstSkipped.getCompileFailure());
                }
                return latest;
            }

            rung = next.get();
            log.warn(String.format("commit %s: time-machine build failed (%s), retrying with target offset %s", args.getCommitId(), skipped.getReason(), rung));
        }
    }
    private static String attemptEntry(String label, BuildVerdict.Failed skipped) {
        String toReturn = label + ": " + skipped.getReason();
        if (StringUtils.isNotBlank(skipped.getDetail())) {
            toReturn += CharUtils.LF + BuildFailureClassifier.detail(skipped.getDetail(), ATTEMPT_DETAIL_LIMIT);
        }
        return toReturn;
    }
    private static String attemptHistoryDetail(List<String> attemptFailures) {
        return "time-machine attempts:" + ATTEMPT_SEPARATOR + Joiner.on(ATTEMPT_SEPARATOR).join(attemptFailures);
    }
}
