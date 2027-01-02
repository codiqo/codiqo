package io.codiqo.core;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.function.FailableFunction;
import org.apache.commons.lang3.time.StopWatch;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.Repository;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Sets;

import io.codiqo.api.BuildTool;
import io.codiqo.api.IndexingSummary;
import io.codiqo.api.IndexingSummary.IndexingSummaryBuilder;
import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.LanguageSpec;
import io.codiqo.api.LanguageSupport;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.api.SourceDates;
import io.codiqo.api.SourceLanguage;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.DeclaredType;
import io.codiqo.api.code.ParsedSources;
import io.codiqo.api.code.PreviousRevision;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.code.TypeReference;
import io.codiqo.api.cpd.DuplicationMatch;
import io.codiqo.api.cpd.PMDCopyPasteDetectionSummary;
import io.codiqo.api.cpd.PmdDuplicationMark;
import io.codiqo.api.cpd.PmdDuplicationMatch;
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.ReviewLanguage;
import io.codiqo.core.diff.GitDiffHunk;
import io.codiqo.core.diff.GitFileAnalysis;
import io.codiqo.core.java.JavaLanguageSupport;
import io.codiqo.core.typescript.TypeScriptLanguageSupport;
import io.codiqo.util.Fetch;
import io.codiqo.util.JGit;
import io.codiqo.util.MemoryReport;
import io.codiqo.util.ProgressStage;
import lombok.RequiredArgsConstructor;
import net.sourceforge.pmd.cpd.CPDConfiguration;
import net.sourceforge.pmd.cpd.CpdAnalysis;
import net.sourceforge.pmd.cpd.Mark;
import net.sourceforge.pmd.cpd.Match;
import net.sourceforge.pmd.internal.util.IOUtil;
import net.sourceforge.pmd.lang.Language;
import net.sourceforge.pmd.lang.LanguageProcessorRegistry.LanguageTerminationException;
import net.sourceforge.pmd.lang.LanguageRegistry;
import net.sourceforge.pmd.lang.document.FileId;

public class DefaultLanguageProcessors implements LanguageProcessors {
    private static final Set<DiffEntry.ChangeType> MODIFIED_IN_PLACE = EnumSet.of(DiffEntry.ChangeType.MODIFY, DiffEntry.ChangeType.RENAME);
    private static final int ORPHAN_SAMPLE_SIZE = 20;
    /** every language codiqo analyses, each registered once: the registry, the commit exclusions, the review and the runtime check read it */
    private static final List<LanguageSupport> LANGUAGES = List.of(new JavaLanguageSupport(), new TypeScriptLanguageSupport());

    private final Log log;
    private final RunArgs args;
    /** each language's analysis, with the language as its registration declares it: the one source of its extensions and wire value */
    private final Map<LanguageSpec, SourceLanguage> processors = Maps.newLinkedHashMap();
    private final Set<String> extensions = Sets.newHashSet();

