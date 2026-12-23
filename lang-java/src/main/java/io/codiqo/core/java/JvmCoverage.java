package io.codiqo.core.java;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.io.filefilter.IOFileFilter;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.eclipse.collections.api.set.primitive.MutableLongSet;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IBundleCoverage;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.analysis.ILine;
import org.jacoco.core.analysis.IPackageCoverage;
import org.jacoco.core.analysis.ISourceFileCoverage;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.tools.ExecFileLoader;
import org.slf4j.event.Level;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.coverage.CoverageExclusionReason;
import io.codiqo.api.coverage.ExcludedCoverageClass;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.lang.spec.JavaCodeBlockInfo;
import lombok.RequiredArgsConstructor;
import lombok.Value;

/**
 * The JaCoCo coverage of an analysed build: loads the execution data its modules left, refuses data older than the
 * sources it describes, resolves every module's classes against it, a module exercised only by another module's tests
 * included, drops the names no copy can be trusted for, and gives the rest to the units and files of the analysis.
 */
@RequiredArgsConstructor
public class JvmCoverage {
    /**
     * Every line of every method of the project is converted, and most lines share a handful of values (an empty line, a
     * line hit once): JaCoCo shares its own line objects the same way, and one object per line held millions of copies on
     * a large multi-module project.
     */
    private static final Interner<LineCoverage> LINES = Interners.newStrongInterner();

    private static final String META_INF_DIR = "META-INF";

    /**
     * Surefire, Failsafe and Gradle's junitXml writer all name a JUnit XML report {@code TEST-*.xml}, so one filter
     * detects an executed test run under either build tool.
     */
    private static final IOFileFilter JUNIT_REPORT_FILTER = FileFilterUtils.and(
            FileFilterUtils.prefixFileFilter("TEST-"),
            FileFilterUtils.suffixFileFilter(FilenameUtils.EXTENSION_SEPARATOR_STR + "xml"));

    private final Log log;
    private final RunArgs args;

