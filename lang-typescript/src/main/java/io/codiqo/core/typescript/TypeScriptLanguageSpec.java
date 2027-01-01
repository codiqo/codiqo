package io.codiqo.core.typescript;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.eclipse.collections.api.map.primitive.IntObjectMap;
import org.eclipse.jgit.dircache.DirCache;

import com.google.common.base.Joiner;
import com.google.common.base.Stopwatch;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.google.common.collect.Sets;
import com.google.common.collect.Streams;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.LanguageSpec;
import io.codiqo.api.PackageProjectSpec;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.Caller;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.Finding.Severity;
import io.codiqo.api.code.ParsedSources;
import io.codiqo.api.code.PreviousRevision;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.util.Fetch;
import net.sourceforge.pmd.lang.Language;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One run's TypeScript analysis. Units, metrics, copy-paste tokens and callers come from codiqo's own TypeScript and
 * need nothing installed; coverage and lint findings are read from what the commit's own tools wrote, when they ran.
 */
public class TypeScriptLanguageSpec implements LanguageSpec {
    private static final String MANIFEST = "package.json";
    private static final int ESLINT_ERROR = 2;
    private static final Set<String> TEST_DIRECTORIES = Set.of("__tests__", "__mocks__", "test", "tests", "e2e");
    /** as in {@code cart.test.ts} */
    private static final Set<String> TEST_SUFFIXES = Set.of("test", "spec");

    private final RunArgs args;
    private final LogFactory logFactory;
    private final Log log;
    private final Fetch fetch;
    /** the fewest tokens two copies have in common */
    private final int window;
    private final TypeScriptTokens tokens = new TypeScriptTokens(params -> sidecar().ask("tokens", params));
    /** started by the first question, so a run that asks none starts no process */
    private Optional<Sidecar> sidecar = Optional.empty();
    /**
     * Whether the reader holds the work tree as one program, which the review's questions and the analysis's callers are
     * both answered from. Opening it reads every source of the repository, so it is done once a run.
     */
    private final AtomicBoolean opened = new AtomicBoolean();