    public DefaultLanguageProcessors(LogFactory logFactory, RunArgs args, Fetch fetch) {
        this(logFactory, args, fetch, languages(args));
    }
    @VisibleForTesting
    public DefaultLanguageProcessors(LogFactory logFactory, RunArgs args, Fetch fetch, List<LanguageSupport> languages) {
        this.log = logFactory.getLogger(getClass());
        this.args = Objects.requireNonNull(args);
        for (LanguageSupport language : languages) {
            processors.put(language.analysis(logFactory, args, fetch), language.language());
        }

        processors.values().forEach(language -> extensions.addAll(language.getExtensions()));
    }
    @Override
    public void collectAndCapture(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        measure("cpd", this::captureCopyPaste, summary, analysis);
        measure("coverage", this::captureCoverage, summary, analysis);
        measure("diagnostics", this::captureViolations, summary, analysis);
        measure("incoming calls", this::captureIncomingCalls, summary, analysis);
        measure("complexity", this::captureComplexity, summary, analysis);
    }
    @Override
    public Collection<String> extensions() {
        return extensions;
    }
    @Override
    public Optional<CodeNavigation> navigation() {
        Map<String, CodeNavigation> byExtension = Maps.newHashMap();
        processors.forEach((spec, language) -> spec.navigation().ifPresent(found -> language.getExtensions().forEach(extension -> byExtension.put(extension, found))));
        if (byExtension.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new NavigationByExtension(byExtension));
    }
    @Override
    public Iterator<LanguageSpec> iterator() {
        return processors.keySet().iterator();
    }
    @Override
    public void importWorkTree() {
        try (ProgressStage stage = ProgressStage.start(args, "language server")) {
            processors.keySet().forEach(LanguageSpec::importWorkTree);
            stage.succeeded();
        }
    }
    @Override
    public void load(ModuleSet modules) {
        try (ProgressStage stage = ProgressStage.start(args, "language server")) {
            processors.keySet().forEach(language -> language.load(modules));
            stage.succeeded();
        }
    }
    @Override
    public IndexingSummary index(ModuleSet modules, CommitAnalysis analysis) throws IOException {
        try (ProgressStage stage = ProgressStage.start(args, "index")) {
            IndexingSummary toReturn = indexFiles(modules, analysis);
            stage.succeeded();
            return toReturn;
        }
    }
    private IndexingSummary indexFiles(ModuleSet modules, CommitAnalysis analysis) throws IOException {
        IndexingSummaryBuilder toReturn = IndexingSummary.builder();

        /**
         * LinkedHashSet-backed values preserve deterministic parse-order iteration of a file's blocks.
         * CodeBlockInfo.hashCode() is the PMD AST node identity hashCode (varies per JVM run), so a plain
         * HashSet would make downstream code-unit ordering — and thus the dumped YAML — non-reproducible.
         */
        Multimap<File, CodeBlockInfo> blocks = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        Set<File> parsedFiles = ConcurrentHashMap.newKeySet();
        Queue<DeclaredType> types = new ConcurrentLinkedQueue<>();
        Queue<TypeReference> references = new ConcurrentLinkedQueue<>();
        List<Path> totalFiles = Lists.newArrayList();
        List<Path> ignoredFiles = Lists.newArrayList();
        List<Path> excludedFiles = Lists.newArrayList();
        List<Path> excludedTrees = Lists.newArrayList();
        List<Path> skippedFiles = Lists.newArrayList();
        List<Path> unreadableFiles = Lists.newArrayList();
        AtomicInteger skippedTrivial = new AtomicInteger();
        AtomicInteger totalSymbols = new AtomicInteger();

        File projectRoot = args.getGit().getWorkTree();
        try (Repository repo = JGit.openRepository(projectRoot)) {
            toReturn.projectRoot(projectRoot);

            Set<Path> indexed = Sets.newLinkedHashSet();
            DirCache dirCache = repo.readDirCache();
            int entryCount = dirCache.getEntryCount();
            for (int i = 0; i < entryCount; i++) {
                indexed.add(projectRoot.toPath().normalize().resolve(dirCache.getEntry(i).getPathString()));
            }

            if (args.isIncludeUntracked()) {
                try (Git git = Git.wrap(repo)) {
                    for (String untracked : git.status().call().getUntracked()) {
                        indexed.add(projectRoot.toPath().normalize().resolve(untracked));
                    }
                } catch (GitAPIException err) {
                    ExceptionUtils.wrapAndThrow(err);
                }
            }

            SourceDates sourceDates = new SourceDates();
            StopWatch stopWatch = StopWatch.createStarted();
            Files.walkFileTree(projectRoot.toPath(), new SimpleFileVisitor<>() {
                /**
                 * an unreadable path that could not have been indexed anyway is recorded and skipped, but a tracked
                 * file of a registered language is load-bearing: skipping it would submit the commit as a complete
                 * analysis with its code units, coverage and callers missing.
                 */
                @Override
                public FileVisitResult visitFileFailed(Path path, IOException err) throws IOException {
                    if (coversIndexedSource(path)) {
                        throw new IOException(String.format(
                                "could not read %s during indexing — it carries tracked source, and scoring this"
                                        + " commit would silently omit its code units, coverage and callers",
                                path), err);
                    }
                    log.warn("could not read %s while indexing, skipping it: %s", path, err.getMessage());
                    unreadableFiles.add(path);
                    return FileVisitResult.CONTINUE;
                }
                /**
                 * decided from the path and the git index alone, because a failed visit has no attributes to read.
                 * The subtree is tested because walkFileTree reports an unopenable directory stream against the
                 * DIRECTORY, which can hide any number of tracked sources.
                 */
                private boolean coversIndexedSource(Path path) {
                    return indexed.stream()
                            .filter(candidate -> BooleanUtils.or(new boolean[] {
                                    candidate.equals(path),
                                    candidate.startsWith(path) }))
                            .filter(candidate -> FilenameUtils.isExtension(candidate.getFileName().toString(), extensions))
                            .anyMatch(not(this::isExcludedTree));
                }
                /**
                 * the walk prunes an excluded directory in preVisitDirectory, so it never reaches the files below
                 * it — a candidate only counts as indexable when neither it nor any directory above it up to the
                 * project root is excluded. Testing the candidate alone is not enough: an exclusion pattern that
                 * names a directory does not match the paths under it.
                 */
                private boolean isExcludedTree(Path candidate) {
                    Path root = projectRoot.toPath().normalize();
                    for (Path current = candidate; Objects.nonNull(current) && current.startsWith(root); current = current.getParent()) {
                        if (isExcluded(current)) {
                            return true;
                        }
                    }
                    return false;
                }
                /**
                 * a module dropped by codiqo.excludeProjects is excluded from the indexed file set too, not merely
                 * from the project list. CPD and the symbol index read this walk rather than the project list, so
                 * leaving the tree in would keep feeding them the very sources the exclusion was asked for.
                 */
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (isExcluded(dir)) {
                        excludedTrees.add(dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
                    if (isExcluded(path)) {
                        ignoredFiles.add(path);
                        excludedFiles.add(path);
                        return FileVisitResult.CONTINUE;
                    }
                    if (indexed.contains(path)) {
                        File file = path.toFile();
                        if (FilenameUtils.isExtension(file.getName(), extensions)) {
                            modules.owner(file).ifPresent(prj -> {
                                FileTime fileTime = attrs.lastModifiedTime();
                                if (Objects.nonNull(fileTime)) {
                                    sourceDates.add(prj, prj.isTestResource(file), Date.from(fileTime.toInstant()));
                                }
                            });
                            totalFiles.add(path);
                        } else {
                            skippedFiles.add(path);
                        }
                    } else {
                        ignoredFiles.add(path);
                    }
                    return FileVisitResult.CONTINUE;
                }
                private boolean isExcluded(Path path) {
                    File file = path.toFile();
                    return BooleanUtils.or(new boolean[] {
                            modules.isExcluded(file),
                            args.isExcludedPath(projectRoot, file)
                    });
                }
            });

            Map<ProjectSpec, List<File>> filesByOwner = Maps.newLinkedHashMap();
            List<File> orphans = Lists.newArrayList();
            for (Path path : totalFiles) {
                File file = path.toFile();
                Optional<ProjectSpec> opt = modules.owner(file);
                if (opt.isPresent()) {
                    filesByOwner.computeIfAbsent(opt.get(), _ -> Lists.newArrayList()).add(file);
                } else {
                    orphans.add(file);
                }
            }

            filesByOwner.entrySet().parallelStream().forEach(group -> processors.forEach((processor, language) -> {
                List<File> matching = group.getValue().stream()
                        .filter(file -> FilenameUtils.isExtension(file.getName(), language.getExtensions()))
                        .toList();
                if (CollectionUtils.isNotEmpty(matching)) {
                    try {
                        ParsedSources parsed = processor.parse(group.getKey(), matching);
                        parsedFiles.addAll(parsed.getParsedFiles());
                        types.addAll(parsed.getTypes());
                        references.addAll(parsed.getReferences());
                        parsed.getBlocks().forEach(block -> {
                            synchronized (blocks) {
                                blocks.put(block.getFile(), block);
                            }

                            if (block.isTrivial()) {
                                skippedTrivial.incrementAndGet();
                            } else {
                                totalSymbols.incrementAndGet();
                            }
                        });
                    } catch (IOException err) {
                        ExceptionUtils.wrapAndThrow(err);
                    }
                }
            }));
            if (CollectionUtils.isNotEmpty(orphans)) {
                /**
                 * Logged as an error, not a warning: an orphan means module ownership is broken, and those files then
                 * drop out of every per-module metric without any other signal.
                 */
                log.error("could not determine owner for %d orphan files, first %d: %s",
                        orphans.size(),
                        Math.min(orphans.size(), ORPHAN_SAMPLE_SIZE),
                        orphans.subList(0, Math.min(orphans.size(), ORPHAN_SAMPLE_SIZE)));
            }
            if (CollectionUtils.isNotEmpty(unreadableFiles)) {
                log.error("%d file(s) could not be read during the index walk and contribute no symbols: %s",
                        unreadableFiles.size(),
                        unreadableFiles.subList(0, Math.min(unreadableFiles.size(), ORPHAN_SAMPLE_SIZE)));
            }

            stopWatch.stop();

            /**
             * a pruned subtree never reaches visitFile, so the exclusion options have no signal in the counts above —
             * "ignored" also carries every path that is simply untracked, which dwarfs them. report what the patterns
             * actually dropped, and name the trees: that is the one figure worth checking a new pattern against.
             */
            if (BooleanUtils.or(new boolean[] {CollectionUtils.isNotEmpty(excludedFiles), CollectionUtils.isNotEmpty(excludedTrees) })) {
                log.info("exclusion patterns dropped %d files and %d whole trees from the index walk: %s", excludedFiles.size(), excludedTrees.size(), excludedTrees);
            }

            log.info("indexed %d symbols from %d files (skipped: %d, ignored: %d, trivial: %d) in %s",
                    totalSymbols.get(),
                    totalFiles.size(),
                    skippedFiles.size(),
                    ignoredFiles.size(),
                    skippedTrivial.get(),
                    stopWatch.toString());

            return toReturn
                    .modules(modules)
                    .blocks(blocks)
                    .parsedFiles(Set.copyOf(parsedFiles))
                    .types(Lists.newArrayList(types))
                    .references(Lists.newArrayList(references))
                    .sourceDates(sourceDates)
                    .totalFiles(totalFiles)
                    .skippedFiles(skippedFiles)
                    .ignoredFiles(ignoredFiles)
                    .skippedTrivial(skippedTrivial.get())
                    .totalNonTrivial(totalSymbols.get())
                    .took(stopWatch)
                    .build();
        }
    }
    @Override
    public void identifyAffectedSymbols(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        try (ProgressStage stage = ProgressStage.start(args, "affected symbols")) {
            identifySymbols(summary, analysis);
            stage.succeeded();
        }
    }
    private void identifySymbols(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        AtomicInteger identified = new AtomicInteger();
        int removed = 0;

        for (Entry<LanguageSpec, SourceLanguage> registered : processors.entrySet()) {
            LanguageSpec processor = registered.getKey();
            Map<ProjectSpec, Map<GitFileAnalysis, Set<Integer>>> removalCandidates = Maps.newLinkedHashMap();

            for (FileAnalysis it : analysis) {
                if (it.isExtension(registered.getValue())) {
                    if (it instanceof GitFileAnalysis gitAnalysis) {
                        gitAnalysis.setLanguage(registered.getValue());

                        Set<Integer> lines = Sets.newHashSet();
                        if (Objects.nonNull(gitAnalysis.getStructuredDiff())) {
                            for (GitDiffHunk hunk : gitAnalysis.getStructuredDiff().getHunks()) {
                                for (int line = hunk.getNewStartLine(); line < hunk.getNewEndLine(); line++) {
                                    lines.add(line + SourceLocation.GIT_OFFSET);
                                }
                            }
                        }

                        if (CollectionUtils.isNotEmpty(lines)) {
                            Collection<CodeBlockInfo> fileBlocks = summary.getBlocks().get(gitAnalysis.getFile());
                            for (CodeBlockInfo block : fileBlocks) {
                                int startLine = block.getLocation().getStartLine();
                                int endLine = block.getLocation().getEndLine();
                                boolean isAffected = lines.stream().anyMatch(line -> line >= startLine && line <= endLine);
                                if (isAffected) {
                                    gitAnalysis.getPotentiallyAffectedSymbols().add(processor.symbol(block));
                                    identified.incrementAndGet();
                                }
                            }
                        }

                        /**
                         * Only parsed files become removal candidates. A file PMD could not parse has no blocks
                         * either, which is no proof that its methods are gone; treating it as parsed would report its
                         * removed lines against methods that may still exist.
                         */
                        if (summary.getParsedFiles().contains(gitAnalysis.getFile())) {
                            Set<Integer> removedLines = removedLines(gitAnalysis);
                            if (CollectionUtils.isNotEmpty(removedLines)) {
                                removalCandidates.computeIfAbsent(gitAnalysis.project().orElseThrow(), _ -> Maps.newLinkedHashMap()).put(gitAnalysis, removedLines);
                            }
                        }
                    }
                }
            }

            for (Entry<ProjectSpec, Map<GitFileAnalysis, Set<Integer>>> group : removalCandidates.entrySet()) {
                removed += identifyRemoved(processor, group.getKey(), group.getValue());
            }
        }

        log.info("identified %d potentially affected symbols and %d removed code units", identified.get(), removed);
    }
    /**
     * Runs one capture stage and reports what it cost. Peak heap rather than a before/after difference, because a
     * stage that allocates its way to the heap ceiling and then releases everything shows up as free in a
     * difference — CPD on a reactor holding two copies of the same tree is exactly that shape.
     */
    private void measure(String stage, CaptureStage capture, IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        long entryHeap = MemoryReport.heapUsed();
        MemoryReport.resetHeapPeak();
        StopWatch stopWatch = StopWatch.createStarted();
        ProgressStage progress = ProgressStage.start(args, stage);

        try {
            capture.run(summary, analysis);
            progress.succeeded();
        } finally {
            /**
             * reported in a finally block because the stage that runs out of heap is the one worth measuring, and
             * a report emitted only on success says nothing about it. retained size is skipped on the failure path:
             * walking an object graph needs the head room the stage has just exhausted.
             */
            stopWatch.stop();
            long peak = MemoryReport.peakHeapUsed();
            log.info("memory (%s) peak-heap=%s/%s (+%s over stage entry) in %s",
                    stage,
                    MemoryReport.human(peak),
                    MemoryReport.human(Runtime.getRuntime().maxMemory()),
                    MemoryReport.human(Math.max(0, peak - entryHeap)),
                    stopWatch);
            progress.detail("peak heap " + MemoryReport.human(peak) + "/" + MemoryReport.human(Runtime.getRuntime().maxMemory()));
            progress.close();
        }

        MemoryReport.retained(summary, analysis).ifPresent(size -> log.info("memory (%s) retained(index+analysis)=%s", stage, size));
    }
    @Override
    public void captureCopyPaste(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        if (BooleanUtils.negate(args.isIgnoreCpd())) {
            for (LanguageSpec processor : processors.keySet()) {
                if (processor.supportsCpd()) {
                    List<Path> files = summary.getTotalFiles().stream()
                            .filter(path -> FilenameUtils.isExtension(path.toFile().getName(), processor.lang().getExtensions()))
                            .toList();
                    if (CollectionUtils.isNotEmpty(files)) {
                        Optional<List<Path>> scope = processor.copyPasteScope(files, analysis);
                        tokenizeAndCollect(processor, scope.orElse(files), scope.isEmpty(), summary, analysis);
                    }
                }
            }
        }
    }
    @VisibleForTesting
    public void tokenizeAndCollect(LanguageSpec processor, List<Path> files, boolean wholeProject, IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        Set<DuplicationMatch> matches = Sets.newLinkedHashSet();
        Map<FileId, File> filesById = Maps.newHashMap();
        boolean anyFileAdded = false;

        CPDConfiguration cfg = cpdConfiguration(processor.lang(), args);
        cfg.setReporter(log);

        try (CpdAnalysis cpd = CpdAnalysis.create(cfg)) {
            for (Path path : files) {
                anyFileAdded |= cpd.files().addFile(path);
            }

            if (anyFileAdded) {
                cpd.performAnalysis(report -> {
                    cloneClasses(report.getMatches()).forEach((match, marks) -> {
                        matches.add(PmdDuplicationMatch.builder()
                                .tokenCount(match.getTokenCount())
                                .lineCount(match.getLineCount())
                                .marks(marks.stream().map(mark -> PmdDuplicationMark.builder()
                                        .mark(mark)
                                        .file(filesById.computeIfAbsent(mark.getLocation().getFileId(), id -> Paths.get(id.getAbsolutePath()).toFile()))
                                        .sourceCodeSlice(report.getSourceCodeSlice(mark).toString())
                                        .location(SourceLocation.builder()
                                                .startLine(mark.getLocation().getStartLine())
                                                .endLine(mark.getLocation().getEndLine())
                                                .startColumn(mark.getLocation().getStartColumn())
                                                .endColumn(mark.getLocation().getEndColumn())
                                                .build())
                                        .build()).collect(Collectors.toUnmodifiableList()))
                                .build());
                    });

                    /**
                     * The files read are the denominator of the project's duplication percentage. A run over the files
                     * that share code with the commit names none, which leaves the percentage unknown: stated over that
                     * selection it would describe the most duplicated part of the project as the whole of it.
                     */
                    PMDCopyPasteDetectionSummary toAccept = new PMDCopyPasteDetectionSummary(
                            report.getNumberOfTokensPerFile()
                                    .entrySet()
                                    .stream()
                                    .filter(_ -> wholeProject)
                                    .collect(Collectors.toMap(it -> Paths.get(it.getKey().getAbsolutePath()).toFile(), it -> it.getValue())),
                            matches,
                            summary,
                            analysis,
                            args.isHotspotsCommit());
                    /**
                     * registered last, after everything that could still throw: a failure here falls into the batched
                     * retry, and a summary already published would be counted again by its own batches
                     */
                    toAccept.copyPasteFrom().forEach((block, sources) -> log.info("CPD from existing code: %s copied from %s", block, sources));
                    toAccept.copyPasteNew().forEach(group -> log.info("CPD within same commit: %s", group));
                    analysis.cpd().add(toAccept);
                });
            }
        }
    }
    @Override
    public void captureViolations(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        if (BooleanUtils.negate(args.isIgnoreDiagnostics())) {
            UnitAttribution attribution = new UnitAttribution(log, summary, analysis);
            for (Entry<LanguageSpec, SourceLanguage> processor : processors.entrySet()) {
                attribution.attachFindings(processor.getValue(), processor.getKey().findings(summary));
            }
        }
    }
    @Override
    public void captureIncomingCalls(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        for (LanguageSpec processor : processors.keySet()) {
            processor.captureIncomingCalls(summary, analysis);
        }
    }
    @Override
    public void captureCoverage(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        if (BooleanUtils.negate(args.isIgnoreCoverage())) {
            UnitAttribution attribution = new UnitAttribution(log, summary, analysis);
            for (Entry<LanguageSpec, SourceLanguage> processor : processors.entrySet()) {
                attribution.attachCoverage(processor.getValue(), processor.getKey().coverage(summary, analysis.locations()));
            }

            for (FileAnalysis fileAnalysis : analysis) {
                for (AffectedSymbolInfo symbol : fileAnalysis.getPotentiallyAffectedSymbols()) {
                    symbol.block().ifPresent(block -> {
                        if (fileAnalysis.isTestFile()) {
                            log.info("ignoring coverage of test method %s from %s", block, fileAnalysis.getFile());
                        } else {
                            log.info("capturing coverage of %s : %s", block, block.coverage());
                        }
                    });
                }
            }
        }
    }
    @Override
    public void captureComplexity(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        if (BooleanUtils.negate(args.isIgnoreComplexity())) {
            for (FileAnalysis fileAnalysis : analysis) {
                for (AffectedSymbolInfo symbol : fileAnalysis.getPotentiallyAffectedSymbols()) {
                    symbol.block().ifPresent(block -> log.info("capturing complexity of %s : %s", block, block.metrics()));
                }
            }
        }
    }
    @Override
    public void close() throws IOException {
        Exception err = IOUtil.closeAll(processors.keySet());
        if (Objects.nonNull(err)) {
            throw new LanguageTerminationException(err);
        }
    }
    /**
     * the extensions of the languages a registry loads, known before one is built: a commit that changes none of them
     * (and no supported config file) is excluded before its build, and neither the build nor the local review runs for it
     */
    public static Set<String> supportedExtensions(RunArgs args) {
        return languages(args).stream().flatMap(language -> language.language().getExtensions().stream()).collect(Collectors.toCollection(Sets::newHashSet));
    }
    /** the registered languages, as each declares itself: its wire value and the extensions written in it */
    @VisibleForTesting
    public static List<SourceLanguage> supportedLanguages() {
        return LANGUAGES.stream().map(LanguageSupport::language).toList();
    }
    /** what the local review needs to know about each registered language, known before a registry is built */
    public static List<ReviewLanguage> reviewLanguages(RunArgs args) {
        return languages(args).stream().map(LanguageSupport::review).toList();
    }
    /**
     * Fails when this machine cannot run what a registered language's full analysis starts
     * ({@link LanguageSupport#requireRuntime}). Both plugins call it before the commit is built and before a failed run
     * can halt the project: Maven before it records the commit as one that may halt, Gradle when its task graph is
     * ready, in the daemon, while only the analysis worker halts. What the machine lacks is the machine's to fix, so a
     * refusal here fails the run and halts nothing.
     */
    public static void requireRuntime(RunArgs args) throws IOException {
        for (LanguageSupport language : languages(args)) {
            language.requireRuntime(args);
        }
    }
    /**
     * Downloads what every registered language's full analysis starts ({@link LanguageSupport#downloadRuntime}).
     * CommitRun calls it through its LanguageStarter before the local review starts, so a download that fails is never
     * paid for with a review.
     */
    public static void downloadRuntime(LogFactory logFactory, RunArgs args, Fetch fetch) throws IOException {
        downloadRuntime(logFactory, args, fetch, languages(args));
    }
    @VisibleForTesting
    public static void downloadRuntime(LogFactory logFactory, RunArgs args, Fetch fetch, List<LanguageSupport> languages) throws IOException {
        for (LanguageSupport language : languages) {
            language.downloadRuntime(logFactory, args, fetch);
        }
    }
    /** the languages of the run's build tool; a run that names none is a JVM build's, the only kind that leaves it out */
    private static List<LanguageSupport> languages(RunArgs args) {
        BuildTool buildTool = Optional.ofNullable(args.getBuildTool()).orElse(BuildTool.MAVEN);
        return LANGUAGES.stream().filter(language -> language.buildTools().contains(buildTool)).toList();
    }
    private static int identifyRemoved(LanguageSpec processor, ProjectSpec owner, Map<GitFileAnalysis, Set<Integer>> removedLinesByFile) throws IOException {
        List<PreviousRevision> revisions = removedLinesByFile.keySet().stream()
                .map(gitAnalysis -> new PreviousRevision(gitAnalysis.getFile(), gitAnalysis.getOldPath(), gitAnalysis.getContentBefore()))
                .toList();
        Multimap<File, CodeBlockInfo> before = processor.parseRemoved(owner, revisions);

        int toReturn = 0;
        for (Entry<GitFileAnalysis, Set<Integer>> entry : removedLinesByFile.entrySet()) {
            for (CodeBlockInfo block : before.get(entry.getKey().getFile())) {
                int startLine = block.getLocation().getStartLine();
                int endLine = block.getLocation().getEndLine();
                if (entry.getValue().stream().anyMatch(line -> line >= startLine && line <= endLine)) {
                    entry.getKey().removedSymbol(processor.symbol(block));
                    toReturn++;
                }
            }
        }
        return toReturn;
    }
    private static Set<Integer> removedLines(GitFileAnalysis gitAnalysis) {
        Set<Integer> toReturn = Sets.newHashSet();
        if (BooleanUtils.and(new boolean[] {
                MODIFIED_IN_PLACE.contains(gitAnalysis.getChangeType()),
                Objects.nonNull(gitAnalysis.getContentBefore()),
                Objects.nonNull(gitAnalysis.getStructuredDiff()) })) {
            for (GitDiffHunk hunk : gitAnalysis.getStructuredDiff().getHunks()) {
                for (int line = hunk.getOldStartLine(); line < hunk.getOldEndLine(); line++) {
                    toReturn.add(line + SourceLocation.GIT_OFFSET);
                }
            }
        }
        return toReturn;
    }
    /**
     * The index a build-failed commit is scored from: a pure source (PMD) pass with no {@code load()}, so the JDT
     * language server is never started for a commit whose build produced no classes. Shared by both plugins so a
     * copy cannot quietly reintroduce the {@code load()} this path exists to avoid.
     *
     * <p>The reader runs before the processors close, because the index's blocks resolve types lazily against the
     * processors' loaders; reading the index after the try block would resolve against closed loaders.
     */
    public static <T> T sourceOnlyIndex(RunArgs args, ModuleSet modules, CommitAnalysis analysis, LogFactory logFactory, FailableFunction<IndexingSummary, T, Exception> reader) throws Exception {
        try (Fetch fetch = new Fetch(args); LanguageProcessors registry = new DefaultLanguageProcessors(logFactory, args, fetch)) {
            IndexingSummary index = registry.index(modules, analysis);
            registry.identifyAffectedSymbols(index, analysis);
            return reader.apply(index);
        }
    }
    @VisibleForTesting
    public static CPDConfiguration cpdConfiguration(Language language, RunArgs args) {
        CPDConfiguration toReturn = new CPDConfiguration(LanguageRegistry.singleton(language));
        toReturn.setDefaultLanguageVersion(language.getDefaultVersion());
        toReturn.setFailOnViolation(false);
        toReturn.setFailOnError(true);
        toReturn.setIgnoreLiterals(true);
        toReturn.setIgnoreIdentifiers(args.isCpdIgnoreIdentifiers());
        toReturn.setMinimumTileSize(args.getCpdMinimumTileSize());
        toReturn.setSourceEncoding(StandardCharsets.UTF_8);
        return toReturn;
    }
    /**
     * PMD splits a clone with three or more copies into pairwise matches ([A,C] and [B,C] rather than [A,B,C]). Two
     * matches of one length that share a start token hold the same tokens and are one clone class; each class is keyed
     * by the first match reported for it, so one copied region is counted once.
     *
     * <p>Marks are compared by position, which only {@link Mark#compareTo} does: {@code Mark.equals} compares token
     * content, so every copy of a clone is equal to every other.
     */
    @VisibleForTesting
    public static Map<Match, Set<Mark>> cloneClasses(List<Match> matches) {
        Map<Integer, Map<Mark, Set<Mark>>> classOf = Maps.newHashMap();
        for (Match match : matches) {
            Map<Mark, Set<Mark>> sameLength = classOf.computeIfAbsent(match.getTokenCount(), _ -> Maps.newTreeMap());
            Set<Mark> merged = Sets.newTreeSet(match.getMarkSet());
            for (Mark mark : match.getMarkSet()) {
                Optional.ofNullable(sameLength.get(mark)).ifPresent(merged::addAll);
            }
            merged.forEach(mark -> sameLength.put(mark, merged));
        }

        Map<Match, Set<Mark>> toReturn = Maps.newLinkedHashMap();
        Set<Set<Mark>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Match match : matches) {
            Set<Mark> merged = classOf.get(match.getTokenCount()).get(match.getFirstMark());
            if (seen.add(merged)) {
                toReturn.put(match, merged);
            }
        }
        return toReturn;
    }
    @FunctionalInterface
    private interface CaptureStage {
        void run(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
    }
    /** the navigation of the language a file's extension belongs to, the one language that can place a symbol in it */
    @RequiredArgsConstructor
    private static final class NavigationByExtension implements CodeNavigation {
        private final Map<String, CodeNavigation> byExtension;

        @Override
        public CodeAnswer callers(String path, int line, String symbol) throws IOException {
            return of(path).callers(path, line, symbol);
        }
        @Override
        public CodeAnswer references(String path, int line, String symbol) throws IOException {
            return of(path).references(path, line, symbol);
        }
        @Override
        public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
            return of(path).implementations(path, line, symbol);
        }
        @Override
        public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
            return of(path).definitions(path, line, symbol);
        }
        private CodeNavigation of(String path) {
            CodeNavigation toReturn = byExtension.get(FilenameUtils.getExtension(path));
            if (Objects.isNull(toReturn)) {
                throw new IllegalArgumentException("no language this analysis reads covers " + path + ": use grep for it");
            }
            return toReturn;
        }
    }
}