    public void capture(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        StopWatch stopWatch = StopWatch.createStarted();

        ExecFileLoader loader = new ExecFileLoader();
        Map<File, LoadedExec> loadedExecs = Maps.newLinkedHashMap();
        List<ProjectSpec> coveredProjects = loadOwnedCoverage(summary, loader, loadedExecs);

        if (MapUtils.isNotEmpty(loadedExecs)) {
            admitCrossModuleCoverage(summary, loadedExecs.values(), coveredProjects);
        }

        if (CollectionUtils.isEmpty(coveredProjects)) {
            return;
        }

        Map<File, ISourceFileCoverage> coverages = Maps.newLinkedHashMap();
        List<IClassCoverage> collisions = Lists.newArrayList();
        CoverageTotals totals = analyzeModules(coveredProjects, loader.getExecutionDataStore(), coverages, collisions);

        if (CollectionUtils.isNotEmpty(collisions)) {
            reportCollisions(collisions, coverages, summary, analysis);
        }

        log.info("coverage: %d/%d lines covered across %d modules (%d packages, %d classes analyzed)",
                totals.getCoveredLines(),
                totals.getLines(),
                coveredProjects.size(),
                totals.getPackages(),
                totals.getClasses());

        attributeBlockCoverage(summary, coverages);
        attributeFileCoverage(analysis, coverages);

        stopWatch.stop();
        log.info("jacoco coverage analysis completed in %s", stopWatch);
    }
    /**
     * Loads the exec file each module produced for itself, and refuses to go on when a module whose tests demonstrably
     * ran produced none at all.
     */
    private List<ProjectSpec> loadOwnedCoverage(IndexingSummary summary, ExecFileLoader loader, Map<File, LoadedExec> loadedExecs) throws IOException {
        List<ProjectSpec> toReturn = Lists.newArrayList();
        List<String> uninstrumentedModules = Lists.newArrayList();

        for (ProjectSpec project : summary.getModules().getProjects()) {
            Optional<File> coverage = project.coverage();
            if (coverage.isPresent()) {
                File file = coverage.get();
                verifyCoverageNotStale(summary.getSourceDates().newest(project), file);

                /**
                 * An aggregated destFile configuration points every module at the same file, so it is loaded once;
                 * loading it again would merge the same probes twice. The staleness check above still runs for each
                 * module.
                 */
                if (BooleanUtils.negate(loadedExecs.containsKey(file))) {
                    if (BooleanUtils.negate(JacocoExecFiles.load(loader, file))) {
                        log.warn("%s could not be read to its end, cut by a test JVM's kill: the coverage before the cut is kept", file);
                    }
                    loadedExecs.put(file, readExecContents(file));
                }
                if (project.getOutputDirectory().exists()) {
                    toReturn.add(project);
                }
            } else if (args.isFailOnUninstrumentedModule() && expectsCoverage(project)) {
                uninstrumentedModules.add(project.getName());
            }
        }

        if (CollectionUtils.isNotEmpty(uninstrumentedModules)) {
            throw new IOException(String.format(
                    "coverage was required (codiqo.failOnUninstrumentedModule) but no coverage data was produced for module(s) with tests: %s — the JaCoCo agent did not attach or no tests executed",
                    Joiner.on(", ").join(uninstrumentedModules)));
        }

        return toReturn;
    }
    private void verifyCoverageNotStale(Optional<Date> latestSource, File coverage) throws IOException {
        /**
         * Coverage recorded before the module's sources changed describes other code, and no amount of analysis can
         * tell which lines it still applies to, so the run aborts rather than report misattributed coverage.
         */
        FileTime fileTime = Files.readAttributes(coverage.toPath(), BasicFileAttributes.class).lastModifiedTime();
        if (latestSource.isPresent()) {
            Date latestModified = latestSource.get();
            log.log(Level.TRACE,
                    "checking coverage file %s modified time %s against project's latest modified time %s",
                    coverage.getAbsolutePath(),
                    fileTime.toInstant(),
                    latestModified.toInstant());
            if (fileTime.toInstant().isBefore(latestModified.toInstant())) {
                throw new IOException(String.format(
                        "coverage file %s modified time %s is before project's latest modified time %s indicating the coverage data may be stale, please rebuild the project and rerun the tests",
                        coverage.getAbsolutePath(),
                        fileTime.toInstant(),
                        latestModified.toInstant()));
            }
        }
    }
    /**
     * A module whose own tests never ran still has its classes exercised by another module's tests — guava keeps its
     * production code in `guava` and every test in `guava-tests`, so `guava/target/jacoco.exec` is never written and the
     * classes that the commit actually changed would carry no coverage at all. JaCoCo records probes per class, not per
     * module, and every exec file loaded went into one store, so any module's classes can be resolved against it. Admit
     * them, but only once something was loaded: with no exec data at all this would analyze every class and report a
     * confident 0%.
     */
    private void admitCrossModuleCoverage(
            IndexingSummary summary,
            Collection<LoadedExec> loadedExecs,
            List<ProjectSpec> coveredProjects) throws IOException {
        for (ProjectSpec project : summary.getModules().getProjects()) {
            if (coveredProjects.contains(project)) {
                continue;
            }
            if (BooleanUtils.negate(project.getOutputDirectory().exists())) {
                continue;
            }
            /**
             * A module none of whose classes appear in any loaded exec is skipped: a code generator or a fixtures module
             * no test ever touches would otherwise fold into the totals at a confident 0% and dilute the figure for the
             * code actually under test.
             */
            Optional<Date> exercisedAt = newestExecContaining(loadedExecs, compiledClassNames(project.getOutputDirectory()));
            if (exercisedAt.isEmpty()) {
                log.info("skipping coverage for %s: no test anywhere loaded any of its classes", project.getName());
                continue;
            }
            /**
             * The staleness guard the owning-module branch applies to its own exec file, applied here against the
             * newest exec that actually carries this module's classes. The newest exec overall is the wrong
             * comparison: a fresh run of an unrelated module would vouch for probes that were recorded before this
             * module's sources changed, and those probes describe other code.
             */
            Optional<Date> latestModified = summary.getSourceDates().newest(project);
            if (latestModified.isPresent() && exercisedAt.get().toInstant().isBefore(latestModified.get().toInstant())) {
                log.warn("skipping coverage for %s: the newest coverage data covering its classes (%s) predates the module's latest source change (%s)",
                        project.getName(),
                        exercisedAt.get().toInstant(),
                        latestModified.get().toInstant());
                continue;
            }

            log.info("including %s in coverage analysis against another module's execution data", project.getName());
            coveredProjects.add(project);
        }
    }
    /**
     * Each module is analyzed with its own {@link CoverageBuilder}. A single shared builder throws "Can't add different
     * class with same name" when two modules legitimately declare the same fully-qualified class with different bodies
     * (e.g. a mapper class of the same name exists in both a gateway-client module and a worker module). Per-module
     * builders also let each module's source files resolve against that module's own source roots only, avoiding
     * cross-module mis-attribution of duplicate class names.
     */
    private CoverageTotals analyzeModules(
            Collection<ProjectSpec> coveredProjects,
            ExecutionDataStore data,
            Map<File, ISourceFileCoverage> coverages,
            List<IClassCoverage> collisions) throws IOException {
        File workTree = args.getGit().getWorkTree();

        int analyzedClasses = 0;
        int totalLines = 0;
        int coveredLines = 0;

        /**
         * Line totals dedupe by class id and packages by name, because each module has its own builder and identical
         * copies of a class across modules would otherwise be double-counted.
         */
        MutableLongSet countedClassIds = new LongHashSet();
        Set<String> countedPackages = Sets.newHashSet();

        for (ProjectSpec project : coveredProjects) {
            CoverageBuilder coverageBuilder = new CoverageBuilder();
            Analyzer analyzer = new Analyzer(data, coverageBuilder);

            File outputDir = project.getOutputDirectory();
            int count = analyzeClassRoots(analyzer, outputDir);
            analyzedClasses += count;
            log.info("analyzed JaCoCo coverage for %d classes from %s", count, outputDir.getAbsolutePath());

            collisions.addAll(coverageBuilder.getNoMatchClasses());

            IBundleCoverage bundle = coverageBuilder.getBundle(project.getName());

            Set<CoverageSourceFile> excludedSources = Collections.emptySet();
            if (project instanceof JvmProjectSpec jvm) {
                excludedSources = collectSourceCoverage(args, workTree, jvm, bundle, coverages);
            }

            for (IPackageCoverage pkg : bundle.getPackages()) {
                countedPackages.add(pkg.getName());
                for (IClassCoverage cls : pkg.getClasses()) {
                    if (CoverageSourceFile.of(cls).filter(excludedSources::contains).isPresent()) {
                        continue;
                    }
                    if (countedClassIds.add(cls.getId())) {
                        ICounter lines = cls.getLineCounter();
                        totalLines += lines.getTotalCount();
                        coveredLines += lines.getCoveredCount();
                    }
                }
            }
        }

        return new CoverageTotals(analyzedClasses, countedPackages.size(), totalLines, coveredLines);
    }
    /**
     * A collision means the class name is present in the aggregated execution data under a different class id than the
     * compiled target/classes. The cause is a duplicate fully-qualified name on the classpath — the same FQN shipped by
     * more than one artifact (two reactor modules, or a reactor module shadowed by a dependency jar carrying an older
     * copy of the same class) — or another -javaagent transforming the class at load time. Codiqo cannot
     * tell which copy the recorded probes belong to, so the name's coverage is untrustworthy from EVERY copy: every
     * source file carrying a collided name is dropped from coverage entirely (safer than trusting one copy). This never
     * fails the analysis — a classpath collision cannot be fixed by rebuilding, and time-machined historical commits
     * predate any maven-enforcer duplicate-class ban.
     */
    private void reportCollisions(
            List<IClassCoverage> collisions,
            Map<File, ISourceFileCoverage> coverages,
            IndexingSummary summary,
            CommitAnalysis analysis) {
        collisions.forEach(cls -> analysis.excludedCoverageClasses().add(
                new ExcludedCoverageClass(JavaBinaryFormat.getBinaryName(cls.getName()), CoverageExclusionReason.DUPLICATE_FULLY_QUALIFIED_NAME)));

        Set<CoverageSourceFile> collided = collisions.stream()
                .map(CoverageSourceFile::of)
                .flatMap(Optional::stream)
                .collect(Collectors.toSet());
        coverages.values().removeIf(source -> collided.contains(CoverageSourceFile.of(source)));

        Map<String, File> analyzedBySourcePath = ModuleFiles.bySourcePath(analysis.locations(), summary.getModules().getProjects());
        List<File> changed = Lists.newArrayList();
        for (CoverageSourceFile source : collided) {
            Optional.ofNullable(analyzedBySourcePath.get(source.unixPath())).ifPresent(changed::add);
        }

        if (CollectionUtils.isNotEmpty(changed)) {
            log.warn("%d of the commit's changed files have a duplicate fully-qualified name on the classpath — coverage is unavailable for them and excluded (no copy is trusted)", changed.size());
            changed.forEach(file -> log.warn("  - %s", file));
        }

        log.warn("%d classes excluded from coverage — their fully-qualified name resolves to more than one class on the classpath (duplicate FQN) or was transformed at load time, so JaCoCo cannot attribute execution data to a single copy", collisions.size());
        collisions.forEach(cls -> log.warn("  - %s", cls.getName()));
    }
    /**
     * Captures coverage for ALL code blocks in the project, not just the commit-affected ones, so quality gates and
     * reporting can speak for the whole project.
     */
    private void attributeBlockCoverage(IndexingSummary summary, Map<File, ISourceFileCoverage> coverages) {
        int blocksWithCoverage = 0;
        int blocksProcessed = 0;

        for (Entry<File, Collection<CodeBlockInfo>> entry : summary.getBlocks().asMap().entrySet()) {
            if (FilenameUtils.isExtension(entry.getKey().getName(), FileKinds.JAVA.getExtensions())) {
                ISourceFileCoverage source = coverages.get(entry.getKey());
                if (Objects.nonNull(source)) {
                    for (CodeBlockInfo block : entry.getValue()) {
                        if (block instanceof JavaCodeBlockInfo javaBlock) {
                            blocksProcessed++;
                            if (attributeLines(javaBlock, source)) {
                                blocksWithCoverage++;
                            }
                        }
                    }
                }
            }
        }

        log.info("full project coverage: %d/%d code blocks have coverage data", blocksWithCoverage, blocksProcessed);
    }
    private void attributeFileCoverage(CommitAnalysis analysis, Map<File, ISourceFileCoverage> coverages) {
        int matched = 0;
        int unmatched = 0;
        int linesWithCoverage = 0;

        for (FileAnalysis fileAnalysis : analysis) {
            if (fileAnalysis.isExtension(FileKinds.JAVA)) {
                ISourceFileCoverage source = coverages.get(fileAnalysis.getFile());
                if (Objects.nonNull(source)) {
                    matched++;

                    int firstLine = source.getFirstLine();
                    int lastLine = source.getLastLine();
                    if (firstLine > 0) {
                        for (int lineNumber = firstLine; lineNumber <= lastLine; lineNumber++) {
                            ILine line = source.getLine(lineNumber);
                            fileAnalysis.lineCoverage(lineNumber, lineCoverage(line));
                            if (isCovered(line)) {
                                linesWithCoverage++;
                            }
                        }
                    }
                } else {
                    unmatched++;
                }
            }
        }

        log.info("coverage analysis: %d files affected matched, %d unmatched, %d lines with coverage", matched, unmatched, linesWithCoverage);
    }
    @VisibleForTesting
    public static boolean expectsCoverage(ProjectSpec project) throws IOException {
        /**
         * A module expects coverage only when its test run actually happened: compiled main classes and at least one
         * JUnit XML report in a directory the build tool named for it. A pom aggregator, a code-less module, or a module
         * whose only src/test sources are main()-style helpers (dev-server starters, migration generators) with no
         * {@code @Test} methods runs no tests, forks no JVM, and legitimately produces no exec file, so it must not be
         * flagged. Keying on executed reports still catches the real regression: tests ran (reports present) but the
         * agent never attached (no exec file).
         */
        if (project instanceof JvmProjectSpec jvm) {
            File outputDir = jvm.getOutputDirectory();
            if (outputDir.isDirectory() && ModuleFiles.hasClasses(outputDir)) {
                return jvm.getTestReportDirectories().stream().anyMatch(JvmCoverage::containsJunitReports);
            }
        }
        return false;
    }
    /**
     * Resolves each coverage record back to the source file it describes, and reports the ones an exclusion pattern
     * drops. This is the only place the two can be connected: {@code codiqo.excludePaths} names paths in the work
     * tree, while JaCoCo walks compiled output and never sees the index walk the pattern was written against — so
     * without filtering here an excluded tree still lands in the coverage totals.
     */
    @VisibleForTesting
    public static Set<CoverageSourceFile> collectSourceCoverage(
            RunArgs args,
            File workTree,
            JvmProjectSpec jvm,
            IBundleCoverage bundle,
            Map<File, ISourceFileCoverage> coverages) {
        Set<CoverageSourceFile> toReturn = Sets.newHashSet();
        for (File sourceRoot : jvm.getCompileSourceRoots()) {
            Path normalized = sourceRoot.toPath().normalize().toAbsolutePath();
            for (IPackageCoverage pkg : bundle.getPackages()) {
                for (ISourceFileCoverage source : pkg.getSourceFiles()) {
                    CoverageSourceFile id = CoverageSourceFile.of(source);
                    File resolved = normalized.resolve(id.relativePath()).normalize().toFile();
                    if (resolved.exists()) {
                        if (args.isExcludedPath(workTree, resolved)) {
                            toReturn.add(id);
                        } else {
                            coverages.put(resolved, source);
                        }
                    }
                }
            }
        }
        return toReturn;
    }
    /**
     * The VM names of every class compiled into this module's output, in the form JaCoCo records execution data under.
     * A compiled directory is not evidence that anything ran against it — matching these against an exec file's
     * contents is.
     */
    @VisibleForTesting
    public static Set<String> compiledClassNames(File outputDir) throws IOException {
        Path root = outputDir.toPath();
        try (Stream<Path> compiled = Files.walk(root)) {
            return compiled.filter(path -> JavaLanguageSpec.CLASS_EXTENSION.equals(FilenameUtils.getExtension(path.toString())))
                    .map(path -> FilenameUtils.separatorsToUnix(FilenameUtils.removeExtension(root.relativize(path).toString())))
                    .collect(Collectors.toSet());
        }
    }
    /**
     * When the module's classes were last exercised: the modification time of the newest exec file that holds a record
     * for any of them. Empty when no loaded exec mentions the module at all, which is how a module no test ever touched
     * is told apart from one whose coverage is merely old.
     */
    @VisibleForTesting
    public static Optional<Date> newestExecContaining(Collection<LoadedExec> loadedExecs, Set<String> compiledClassNames) {
        return loadedExecs.stream()
                .filter(exec -> CollectionUtils.containsAny(exec.getClassNames(), compiledClassNames))
                .map(exec -> exec.getFile().lastModified())
                .max(Long::compare)
                .map(Date::new);
    }
    /**
     * Analyzes a module's compiled output, skipping {@code META-INF}. A multi-release build puts a second copy of a
     * class under {@code META-INF/versions/<n>/}, and JaCoCo's directory walk reads both as one fully-qualified name
     * with two different bodies — which aborts the whole coverage capture, not just that class. Only the base copy is
     * analyzed; where the tests actually loaded a versioned copy its probes no longer match, and the existing
     * duplicate-name handling drops that name from coverage rather than trusting the wrong body.
     */
    @VisibleForTesting
    public static int analyzeClassRoots(Analyzer analyzer, File outputDir) throws IOException {
        File[] roots = outputDir.listFiles(child -> BooleanUtils.negate(META_INF_DIR.equals(child.getName())));
        /**
         * null means listFiles itself failed, so fall back to the plain walk. An empty array is a different answer:
         * the output holds nothing but META-INF, and walking it would feed JaCoCo the versioned copies.
         */
        if (Objects.isNull(roots)) {
            return analyzer.analyzeAll(outputDir);
        }
        if (ArrayUtils.isEmpty(roots)) {
            return 0;
        }

        int toReturn = 0;
        for (File root : roots) {
            toReturn += analyzer.analyzeAll(root);
        }
        return toReturn;
    }
    /**
     * Read once per exec file so membership stays attributable to the file it came from. The shared store the analysis
     * runs against is a merge of all of them and cannot answer which file a class name arrived in.
     */
    private static LoadedExec readExecContents(File file) throws IOException {
        ExecFileLoader toRead = new ExecFileLoader();
        JacocoExecFiles.load(toRead, file);
        return new LoadedExec(file, executionDataClassNames(toRead));
    }
    private static boolean attributeLines(JavaCodeBlockInfo javaBlock, ISourceFileCoverage source) {
        SourceLocation location = javaBlock.getLocation();

        boolean toReturn = false;
        for (int lineNumber = location.getStartLine(); lineNumber <= location.getEndLine(); lineNumber++) {
            ILine line = source.getLine(lineNumber);
            javaBlock.lineCoverage(lineNumber, lineCoverage(line));
            if (isCovered(line)) {
                toReturn = true;
            }
        }
        return toReturn;
    }
    /**
     * {@link ICounter#PARTLY_COVERED} is {@code NOT_COVERED | FULLY_COVERED}, so the FULLY_COVERED bit is set for both
     * the fully and the partly covered statuses — one bit test is the whole predicate.
     */
    private static boolean isCovered(ILine line) {
        return (line.getStatus() & ICounter.FULLY_COVERED) != 0;
    }
    /** a JaCoCo line as the analysis's own line coverage, any status JaCoCo does not name read as an empty line */
    private static LineCoverage lineCoverage(ILine line) {
        LineCoverage.Status status = switch (line.getStatus()) {
            case ICounter.NOT_COVERED -> LineCoverage.Status.MISSED;
            case ICounter.PARTLY_COVERED -> LineCoverage.Status.PARTIAL;
            case ICounter.FULLY_COVERED -> LineCoverage.Status.COVERED;
            default -> LineCoverage.Status.EMPTY;
        };
        return LINES.intern(new LineCoverage(status, line.getInstructionCounter().getCoveredCount(), line.getBranchCounter().getCoveredCount(), line.getBranchCounter().getMissedCount()));
    }
    private static boolean containsJunitReports(File dir) {
        return dir.isDirectory() && CollectionUtils.isNotEmpty(FileUtils.listFiles(dir, JUNIT_REPORT_FILTER, null));
    }
    /** Every class name the instrumented JVM loaded, hit or not — the record exists as soon as the class is loaded. */
    private static Set<String> executionDataClassNames(ExecFileLoader loader) {
        return loader.getExecutionDataStore().getContents().stream()
                .map(ExecutionData::getName)
                .collect(Collectors.toSet());
    }

    @VisibleForTesting
    public static final class LoadedExec extends ImmutablePair<File, Set<String>> {
        public LoadedExec(File file, Set<String> classNames) {
            super(file, classNames);
        }
        public File getFile() {
            return getLeft();
        }
        public Set<String> getClassNames() {
            return getRight();
        }
    }

    @Value
    private static class CoverageTotals {
        int classes;
        int packages;
        int lines;
        int coveredLines;
    }
}
