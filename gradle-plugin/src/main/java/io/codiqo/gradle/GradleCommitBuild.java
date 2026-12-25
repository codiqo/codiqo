package io.codiqo.gradle;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.jacoco.core.tools.ExecFileLoader;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.api.ClassGraphSpec;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.testing.TestRun;
import io.codiqo.api.testing.TestRuns;
import io.codiqo.core.ClassGraphWrapper;
import io.codiqo.gradle.model.AnalysisRequest;
import io.codiqo.gradle.model.ModuleData;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.outcome.BuildVerdict;
import io.codiqo.submit.outcome.CommitBuild;
import io.codiqo.submit.outcome.CompileFailure;
import io.codiqo.submit.outcome.CompileFailures;
import io.codiqo.submit.outcome.ModuleBuild;
import io.codiqo.util.DownloadFailedException;

/**
 * The commit's build as Gradle ran it: Gradle builds and tests the commit before the analysis worker starts, so every
 * step only reports what the build did, and none of them waits.
 */
public final class GradleCommitBuild implements CommitBuild {
    private static final String BUILD_FAILED = "build failed";
    private static final String TOML = "toml";

    private final AnalysisRequest request;
    private final RunArgs args;
    private final LogFactory logFactory;
    private final Log log;

    public GradleCommitBuild(AnalysisRequest request, RunArgs args, LogFactory logFactory) {
        this.request = Objects.requireNonNull(request);
        this.args = Objects.requireNonNull(args);
        this.logFactory = Objects.requireNonNull(logFactory);
        this.log = logFactory.getLogger(GradleCommitBuild.class);
    }
    /** Gradle analyses the working tree its build ran in, which the run leaves as it is */
    @Override
    public AutoCloseable checkout() {
        return () -> { };
    }
    /**
     * Whose failure a failed build is was decided where the failed tasks were read ({@link BuildFailures}), by the rules
     * Maven's output is read by: a download or a dependency that failed is the environment's, and an Error Prone crash is
     * the toolchain's and halts the run. Gradle reports no timeout apart from a failure, and javac's own crash reaches only
     * its console, so both count as the author's. A failed build's compile errors are read from how each project built
     * ({@link ModuleBuilds}), by the rules Maven's are ({@link CompileFailures}), and, as on Maven, only when a failed
     * build is tolerated: otherwise the run fails on the author's build, and a file the errors name that cannot be read
     * must not turn that into a failure on codiqo's side, which halts the project. A build that passed is checked, before
     * any review is paid for, for what the full analysis needs: the language server's lombok agent, and coverage the
     * tests recorded. Coverage is merged only here, after the exclusion gates: merging is pointless work for an excluded
     * commit, and the merge throws when it cannot stamp the merged file, which would fail a run that should have ended
     * in an exclusion.
     */
    @Override
    public BuildVerdict compile() throws IOException {
        if (StringUtils.isNotBlank(request.getBuildFailureDetail())) {
            if (StringUtils.isNotBlank(request.getCompilerCrash())) {
                throw new IllegalStateException("the compiler crashed in the analysis build, which is not the commit's doing: " + request.getCompilerCrash());
            }
            CompileFailure compileFailure = CompileFailure.none();
            if (args.isSkipOnBuildFailure()) {
                compileFailure = CompileFailures.checked(request.getModuleBuilds().stream()
                        .map(data -> new ModuleBuild(data.getId(), data.getBaseDirectory(), data.isAggregator(), data.isParent(), data.getInputs(), data.getDownstream(),
                                data.getResult(), data.getCompilerOutputs()))
                        .toList(), JavaCompileOutput::parse, GradleCommitBuild::isBuildLogic, args.getGit(), args.getCommitId());
            }
            return new BuildVerdict.Failed(BUILD_FAILED, Objects.requireNonNull(request.getBuildFailureCategory(), "a failed build's category"), request.getBuildFailureDetail(), false,
                    compileFailure);
        }

        /**
         * A failed download halts nothing: the jar's host may only be down, and a halt would keep every Gradle project from
         * its next run until an administrator resumed it. A jar no repository has is missing on the next run too, which
         * would build and test the same commit again, so that one halts with its reason.
         */
        if (StringUtils.isNotBlank(request.getLombokAgentError())) {
            if (request.isLombokAgentMissing()) {
                throw new IllegalStateException(request.getLombokAgentError());
            }
            throw new DownloadFailedException(request.getLombokAgentError());
        }

        if (BooleanUtils.negate(args.isIgnoreCoverage())) {
            for (ModuleData module : request.getModules()) {
                mergeCoverageParts(module, log);
            }
            if (args.isFailOnUninstrumentedModule()) {
                requireCoverage(request.getModules(), log);
            }
        }
        return BuildVerdict.passed(Optional.empty());
    }
    /** Gradle described every module before the analysis started, and the request carries that description */
    @Override
    public BuildVerdict modules() {
        return BuildVerdict.passed(Optional.empty());
    }
    /** nothing to set aside: Gradle's import asks Gradle itself for the build, and the build already ran */
    @Override
    public AutoCloseable importable() {
        return () -> { };
    }
    /** the tests ran in Gradle's build; their reports are read only when the run measures coverage */
    @Override
    public BuildVerdict test() {
        if (args.isIgnoreCoverage()) {
            return BuildVerdict.passed(Optional.empty());
        }
        List<File> reports = request.getModules().stream().flatMap(module -> module.getTestReportDirectories().stream()).map(File::new).distinct().toList();
        List<File> records = request.getModules().stream().flatMap(module -> module.getTestRecordDirectories().stream()).map(File::new).distinct().toList();
        return BuildVerdict.tested(TestRuns.read(reports, records, log), Optional.empty());
    }
    /**
     * The modules the collector read from Gradle's model before the build, as projects whose class output and classpath
     * the build produced, and the class graph scanned over them.
     */
    @Override
    public ModuleSet projects() {
        Set<URI> jars = Sets.newLinkedHashSet();
        List<ProjectSpec> modules = Lists.newArrayList();
        List<File> excludedDirectories = Lists.newArrayList();
        for (ModuleData module : request.getModules()) {
            if (isExcluded(module)) {
                excludedDirectories.add(new File(module.getBaseDirectory()));
                continue;
            }

            GradleProjectWrapper wrapper = new GradleProjectWrapper();
            wrapper.setId(module.getId());
            wrapper.setGroupId(module.getGroupId());
            wrapper.setArtifactId(module.getArtifactId());
            wrapper.setName(module.getArtifactId());
            wrapper.setVersion(module.getVersion());
            wrapper.setPackaging(module.getPackaging());
            wrapper.setDescription(module.getDescription());
            wrapper.setBaseDirectory(new File(module.getBaseDirectory()));

            File classesDir = new File(module.getOutputDirectory());
            wrapper.setOutputDirectory(classesDir);
            if (classesDir.exists()) {
                jars.add(classesDir.toURI());
            }

            File coverage = new File(module.getCoveragePath());
            if (coverage.exists()) {
                wrapper.setCoverage(Optional.of(coverage));
            }

            for (String path : module.getCompileSourceRoots()) {
                File dir = new File(path);
                wrapper.getDeclaredSourceRoots().add(dir);
                if (dir.exists()) {
                    wrapper.getCompileSourceRoots().add(dir);
                }
            }
            for (String path : module.getTestCompileSourceRoots()) {
                File dir = new File(path);
                wrapper.getDeclaredTestSourceRoots().add(dir);
                if (dir.exists()) {
                    wrapper.getTestCompileSourceRoots().add(dir);
                }
            }
            for (String path : module.getTestReportDirectories()) {
                wrapper.getTestReportDirectories().add(new File(path));
            }
            for (String path : module.getCompileClasspathElements()) {
                File file = new File(path);
                if (file.exists()) {
                    wrapper.getCompileClasspathElements().add(file);
                    jars.add(file.toURI());
                }
            }
            for (String path : module.getTestClasspathElements()) {
                File file = new File(path);
                if (file.exists()) {
                    wrapper.getTestClasspathElements().add(file);
                    jars.add(file.toURI());
                }
            }
            wrapper.setDependencies(module.getDependencies());

            modules.add(wrapper);
        }

        ClassGraphSpec graphSpec = ClassGraphWrapper.scan(jars);
        modules.forEach(spec -> {
            if (spec instanceof GradleProjectWrapper wrapper) {
                wrapper.setScan(graphSpec);
            }
        });
        return new ModuleSet(modules, excludedDirectories, graphSpec);
    }
    /**
     * The modules the collector read from Gradle's model before any task ran, which a failed build has as well, give the
     * directories the source-only index leaves out.
     */
    @Override
    public ModuleSet sourceOnlyModules() {
        List<File> excludedDirectories = request.getModules().stream().filter(this::isExcluded).map(module -> new File(module.getBaseDirectory())).toList();
        return ModuleSet.ofWorkTree(GradleSourceOnlyProjectSpec.forWorkTree(args.getGit().getWorkTree(), request), excludedDirectories);
    }
    @Override
    public ModuleDependencies dependencies() {
        return new GradleModuleDependencies();
    }
    /** Gradle's worker prints no summary: its output is the analysis it writes beside the build */
    @Override
    public void printSummary(SubmissionContext ctx) {
    }
    private boolean isExcluded(ModuleData module) {
        boolean toReturn = args.isExcludedProject(module.getGroupId(), module.getArtifactId());
        if (toReturn) {
            log.info("excluding module %s:%s (codiqo.excludeProjects)", module.getGroupId(), module.getArtifactId());
        }
        return toReturn;
    }
    /**
     * Folds every Test task's exec part into the single per-module file the analysis reads. Gradle deletes a Test
     * task's jacoco destination file before the task runs, so the parts cannot share one path (see
     * {@link GradleBuildSupport#jacocoExecPart}); a shared path would keep only the last Test task's coverage.
     */
    @VisibleForTesting
    public static void mergeCoverageParts(ModuleData module, Log log) throws IOException {
        File merged = new File(module.getCoveragePath());
        File[] parts = merged.getParentFile().listFiles(file -> file.getName().startsWith(AnalysisEngine.EXEC_PART_PREFIX));
        if (ArrayUtils.isNotEmpty(parts)) {
            ExecFileLoader loader = new ExecFileLoader();
            long oldestPart = Long.MAX_VALUE;
            for (File part : parts) {
                loadPart(loader, part, log);
                oldestPart = Math.min(oldestPart, part.lastModified());
            }
            loader.save(merged, false);

            /**
             * The merged file carries the OLDEST contributing part's timestamp, not the merge's own. A part left
             * behind by a PREVIOUS checkout is stale and only its age can say so, while a part whose Test task was
             * up-to-date this build is still valid. A fresh timestamp would hand
             * JvmCoverage.capture a file that always looks newer than the sources, permanently
             * disarming its staleness guard and letting one commit be scored with another commit's coverage.
             */
            if (BooleanUtils.negate(merged.setLastModified(oldestPart))) {
                throw new IOException(String.format(Locale.ROOT,
                        "could not stamp %s with the oldest contributing exec part's time (%d); refusing to continue because the coverage staleness guard would be bypassed",
                        merged.getAbsolutePath(), oldestPart));
            }

            log.info("merged %d jacoco exec part(s) for %s into %s (stamped %s from the oldest part)",
                    parts.length,
                    module.getArtifactId(),
                    merged.getAbsolutePath(),
                    Instant.ofEpochMilli(oldestPart));
        }
    }
    /**
     * codiqo's test agent has JaCoCo append to the part while the tests run (TestRecords), so a test JVM killed in the
     * middle of such a write leaves the part cut inside a block, or garbled where a later test JVM of the same task
     * appended. Each part is read on its own and what was read before the failure is kept, as JacocoExecFiles does on the
     * analysis side, which this plugin compiles without; a part of which nothing could be read still fails.
     */
    private static void loadPart(ExecFileLoader loader, File part, Log log) throws IOException {
        ExecFileLoader read = new ExecFileLoader();
        try {
            read.load(part);
        } catch (IOException err) {
            if (read.getExecutionDataStore().getContents().isEmpty()) {
                throw err;
            }
            log.warn("%s could not be read to its end (%s), cut by a test JVM's kill: the coverage before the cut is kept", part, err.getMessage());
        }
        read.getSessionInfoStore().accept(loader.getSessionInfoStore());
        read.getExecutionDataStore().accept(loader.getExecutionDataStore());
    }
    /**
     * A module whose tests ran but which has no merged coverage: the agent did not attach. Coverage capture finds the
     * same thing later, after the review has started; found here, the run fails before the review is paid for.
     */
    private static void requireCoverage(List<ModuleData> modules, Log log) throws IOException {
        List<String> uninstrumented = Lists.newArrayList();
        for (ModuleData module : modules) {
            TestRun moduleRun = TestRuns.read(module.getTestReportDirectories().stream().map(File::new).toList(), log);
            boolean testsRan = moduleRun.getTests() > moduleRun.getSkipped();
            if (BooleanUtils.and(new boolean[] { testsRan, BooleanUtils.negate(new File(module.getCoveragePath()).isFile()) })) {
                uninstrumented.add(module.getGroupId() + ":" + module.getArtifactId());
            }
        }
        if (CollectionUtils.isNotEmpty(uninstrumented)) {
            throw new IOException(String.format("coverage is required (codiqo.failOnUninstrumentedModule) but the tests of %s ran without the JaCoCo agent writing coverage",
                    Joiner.on(", ").join(uninstrumented)));
        }
    }
    /**
     * Whether a file is Gradle build logic: a Groovy or Kotlin script, its properties, or any TOML file, since the
     * settings can load a version catalog from a file of any name ({@code from(files('app/deps.toml'))}). Any of them can
     * configure any project of the build wherever it lies ({@code project(':app') {}} or {@code allprojects {}} in a leaf
     * project's script, a script another project applies with {@code apply from:}), and Gradle names neither the scripts
     * it applied nor the catalogs it read. A change to one therefore counts as seen by every project, so its commit is
     * never held while a project failed: counted as seen by its own project alone, a leaf script that broke another
     * project would be held as that project's inherited break. A TOML file Gradle never reads, a {@code Cargo.toml}, is
     * counted as well: it costs its commit the hold, and never holds one wrongly.
     */
    private static boolean isBuildLogic(Path file) {
        String name = file.getFileName().toString();
        return BooleanUtils.or(new boolean[] { FileKinds.isGradleBuildFile(name), Strings.CI.equals(TOML, FilenameUtils.getExtension(name)) });
    }
}