    public TypeScriptLanguageSpec(LogFactory logFactory, RunArgs args, Fetch fetch) {
        this.args = Objects.requireNonNull(args);
        this.logFactory = Objects.requireNonNull(logFactory);
        this.log = logFactory.getLogger(getClass());
        this.fetch = Objects.requireNonNull(fetch);
        this.window = args.getCpdMinimumTileSize();
    }
    @Override
    public Language lang() {
        return tokens;
    }
    @Override
    public boolean supportsCpd() {
        return true;
    }
    /**
     * Only a clone that touches a changed unit is reported, and one of the minimum length shares that many tokens in a
     * row with its copy, so a unit that shares none with a changed one is left out. PMD's memory grows with the number of
     * clones times the number of tokens it reads: in a repository with ten copies of three.js, a change to one function
     * took more than 3 GB when it read whole files, and 256 MB are enough for the units.
     *
     * <p>A generated file that the commit changed is left out. The scorer drops it with its diff, so its code would pass
     * for code that was there before the commit, and what an author wrote beside it for a copy of it.
     */
    @Override
    public Optional<List<Path>> copyPasteScope(List<Path> files, CommitAnalysis analysis) throws IOException {
        Multimap<String, Integer> changed = ArrayListMultimap.create();
        Set<Path> generated = Sets.newHashSet();
        for (FileAnalysis file : analysis) {
            if (file.isGenerated()) {
                generated.add(file.getFile().toPath());
            } else if (file.isExtension(FileKinds.TYPESCRIPT)) {
                file.getPotentiallyAffectedSymbols().stream()
                        .map(UnitSymbol.class::cast)
                        .forEach(symbol -> changed.put(symbol.getFile().getPath(), symbol.unit().getUnit().getFrom()));
            }
        }
        if (changed.isEmpty()) {
            return Optional.of(List.of());
        }

        List<String> read = files.stream().filter(not(generated::contains)).map(Path::toString).toList();
        List<Path> toReturn = sidecar().ask("sharing", Map.of("changed", changed.asMap(), "files", read, "window", window), String.class).stream().map(Path::of).toList();
        log.info("copy-paste: %d of %d files share code with the commit", toReturn.size(), files.size());
        return Optional.of(toReturn);
    }
    /** the tracked sources only, since the build beside the review writes compiled copies of them into the work tree */
    @Override
    public void importWorkTree() {
        try {
            File workTree = args.getGit().getWorkTree();
            List<String> sources = Lists.newArrayList();
            List<String> manifests = Lists.newArrayList();
            DirCache index = args.getGit().readDirCache();
            for (int i = 0; i < index.getEntryCount(); i++) {
                File file = new File(workTree, index.getEntry(i).getPathString());
                if (BooleanUtils.and(new boolean[] { file.isFile(), BooleanUtils.negate(args.isExcludedTree(workTree, file)) })) {
                    if (MANIFEST.equals(file.getName())) {
                        manifests.add(file.getPath());
                    } else if (FilenameUtils.isExtension(file.getName(), FileKinds.TYPESCRIPT.getExtensions())) {
                        sources.add(file.getPath());
                    }
                }
            }
            open(workTree, sources, manifests);
        } catch (IOException err) {
            ExceptionUtils.wrapAndThrow(err);
        }
    }
    @Override
    public Optional<CodeNavigation> navigation() {
        if (opened.get()) {
            Path workTree = args.getGit().getWorkTree().toPath();
            return Optional.of(new TypeScriptNavigation(sidecar.orElseThrow(), workTree, args.getLspQueryTimeout(), file -> isTest(workTree.relativize(file))));
        }
        return Optional.empty();
    }
    @Override
    public ParsedSources parse(ProjectSpec owner, Collection<File> files) throws IOException {
        List<File> asked = List.copyOf(files);
        List<ReadFile> answers = sidecar().ask("units", Map.of("files", asked.stream().map(file -> Map.of("path", file.getPath())).toList()), ReadFile.class);

        List<CodeBlockInfo> blocks = Lists.newArrayList();
        Set<File> parsed = Sets.newHashSet();
        for (int i = 0; i < asked.size(); i++) {
            File file = asked.get(i);
            ReadFile answer = answers.get(i);
            if (Objects.isNull(answer.getError())) {
                parsed.add(file);
                blocks.addAll(units(file, text(file), answer));
            } else {
                log.warn("could not parse %s, so it contributes no units: %s", file, answer.getError());
            }
        }
        return new ParsedSources(blocks, parsed, List.of(), List.of());
    }
    /** the units of each previous revision that the file, as the commit left it, no longer has */
    @Override
    public Multimap<File, CodeBlockInfo> parseRemoved(ProjectSpec owner, Collection<PreviousRevision> revisions) throws IOException {
        Multimap<File, CodeBlockInfo> toReturn = ArrayListMultimap.create();
        for (PreviousRevision revision : revisions) {
            String path = revision.getFile().getPath();
            List<Map<String, String>> asked = List.of(Map.of("path", path), Map.of("path", path, "text", revision.getContent()));
            List<ReadFile> answers = sidecar().ask("units", Map.of("files", asked), ReadFile.class);
            ReadFile before = answers.getLast();
            if (Objects.isNull(before.getError())) {
                Set<Triple<List<String>, String, Integer>> kept = units(revision.getFile(), StringUtils.EMPTY, answers.getFirst()).stream()
                        .map(SourceUnit::identity)
                        .collect(Collectors.toSet());
                units(revision.getFile(), revision.getContent(), before).stream()
                        .filter(unit -> BooleanUtils.negate(kept.contains(unit.identity())))
                        .forEach(unit -> toReturn.put(revision.getFile(), unit));
            }
        }
        return toReturn;
    }
    @Override
    public AffectedSymbolInfo symbol(CodeBlockInfo block) {
        return new UnitSymbol((SourceUnit) block);
    }
    @Override
    public void captureCoverage(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        Path root = summary.getProjectRoot().toPath();
        Map<File, IntObjectMap<LineCoverage>> byFile = Maps.newHashMap();
        for (ProjectSpec project : summary.getModules().getProjects()) {
            if (project.coverage().isPresent()) {
                for (Map.Entry<String, IntObjectMap<LineCoverage>> covered : IstanbulCoverage.read(project.coverage().get()).entrySet()) {
                    inWorkTree(root, covered.getKey()).ifPresent(file -> byFile.put(file, covered.getValue()));
                }
            }
        }
        log.info("coverage: read for %d files", byFile.size());

        byFile.forEach((file, lines) -> {
            for (CodeBlockInfo block : summary.getBlocks().get(file)) {
                SourceLocation location = block.getLocation();
                lines.forEachKeyValue((line, coverage) -> {
                    if (location.getStartLine() <= line && line <= location.getEndLine()) {
                        ((SourceUnit) block).getLineCoverage().put(line, coverage);
                    }
                });
            }
        });
        for (FileAnalysis file : analysis) {
            Optional.ofNullable(byFile.get(file.getFile())).ifPresent(lines -> lines.forEachKeyValue(file::lineCoverage));
        }
    }
    @Override
    public void captureViolations(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        Path root = summary.getProjectRoot().toPath();
        int attached = 0;
        for (ProjectSpec project : summary.getModules().getProjects()) {
            if (project instanceof PackageProjectSpec module && module.lintReport().isPresent()) {
                for (JsonNode file : JsonMapper.shared().readTree(module.lintReport().get())) {
                    Optional<File> linted = inWorkTree(root, file.get("filePath").asString());
                    for (JsonNode message : file.get("messages")) {
                        /** a message without a rule is ESLint failing on the file, not a finding in it */
                        if (BooleanUtils.and(new boolean[] { linted.isPresent(), message.path("ruleId").isString() })) {
                            attached += attach(summary.getBlocks().get(linted.get()), finding(message));
                        }
                    }
                }
            }
        }
        log.info("eslint: %d findings on units", attached);
    }
    @Override
    public void captureIncomingCalls(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        List<UnitSymbol> asked = Lists.newArrayList();
        for (FileAnalysis file : analysis) {
            if (BooleanUtils.and(new boolean[] { file.isExtension(FileKinds.TYPESCRIPT), BooleanUtils.negate(file.isTestFile()) })) {
                file.getPotentiallyAffectedSymbols().stream()
                        .map(UnitSymbol.class::cast)
                        .filter(symbol -> symbol.unit().getUnit().getNameAt() >= 0)
                        .forEach(asked::add);
            }
        }
        if (asked.isEmpty()) {
            return;
        }

        if (BooleanUtils.negate(opened.get())) {
            openIndexed(summary);
        }
        JsonNode answers = sidecar().ask("callers", Map.of("units", asked.stream()
                .map(symbol -> Map.of("path", symbol.getFile().getPath(), "position", symbol.unit().getUnit().getNameAt()))
                .toList()));
        int found = 0;
        for (int i = 0; i < asked.size(); i++) {
            for (JsonNode caller : answers.get(i)) {
                asked.get(i).getCallers().add(caller(JsonMapper.shared().convertValue(caller, ReadCaller.class)));
                found++;
            }
        }
        log.info("incoming calls: %d callers of %d changed units", found, asked.size());
    }
    private void openIndexed(IndexingSummary summary) throws IOException {
        List<String> sources = summary.getTotalFiles().stream()
                .map(Path::toString)
                .filter(path -> FilenameUtils.isExtension(path, FileKinds.TYPESCRIPT.getExtensions()))
                .toList();
        List<String> manifests = summary.getModules().getProjects().stream()
                .map(project -> new File(project.getBaseDirectory(), MANIFEST))
                .filter(File::isFile)
                .map(File::getPath)
                .toList();
        open(summary.getProjectRoot(), sources, manifests);
    }
    private void open(File workTree, List<String> sources, List<String> manifests) throws IOException {
        Stopwatch started = Stopwatch.createStarted();
        sidecar().ask("open", Map.of("root", workTree.getPath(), "files", sources, "manifests", manifests));
        opened.set(true);
        log.info("opened %d sources as one program in %s", sources.size(), started);
    }
    @Override
    public synchronized void close() throws IOException {
        if (sidecar.isPresent()) {
            sidecar.get().close();
        }
    }
    private synchronized Sidecar sidecar() throws IOException {
        if (sidecar.isEmpty()) {
            sidecar = Optional.of(Sidecar.start(logFactory, fetch));
        }
        return sidecar.get();
    }
    /** @param file relative to the repository, so a directory above it cannot make every file a test */
    public static boolean isTest(Path file) {
        String name = file.getFileName().toString();
        boolean named = BooleanUtils.and(new boolean[] {
                FilenameUtils.isExtension(name, FileKinds.TYPESCRIPT.getExtensions()),
                TEST_SUFFIXES.contains(FilenameUtils.getExtension(FilenameUtils.getBaseName(name))) });
        return named || Streams.stream(file).map(Path::toString).anyMatch(TEST_DIRECTORIES::contains);
    }
    /** a tool names a file by its real path, while the work tree may be reached through a link, as macOS's /tmp is */
    private static Optional<File> inWorkTree(Path root, String path) throws IOException {
        Path file = Path.of(path);
        for (Path base : List.of(root, root.toRealPath())) {
            if (file.startsWith(base)) {
                return Optional.of(root.resolve(base.relativize(file)).toFile());
            }
        }
        return Optional.empty();
    }
    private static int attach(Collection<CodeBlockInfo> blocks, EslintFinding finding) {
        int toReturn = 0;
        for (CodeBlockInfo block : blocks) {
            int line = finding.getLocation().getStartLine();
            if (block.getLocation().getStartLine() <= line && line <= block.getLocation().getEndLine()) {
                block.getFindings().add(finding);
                toReturn++;
            }
        }
        return toReturn;
    }
    private static EslintFinding finding(JsonNode message) {
        int line = message.get("line").asInt();
        int column = message.path("column").asInt(SourceLocation.NO_COLUMN);
        return new EslintFinding(
                message.get("ruleId").asString(),
                message.get("message").asString(),
                message.get("severity").asInt() == ESLINT_ERROR ? Severity.ERROR : Severity.WARNING,
                SourceLocation.builder()
                        .startLine(line)
                        .startColumn(column)
                        .endLine(message.path("endLine").asInt(line))
                        .endColumn(message.path("endColumn").asInt(column))
                        .build());
    }
    private static Caller caller(ReadCaller caller) {
        String file = FilenameUtils.getName(caller.getPath());
        return new Caller(
                Optional.ofNullable(caller.getName()).orElse(file),
                caller.getContainer().isEmpty() ? file : Joiner.on(SourceUnit.STEP).join(caller.getContainer()),
                Optional.of(Path.of(caller.getPath())),
                Optional.of(caller.getKind()),
                false,
                Optional.of(caller.location()),
                caller.getCallSites().stream().map(ReadCaller.Span::location).toList());
    }
    private static List<SourceUnit> units(File file, String text, ReadFile answer) {
        return answer.getUnits().stream().map(unit -> new SourceUnit(file, unit, text)).toList();
    }
    /** decoded as Node decodes it, malformed bytes replaced rather than refused */
    private static String text(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
