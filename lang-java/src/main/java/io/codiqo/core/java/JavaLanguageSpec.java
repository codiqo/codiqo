package io.codiqo.core.java;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.io.filefilter.IOFileFilter;
import org.apache.commons.io.filefilter.TrueFileFilter;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;
import org.apache.commons.lang3.time.StopWatch;
import org.eclipse.collections.api.set.primitive.MutableLongSet;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;
import org.eclipse.lsp4j.SymbolKind;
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
import com.google.common.base.Splitter;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.google.common.collect.Sets;
import com.google.common.reflect.Reflection;

import edu.umd.cs.findbugs.BugCollection;
import edu.umd.cs.findbugs.BugCollectionBugReporter;
import edu.umd.cs.findbugs.BugInstance;
import edu.umd.cs.findbugs.DetectorFactoryCollection;
import edu.umd.cs.findbugs.FindBugs;
import edu.umd.cs.findbugs.FindBugs2;
import edu.umd.cs.findbugs.Plugin;
import edu.umd.cs.findbugs.PluginException;
import edu.umd.cs.findbugs.PluginLoader;
import edu.umd.cs.findbugs.SourceLineAnnotation;
import edu.umd.cs.findbugs.config.UserPreferences;
import edu.umd.cs.findbugs.plugins.DuplicatePluginIdException;
import io.codiqo.api.IndexingSummary;
import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.LanguageSpec;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.DeclaredType;
import io.codiqo.api.code.ParsedSources;
import io.codiqo.api.code.PreviousRevision;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.code.TypeReference;
import io.codiqo.api.coverage.CoverageExclusionReason;
import io.codiqo.api.coverage.ExcludedCoverageClass;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.jdtls.JdtLspProjectImporter;
import io.codiqo.jdtls.Lsp4jQuery;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.lang.spec.JInvocationBlock;
import io.codiqo.lang.spec.JavaCodeBlockInfo;
import io.codiqo.lang.spec.PmdAffectedSymbolInfo;
import io.codiqo.util.Fetch;
import lombok.EqualsAndHashCode;
import lombok.Value;
import net.sourceforge.pmd.PMDConfiguration;
import net.sourceforge.pmd.PmdAnalysis;
import net.sourceforge.pmd.lang.JvmLanguagePropertyBundle;
import net.sourceforge.pmd.lang.Language;
import net.sourceforge.pmd.internal.util.IOUtil;
import net.sourceforge.pmd.lang.LanguageProcessorRegistry;
import net.sourceforge.pmd.lang.LanguagePropertyBundle;
import net.sourceforge.pmd.lang.LanguageRegistry;
import net.sourceforge.pmd.lang.ast.NodeStream;
import net.sourceforge.pmd.lang.ast.Parser;
import net.sourceforge.pmd.lang.ast.Parser.ParserTask;
import net.sourceforge.pmd.lang.ast.SemanticErrorReporter;
import net.sourceforge.pmd.lang.document.FileId;
import net.sourceforge.pmd.lang.document.FileLocation;
import net.sourceforge.pmd.lang.document.TextDocument;
import net.sourceforge.pmd.lang.document.TextFile;
import net.sourceforge.pmd.lang.java.JavaLanguageModule;
import net.sourceforge.pmd.lang.java.ast.ASTAnonymousClassDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTBlock;
import net.sourceforge.pmd.lang.java.ast.ASTCompilationUnit;
import net.sourceforge.pmd.lang.java.ast.ASTCompactConstructorDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTConstructorDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTExecutableDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTMethodDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTTypeDeclaration;
import net.sourceforge.pmd.lang.java.ast.JavaNode;
import net.sourceforge.pmd.lang.java.ast.MethodUsage;
import net.sourceforge.pmd.lang.java.internal.JavaLanguageProperties;
import net.sourceforge.pmd.lang.java.symbols.JClassSymbol;
import net.sourceforge.pmd.lang.java.symbols.JTypeDeclSymbol;
import net.sourceforge.pmd.lang.java.types.JClassType;
import net.sourceforge.pmd.lang.java.types.JMethodSig;
import net.sourceforge.pmd.lang.java.types.JTypeMirror;
import net.sourceforge.pmd.lang.java.types.OverloadSelectionResult;
import net.sourceforge.pmd.reporting.Report;

public class JavaLanguageSpec implements LanguageSpec {
    public static final EnumSet<SymbolKind> TYPES = EnumSet.of(SymbolKind.Class, SymbolKind.Interface, SymbolKind.Enum);
    public static final EnumSet<SymbolKind> SYMBOLS = EnumSet.of(SymbolKind.Method, SymbolKind.Function, SymbolKind.Constructor);

    public static final String CLASS_EXTENSION = "class";

    /**
     * Each module group already runs on its own thread of the parallel stream, so PMD must not fan out again inside it;
     * a higher value multiplies the thread count by the number of groups parsed at once.
     */
    private static final int PMD_THREADS = 1;

    private static final String XML_EXTENSION = "xml";
    /**
     * Every line of every method of the project is converted, and most lines share a handful of values (an empty line, a
     * line hit once): JaCoCo shares its own line objects the same way, and one object per line held millions of copies on
     * a large multi-module project.
     */
    private static final Interner<LineCoverage> LINES = Interners.newStrongInterner();
    private static final String JUNIT_REPORT_PREFIX = "TEST-";

    private static final String META_INF_DIR = "META-INF";
    private static final String FINDBUGS_DESCRIPTOR = "findbugs" + FilenameUtils.EXTENSION_SEPARATOR_STR + XML_EXTENSION;
    private static final String JAR_URL_PREFIX = "jar:";

    private static final IOFileFilter CLASS_FILE_FILTER = FileFilterUtils.suffixFileFilter(FilenameUtils.EXTENSION_SEPARATOR_STR + CLASS_EXTENSION);

    /**
     * Surefire, Failsafe and Gradle's junitXml writer all name a JUnit XML report {@code TEST-*.xml}, so one filter
     * detects an executed test run under either build tool.
     */
    private static final IOFileFilter JUNIT_REPORT_FILTER = FileFilterUtils.and(
            FileFilterUtils.prefixFileFilter(JUNIT_REPORT_PREFIX),
            FileFilterUtils.suffixFileFilter(FilenameUtils.EXTENSION_SEPARATOR_STR + XML_EXTENSION));

    private final Log log;
    private final RunArgs args;
    private final JavaLanguageModule pmdLanguage = new JavaLanguageModule();
    private final Function<NodeStream<? extends JavaNode>, Collection<JInvocationBlock>> outboundASTconverter = stream -> {
        List<JInvocationBlock> builder = Lists.newArrayList();
        stream.toStream().forEach(node -> {
            if (node instanceof MethodUsage usage) {
                OverloadSelectionResult overload = usage.getOverloadSelectionInfo();

                if (Objects.nonNull(overload) && BooleanUtils.negate(overload.isFailed())) {
                    JMethodSig signature = overload.getMethodType();
                    JTypeMirror declaringType = signature.getDeclaringType();

                    if (declaringType instanceof JClassType) {
                        JTypeDeclSymbol symbol = declaringType.getSymbol();
                        if (symbol instanceof JClassSymbol) {
                            if (BooleanUtils.negate(symbol.isUnresolved())) {
                                builder.add(new PmdJInvocationBlock(usage));
                            }
                        }
                    }
                }
            }
        });
        return List.copyOf(builder);
    };
    private final LogFactory logFactory;
    private final Fetch fetch;
    /**
     * The language server, replaced when it exited after the import: a commit's run imports before its tests and keeps
     * jdt.ls beside the test JVMs, where it can be killed (the out-of-memory killer picks the largest process), and the
     * analysis then imports again, as it did when it imported only after the tests. The review's questions reach the
     * current one through {@link #current}.
     */
    private final AtomicReference<JdtLspProjectImporter> jdt = new AtomicReference<>();
    private final Lsp4jQuery current = Reflection.newProxy(Lsp4jQuery.class, (_, method, arguments) -> {
        try {
            return method.invoke(jdt.get(), arguments);
        } catch (InvocationTargetException err) {
            throw err.getCause();
        }
    });
    /**
     * Set once the work tree was imported, by importWorkTree or by load, which imports first when nothing did: before
     * that jdt.ls has no client a query could go through, and navigation() answers with none.
     */
    private final AtomicBoolean imported = new AtomicBoolean();
    /**
     * Held for writing while the analysis asks jdt.ls its own questions (the load, which detaches projects a question
     * resolves in, and the caller searches), and for reading by each of the review's questions. jdt.ls answers a search
     * only after the ones before it, and the analysis waits lspQueryTimeout for each caller search before it counts the
     * symbol as one whose callers could not be read: agents asking about a widely used type during those searches would
     * make a commit's callers, and so its blast radius, depend on what its review happened to ask. The lock is fair, so
     * neither side waits behind a stream of the other's, and the analysis never waits for the review while it holds it.
     */
    private final ReadWriteLock asking = new ReentrantReadWriteLock(true);
    /**
     * One PMD registry per module, kept open until {@link #close()}. The code blocks returned by parse keep PMD AST nodes,
     * and those nodes resolve types lazily (metrics such as fan-out, generic signatures, annotation checks) against the
     * module's classpath loader long after parse returns. Closing the registry at the end of parse makes every later
     * lookup of a class PMD had not loaded yet fail with "AuxClasspathLoader is closed" or silently come back unresolved.
     */
    private final Map<ProjectSpec, LanguageProcessorRegistry> registries = Maps.newConcurrentMap();

    public JavaLanguageSpec(LogFactory logFactory, RunArgs args, Fetch fetch) {
        this.log = logFactory.getLogger(getClass());
        this.args = Objects.requireNonNull(args);
        this.logFactory = Objects.requireNonNull(logFactory);
        this.fetch = Objects.requireNonNull(fetch);
        this.jdt.set(new JdtLspProjectImporter(logFactory, args, fetch));
    }
    @Override
    public void load(ModuleSet modules) {
        /**
         * Construction stays cheap (no download, no fork) so that source-only callers, such as degraded build-failure
         * scoring running index()/identifyAffectedSymbols(), never spawn the JDT language server. Only load() downloads
         * and forks it; moving that work into the constructor would fork a language server on every degraded run.
         */
        Lock analysing = asking.writeLock();
        analysing.lock();
        try {
            JdtLspProjectImporter importer = jdt.get();
            if (importer.hasExited()) {
                log.warn("the language server exited after it imported the work tree, so the analysis starts it again and imports the work tree anew");
                closeExited(importer);
                importer = new JdtLspProjectImporter(logFactory, args, fetch);
                jdt.set(importer);
            }
            importer.load(modules);
            imported.set(true);
        } finally {
            analysing.unlock();
        }
    }
    /**
     * Takes no lock, unlike load: navigation() answers with none until the work tree was imported, so no question can
     * reach jdt.ls before the import ends, and the import runs once.
     */
    @Override
    public void importWorkTree() {
        jdt.get().importWorkTree();
        imported.set(true);
    }
    @Override
    public Optional<CodeNavigation> navigation() {
        if (imported.get()) {
            return Optional.of(new JdtCodeNavigation(current, args.getGit().getWorkTree().toPath().normalize(), args.getLspQueryTimeout(), asking.readLock()));
        }
        return Optional.empty();
    }
    /** what is left of a server that exited, its socket among it: what failed to close is logged, since it serves nothing */
    private void closeExited(JdtLspProjectImporter exited) {
        try {
            exited.close();
        } catch (IOException err) {
            log.warn("could not close what is left of the language server that exited: %s", ExceptionUtils.getRootCauseMessage(err));
        }
    }
    @Override
    public Language lang() {
        return pmdLanguage;
    }
    @Override
    public boolean supportsCpd() {
        return true;
    }
    @Override
    public ParsedSources parse(ProjectSpec owner, Collection<File> files) throws IOException {
        List<CodeBlockInfo> blocks = Lists.newArrayList();
        Set<File> parsedFiles = Sets.newHashSet();
        List<DeclaredType> types = Lists.newArrayList();
        List<TypeReference> references = Lists.newArrayList();
        boolean readTypeGraph = args.isHotspotsCommit();

        LanguageProcessorRegistry processingRegistry = registries.computeIfAbsent(owner, this::processingRegistry);
        Parser pmd = processingRegistry.getProcessor(pmdLanguage).services().getParser();
        SemanticErrorReporter errorReporter = SemanticErrorReporter.reportToLogger(log);

        for (File destination : files) {
            if (FilenameUtils.isExtension(destination.getName(), lang().getExtensions())) {
                TextFile text = TextFile.forPath(destination.toPath().normalize(), StandardCharsets.UTF_8, pmdLanguage.getDefaultVersion());
                boolean test = owner.isTestResource(destination);
                parseTree(destination, text, pmd, errorReporter, processingRegistry, "skipping code unit indexing for this file", tree -> {
                    List<CodeBlockInfo> fileBlocks = collectBlocks(owner, destination, tree);
                    List<DeclaredType> fileTypes = Lists.newArrayList();
                    List<TypeReference> fileReferences = Lists.newArrayList();
                    if (readTypeGraph) {
                        /**
                         * Reading the type graph resolves far more types than block collection does, so it fails more
                         * often; its failure must cost only the hotspot type graph, never the file's code units.
                         */
                        try {
                            JavaTypeGraphReader.read(tree, destination, test, fileTypes, fileReferences);
                        } catch (RuntimeException err) {
                            log.warn("PMD failed to read the type graph of %s, its types are left out of the hotspots: %s", destination, ExceptionUtils.getRootCauseMessage(err));
                            fileTypes.clear();
                            fileReferences.clear();
                        }
                    }
                    return Triple.of(fileBlocks, fileTypes, fileReferences);
                }).ifPresent(parsed -> {
                    blocks.addAll(parsed.getLeft());
                    types.addAll(parsed.getMiddle());
                    references.addAll(parsed.getRight());
                    parsedFiles.add(destination);
                });
            }
        }

        return new ParsedSources(List.copyOf(blocks), Set.copyOf(parsedFiles), List.copyOf(types), List.copyOf(references));
    }
    /** every block this language parses is a {@link JavaCodeBlockInfo} */
    @Override
    public AffectedSymbolInfo symbol(CodeBlockInfo block) {
        return new PmdAffectedSymbolInfo((JavaCodeBlockInfo) block);
    }
    @Override
    public Multimap<File, CodeBlockInfo> parseRemoved(ProjectSpec owner, Collection<PreviousRevision> revisions) throws IOException {
        Multimap<File, CodeBlockInfo> toReturn = ArrayListMultimap.create();

        LanguageProcessorRegistry processingRegistry = registries.computeIfAbsent(owner, this::processingRegistry);
        Parser pmd = processingRegistry.getProcessor(pmdLanguage).services().getParser();
        SemanticErrorReporter errorReporter = SemanticErrorReporter.reportToLogger(log);
        String unpaired = "the code units the commit removed from it are not reported";

        for (PreviousRevision revision : revisions) {
            File file = revision.getFile();
            TextFile now = TextFile.forPath(file.toPath().normalize(), StandardCharsets.UTF_8, pmdLanguage.getDefaultVersion());
            Optional<Map<List<JavaSourceIdentity.Step>, Declaration>> declaredNow = parseTree(file, now, pmd, errorReporter, processingRegistry, unpaired,
                    tree -> declaredIdentities(tree, FilenameUtils.getBaseName(file.getName())));

            if (declaredNow.isPresent()) {
                String previousPrimaryType = FilenameUtils.getBaseName(revision.getPath());
                TextFile before = TextFile.forCharSeq(revision.getContent(), FileId.fromPath(file.toPath().normalize()), pmdLanguage.getDefaultVersion());
                parseTree(file, before, pmd, errorReporter, processingRegistry, "its previous content: " + unpaired,
                        tree -> Pair.of(collectBlocks(owner, file, tree), declaredIdentities(tree, previousPrimaryType)))
                        .ifPresent(previous -> removedBlocks(previous.getLeft(), previous.getRight(), declaredNow.get(), previousPrimaryType)
                                .forEach(block -> toReturn.put(file, block)));
            }
        }

        return toReturn;
    }
    private LanguageProcessorRegistry processingRegistry(ProjectSpec owner) {
        LanguagePropertyBundle bundle = pmdLanguage.newPropertyBundle();
        bundle.setProperty(JavaLanguageProperties.FIRST_CLASS_LOMBOK, true);

        if (owner instanceof JvmProjectSpec jvm) {
            Set<String> jars = Sets.newLinkedHashSet();
            jvm.getCompileClasspathElements().forEach(element -> jars.add(element.getAbsolutePath()));
            jvm.getTestClasspathElements().forEach(element -> jars.add(element.getAbsolutePath()));
            bundle.setProperty(JvmLanguagePropertyBundle.AUX_CLASSPATH, Joiner.on(File.pathSeparator).join(jars));
        }

        LanguageRegistry languageRegistry = LanguageRegistry.singleton(pmdLanguage);
        Map<Language, LanguagePropertyBundle> languageProperties = Map.of(pmdLanguage, bundle);
        return LanguageProcessorRegistry.create(languageRegistry, languageProperties, log);
    }
    @Override
    public void captureViolations(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        capturePmdViolations(summary, analysis);
        captureSpotbugsViolations(summary, analysis);
    }
    @Override
    public void captureCoverage(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        captureJacocoCoverage(summary, analysis);
    }
    @Override
    public void captureIncomingCalls(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        Lock analysing = asking.writeLock();
        analysing.lock();
        try {
            new JdtIncomingCallsResolver(log, args, jdt.get()).resolve(summary, analysis);
        } finally {
            analysing.unlock();
        }
    }
    @Override
    public int hashCode() {
        return pmdLanguage.hashCode();
    }
    @Override
    public boolean equals(Object other) {
        if (other instanceof JavaLanguageSpec spec) {
            return Objects.equals(pmdLanguage, spec.pmdLanguage);
        }
        return false;
    }
    @Override
    public String toString() {
        return pmdLanguage.toString();
    }
    @Override
    public void close() throws IOException {
        List<AutoCloseable> toClose = Lists.newArrayList(registries.values());
        toClose.add(jdt.get());
        Exception err = IOUtil.closeAll(toClose);
        if (Objects.nonNull(err)) {
            throw new IOException(err);
        }
    }
    /**
     * The reader runs inside the crash guard, not after it: PMD resolves types lazily, so a type-inference crash surfaces
     * while the reader walks the tree rather than during parse. Applying the reader outside the try would let that crash
     * fail the whole run instead of costing only the offending file.
     */
    private <T> Optional<T> parseTree(
            File destination,
            TextFile text,
            Parser pmd,
            SemanticErrorReporter errorReporter,
            LanguageProcessorRegistry processingRegistry,
            String failureConsequence,
            Function<ASTCompilationUnit, T> reader) throws IOException {
        try (TextFile file = text) {
            try (TextDocument doc = TextDocument.create(file)) {
                /**
                 * PMD's type inference can crash on valid code it fails to disambiguate, so the offending file
                 * degrades to zero code units instead of failing the run. PMD 7.27.0 fixed the
                 * diamond-anonymous-class trigger (pmd/pmd#4436), but the invariant still fires on other input:
                 * AbstractAnalyzeMojo in this repository trips it on every self-analysis, so removing the guard
                 * breaks codiqo's own analysis.
                 */
                try {
                    return Optional.of(reader.apply((ASTCompilationUnit) pmd.parse(new ParserTask(doc, errorReporter, processingRegistry))));
                } catch (RuntimeException err) {
                    log.warn("PMD failed to analyze %s, %s: %s", destination, failureConsequence, ExceptionUtils.getRootCauseMessage(err));
                    return Optional.empty();
                }
            }
        }
    }
    private List<CodeBlockInfo> collectBlocks(ProjectSpec owner, File destination, ASTCompilationUnit tree) {
        List<CodeBlockInfo> toReturn = Lists.newArrayList();

        /**
         * Every type declaration, anonymous class and lambda is a find boundary in PMD's Java AST, so without
         * crossFindBoundaries the traversal stops before it reaches a single method body. Known gap:
         * ASTCompactConstructorDeclaration is not an ASTExecutableDeclaration (pmd-java 7.23.0), so a record's compact
         * constructor indexes as zero code units.
         */
        tree.descendants(ASTExecutableDeclaration.class)
                .crossFindBoundaries()
                .forEach(executable -> collectBlock(owner, destination, tree, executable, toReturn));
        return toReturn;
    }
    private void collectBlock(
            ProjectSpec owner,
            File destination,
            ASTCompilationUnit tree,
            ASTExecutableDeclaration executable,
            List<CodeBlockInfo> target) {
        ASTBlock block = executable.getBody();
        if (Objects.nonNull(block) && BooleanUtils.negate(block.isEmpty())) {
            String body = executable.getText().toString();
            ASTTypeDeclaration enclosing = executable.getEnclosingType();
            ASTTypeDeclaration type = executable
                    .ancestors(ASTTypeDeclaration.class)
                    .filter(t -> BooleanUtils.negate(t instanceof ASTAnonymousClassDeclaration))
                    .first();

            FileLocation reportLocation = tree.getTextDocument().toLocation(executable.getTextRegion());
            SourceLocation location = SourceLocation.builder()
                    .startLine(reportLocation.getStartLine())
                    .endLine(reportLocation.getEndLine())
                    .startColumn(reportLocation.getStartColumn())
                    .endColumn(reportLocation.getEndColumn())
                    .build();

            NodeStream<JavaNode> calls = executable.descendants(JavaNode.class).filter(node -> node instanceof MethodUsage).cached();
            Collection<JInvocationBlock> invocations = outboundASTconverter.apply(calls);

            if (executable instanceof ASTMethodDeclaration) {
                target.add(JavaPmdMethodInfo.builder()
                        .file(destination)
                        .location(location)
                        .type(type)
                        .enclosingType(enclosing)
                        .node(executable)
                        .invocations(invocations)
                        .body(body)
                        .build());
            } else if (executable instanceof ASTConstructorDeclaration) {
                target.add(JavaPmdConstructorInfo.builder()
                        .file(destination)
                        .location(location)
                        .type(type)
                        .enclosingType(enclosing)
                        .node(executable)
                        .invocations(invocations)
                        .body(body)
                        .build());
            }

            if (owner instanceof JvmProjectSpec jvm) {
                invocations.forEach(signature -> signature.accept(jvm));
            }
        }
    }
    private void captureJacocoCoverage(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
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
                verifyCoverageNotStale(project, file);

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
    private void verifyCoverageNotStale(ProjectSpec project, File coverage) throws IOException {
        /**
         * Coverage recorded before the module's sources changed describes other code, and no amount of analysis can
         * tell which lines it still applies to, so the run aborts rather than report misattributed coverage.
         */
        FileTime fileTime = Files.readAttributes(coverage.toPath(), BasicFileAttributes.class).lastModifiedTime();
        Optional<Date> lm = project.latestModified();
        if (lm.isPresent()) {
            Date latestModified = lm.get();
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
            Optional<Date> latestModified = project.latestModified();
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

            IBundleCoverage bundle = coverageBuilder.getBundle(pmdLanguage.getName());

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

        Map<String, File> analyzedBySourcePath = indexBySourceRootRelativePath(analysis.locations(), sourceRoots(summary.getModules().getProjects()));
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
            if (FilenameUtils.isExtension(entry.getKey().getName(), lang().getExtensions())) {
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
    private void capturePmdViolations(IndexingSummary summary, CommitAnalysis analysis) {
        Map<ProjectSpec, List<File>> filesByProject = Maps.newLinkedHashMap();
        List<File> orphans = Lists.newArrayList();
        for (File sourceFile : summary.getBlocks().keySet()) {
            if (FilenameUtils.isExtension(sourceFile.getName(), pmdLanguage.getExtensions())) {
                Optional<ProjectSpec> owner = summary.getModules().owner(sourceFile);
                if (owner.isPresent()) {
                    filesByProject.computeIfAbsent(owner.get(), _ -> Lists.newArrayList()).add(sourceFile);
                } else {
                    orphans.add(sourceFile);
                }
            }
        }

        List<Collection<File>> groups = Lists.newArrayList();
        groups.addAll(filesByProject.values());
        if (CollectionUtils.isNotEmpty(orphans)) {
            groups.add(orphans);
        }

        StopWatch pmdWatch = StopWatch.createStarted();
        groups.parallelStream().forEach(filesForProject -> runPmdForGroup(filesForProject, summary, analysis));
        pmdWatch.stop();

        log.info("PMD analysis completed in %s", pmdWatch);
    }
    private void runPmdForGroup(Collection<File> filesForProject, IndexingSummary summary, CommitAnalysis analysis) {
        PMDConfiguration cfg = new PMDConfiguration(LanguageRegistry.singleton(lang()));
        cfg.setReporter(log);
        cfg.setDefaultLanguageVersion(lang().getDefaultVersion());
        cfg.setIgnoreIncrementalAnalysis(true);
        cfg.setFailOnViolation(false);
        cfg.setFailOnError(true);
        cfg.setSourceEncoding(StandardCharsets.UTF_8);
        cfg.setMinimumPriority(args.pmdMinRulePriority());
        cfg.setThreads(PMD_THREADS);

        try (PmdAnalysis pmd = PmdAnalysis.create(cfg)) {
            pmd.addRuleSets(pmd.newRuleSetLoader().warnDeprecated(false).loadFromResources(args.getPmdRules()));

            Map<String, File> filesByAbsolutePath = Maps.newLinkedHashMap();
            for (File sourceFile : filesForProject) {
                if (pmd.files().addFile(sourceFile.toPath().normalize())) {
                    filesByAbsolutePath.put(sourceFile.getAbsolutePath(), sourceFile);
                }
            }

            if (MapUtils.isNotEmpty(filesByAbsolutePath)) {
                Report report = pmd.performAnalysisAndCollectReport();
                report.getViolations().forEach(violation -> {
                    File sourceFile = filesByAbsolutePath.get(violation.getFileId().getAbsolutePath());
                    if (Objects.nonNull(sourceFile)) {
                        int markStart = violation.getLocation().getStartLine();
                        int markEnd = violation.getLocation().getEndLine();
                        Collection<CodeBlockInfo> blocks = summary.getBlocks().get(sourceFile);
                        for (CodeBlockInfo block : blocks) {
                            if (block.getLocation().getStartLine() <= markStart && markEnd <= block.getLocation().getEndLine() && block instanceof JavaCodeBlockInfo javaBlock) {
                                javaBlock.pmdViolation(violation);
                                if (analysis.isPresent(sourceFile, block)) {
                                    log.info("detected PMD violation for %s : line(%d:%d-%d:%d)  %s",
                                            block,
                                            violation.getBeginLine(),
                                            violation.getBeginColumn(),
                                            violation.getEndLine(),
                                            violation.getEndColumn(),
                                            violation.getDescription());
                                }
                            }
                        }
                    }
                });
            }
        }
    }
    private void captureSpotbugsViolations(IndexingSummary summary, CommitAnalysis analysis) throws IOException {
        Map<ProjectSpec, edu.umd.cs.findbugs.Project> projects = Maps.newLinkedHashMap();
        for (ProjectSpec project : summary.getModules().getProjects()) {
            if (project instanceof JvmProjectSpec jvm) {
                File outputDir = project.getOutputDirectory();
                if (outputDir.exists()) {
                    if (hasFilesWithExtension(outputDir, CLASS_EXTENSION)) {
                        verifyClassesNotStale(project, outputDir);
                        projects.put(project, spotbugsProject(jvm));
                    } else {
                        log.info("skipping spotbugs for project '%s': no .class files in %s (likely a pom-only aggregator, a test-only module, or an un-compiled module)",
                                project.getName(),
                                outputDir.getAbsolutePath());
                    }
                }
            }
        }

        UnhiddenDetectorFactoryCollection detectorFactory = new UnhiddenDetectorFactoryCollection(loadCustomSpotbugsPlugins());
        DetectorFactoryCollection.resetInstance(detectorFactory);

        Map<String, File> filesBySourcePath = indexBySourceRootRelativePath(summary.getBlocks().keySet(), sourceRoots(projects.keySet()));
        Set<String> omitVisitors = Sets.newHashSet(Splitter.on(',').trimResults().omitEmptyStrings().splitToList(StringUtils.defaultString(args.getSpotbugsOmitVisitors())));

        StopWatch spotbugsWatch = StopWatch.createStarted();
        for (edu.umd.cs.findbugs.Project spotbugs : projects.values()) {
            try {
                runSpotbugs(spotbugs, detectorFactory, omitVisitors, filesBySourcePath, summary, analysis);
            } catch (InterruptedException err) {
                Thread.currentThread().interrupt();
                throw new IOException("spotbugs analysis was interrupted", err);
            } finally {
                spotbugs.close();
            }
        }
        spotbugsWatch.stop();

        log.info("spotbugs analysis completed in %s", spotbugsWatch);
    }
    private void runSpotbugs(
            edu.umd.cs.findbugs.Project spotbugs,
            DetectorFactoryCollection detectorFactory,
            Set<String> omitVisitors,
            Map<String, File> filesBySourcePath,
            IndexingSummary summary,
            CommitAnalysis analysis) throws IOException, InterruptedException {
        try (StringWriter writer = new StringWriter()) {
            try (PrintWriter printer = new PrintWriter(writer)) {
                BugCollectionBugReporter bugReporter = new BugCollectionBugReporter(spotbugs, printer);
                bugReporter.setPriorityThreshold(args.getSpotbugsPriorityThreshold());

                try (FindBugs2 findBugs = new FindBugs2()) {
                    findBugs.setProject(spotbugs);
                    findBugs.setBugReporter(bugReporter);
                    findBugs.setDetectorFactoryCollection(detectorFactory);
                    findBugs.setNoClassOk(false);
                    findBugs.setScanNestedArchives(false);

                    UserPreferences prefs = UserPreferences.createDefaultUserPreferences();

                    detectorFactory.factoryIterator().forEachRemaining(factory -> {
                        if (omitVisitors.contains(factory.getShortName())) {
                            prefs.enableDetector(factory, false);
                        }
                    });

                    findBugs.setUserPreferences(prefs);
                    findBugs.setAnalysisFeatureSettings(FindBugs.DEFAULT_EFFORT);
                    findBugs.execute();

                    collectSpotbugs(bugReporter.getBugCollection(), filesBySourcePath, summary, analysis);
                }
            }
        }
    }
    private void collectSpotbugs(
            BugCollection bugCollection,
            Map<String, File> filesBySourcePath,
            IndexingSummary summary,
            CommitAnalysis analysis) {
        for (BugInstance bug : bugCollection) {
            SourceLineAnnotation sourceLine = bug.getPrimarySourceLineAnnotation();
            int markStart = sourceLine.getStartLine();
            int markEnd = sourceLine.getEndLine();

            File sourceFile = filesBySourcePath.get(sourceLine.getSourcePath());
            if (Objects.nonNull(sourceFile)) {
                Collection<CodeBlockInfo> blocks = summary.getBlocks().get(sourceFile);
                for (CodeBlockInfo block : blocks) {
                    if (block.getLocation().getStartLine() <= markStart && markEnd <= block.getLocation().getEndLine()) {
                        if (block instanceof JavaCodeBlockInfo javaBlock) {
                            javaBlock.spotbug(bug);
                        }
                        if (analysis.isPresent(sourceFile, block)) {
                            log.info("detected spotbug violation for %s : line(%d-%d)  %s ( %s )",
                                    block,
                                    sourceLine.getStartLine(),
                                    sourceLine.getEndLine(),
                                    bug.getType(),
                                    bug.getMessage());
                        }
                    }
                }
            }
        }
    }
    /**
     * SpotBugs plugins reachable on codiqo's own classpath, minus the ones a previous run already registered globally.
     */
    private Set<Plugin> loadCustomSpotbugsPlugins() throws IOException {
        Set<String> registered = Plugin.getAllPlugins()
                .stream()
                .map(Plugin::getPluginLoader)
                .map(PluginLoader::getURL)
                .map(URL::toString)
                .collect(Collectors.toSet());

        Set<Plugin> toReturn = Sets.newHashSet();
        Enumeration<URL> resources = getClass().getClassLoader().getResources(FINDBUGS_DESCRIPTOR);
        while (resources.hasMoreElements()) {
            URL resource = resources.nextElement();
            if (resource.toString().startsWith(JAR_URL_PREFIX)) {
                resource = ((JarURLConnection) resource.openConnection()).getJarFileURL();
            }
            if (registered.contains(resource.toString())) {
                continue;
            }

            try {
                Plugin custom = Plugin.addCustomPlugin(resource);
                log.info("loaded custom spotbugs plugin from %s with id '%s'", resource, custom.getPluginId());
                toReturn.add(custom);
            } catch (DuplicatePluginIdException err) {
                log.log(Level.DEBUG, "spotbugs plugin from %s already registered: %s", resource, err.getMessage());
            } catch (PluginException err) {
                throw new IOException("failed to load the custom spotbugs plugin at " + resource, err);
            }
        }

        return toReturn;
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
            if (outputDir.isDirectory() && hasFilesWithExtension(outputDir, CLASS_EXTENSION)) {
                return jvm.getTestReportDirectories().stream().anyMatch(JavaLanguageSpec::containsJunitReports);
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
            return compiled.filter(path -> CLASS_EXTENSION.equals(FilenameUtils.getExtension(path.toString())))
                    .map(path -> FilenameUtils.separatorsToUnix(FilenameUtils.removeExtension(root.relativize(path).toString())))
                    .collect(Collectors.toSet());
        }
    }
    /**
     * Declarations left over after exact pairing are edits, not removals, when a later stage finds exactly one candidate
     * on each side. An ambiguous overload stays a removal rather than being guessed at, because pairing it with the
     * wrong counterpart would attribute one method's change to another.
     */
    private static List<CodeBlockInfo> removedBlocks(List<CodeBlockInfo> blocks, Map<List<JavaSourceIdentity.Step>, Declaration> before, Map<List<JavaSourceIdentity.Step>, Declaration> now, String previousPrimaryType) {
        Set<Declaration> leftoverBefore = before.values().stream().filter(not(declaration -> now.containsKey(declaration.getExact()))).collect(Collectors.toCollection(HashSet::new));
        Set<Declaration> leftoverNow = now.values().stream().filter(not(declaration -> before.containsKey(declaration.getExact()))).collect(Collectors.toCollection(HashSet::new));

        pairUnique(leftoverBefore, leftoverNow, Declaration::getMember);
        pairUnique(leftoverBefore, leftoverNow, Declaration::getNameAndArity);
        pairMutualBest(leftoverBefore, leftoverNow);
        pairUnique(leftoverBefore, leftoverNow, Declaration::getName);

        Set<List<JavaSourceIdentity.Step>> removed = leftoverBefore.stream().map(Declaration::getExact).collect(Collectors.toSet());
        return blocks.stream()
                .filter(block -> removed.contains(JavaSourceIdentity.of(((AbstractJavaPmdDeclarationInfo) block).getNode(), previousPrimaryType)))
                .toList();
    }
    private static <K> void pairUnique(Set<Declaration> leftoverBefore, Set<Declaration> leftoverNow, Function<Declaration, K> key) {
        Map<K, List<Declaration>> byKeyBefore = leftoverBefore.stream().collect(Collectors.groupingBy(key));
        Map<K, List<Declaration>> byKeyNow = leftoverNow.stream().collect(Collectors.groupingBy(key));
        byKeyBefore.forEach((candidate, sameBefore) -> {
            List<Declaration> sameNow = byKeyNow.getOrDefault(candidate, List.of());
            if (BooleanUtils.and(new boolean[] { sameBefore.size() == 1, sameNow.size() == 1 })) {
                leftoverBefore.removeAll(sameBefore);
                leftoverNow.removeAll(sameNow);
            }
        });
    }
    private static void pairMutualBest(Set<Declaration> leftoverBefore, Set<Declaration> leftoverNow) {
        Map<Pair<List<JavaSourceIdentity.Step>, Integer>, List<Declaration>> byKeyNow = leftoverNow.stream().collect(Collectors.groupingBy(Declaration::getNameAndArity));
        Map<Declaration, Declaration> pairs = Maps.newHashMap();
        for (Declaration old : leftoverBefore) {
            List<Declaration> candidates = byKeyNow.getOrDefault(old.getNameAndArity(), List.of());
            uniqueBest(old, candidates).ifPresent(candidate -> {
                List<Declaration> rivals = leftoverBefore.stream().filter(other -> other.getNameAndArity().equals(old.getNameAndArity())).toList();
                uniqueBest(candidate, rivals).filter(old::equals).ifPresent(_ -> pairs.put(old, candidate));
            });
        }
        leftoverBefore.removeAll(pairs.keySet());
        leftoverNow.removeAll(pairs.values());
    }
    private static Optional<Declaration> uniqueBest(Declaration from, List<Declaration> candidates) {
        int best = candidates.stream().mapToInt(candidate -> samePositions(from, candidate)).max().orElse(0);
        List<Declaration> top = candidates.stream().filter(candidate -> samePositions(from, candidate) == best).toList();
        if (BooleanUtils.and(new boolean[] { best > 0, top.size() == 1 })) {
            return Optional.of(Iterables.getOnlyElement(top));
        }
        return Optional.empty();
    }
    private static int samePositions(Declaration left, Declaration right) {
        int toReturn = 0;
        for (int i = 0; i < Math.min(left.getParameters().size(), right.getParameters().size()); i++) {
            if (left.getParameters().get(i).equals(right.getParameters().get(i))) {
                toReturn++;
            }
        }
        return toReturn;
    }
    private static Map<List<JavaSourceIdentity.Step>, Declaration> declaredIdentities(ASTCompilationUnit tree, String primaryTypeName) {
        Map<List<JavaSourceIdentity.Step>, Declaration> toReturn = Maps.newHashMap();
        tree.descendants(ASTExecutableDeclaration.class)
                .crossFindBoundaries()
                .forEach(executable -> {
                    List<JavaSourceIdentity.Step> name = JavaSourceIdentity.nameOf(executable, primaryTypeName);
                    Declaration declaration = new Declaration(
                            JavaSourceIdentity.of(executable, primaryTypeName),
                            JavaSourceIdentity.memberOf(executable, primaryTypeName),
                            Pair.of(name, executable.getArity()),
                            name,
                            JavaSourceIdentity.parametersOf(executable));
                    toReturn.put(declaration.getExact(), declaration);
                });
        tree.descendants(ASTCompactConstructorDeclaration.class)
                .crossFindBoundaries()
                .forEach(constructor -> {
                    List<JavaSourceIdentity.Step> name = JavaSourceIdentity.nameOf(constructor, primaryTypeName);
                    Declaration declaration = new Declaration(
                            JavaSourceIdentity.of(constructor, primaryTypeName),
                            JavaSourceIdentity.memberOf(constructor, primaryTypeName),
                            Pair.of(name, constructor.getEnclosingType().getRecordComponents().size()),
                            name,
                            JavaSourceIdentity.parametersOf(constructor));
                    toReturn.put(declaration.getExact(), declaration);
                });
        return toReturn;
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
     * Read once per exec file so membership stays attributable to the file it came from. The shared store the analysis
     * runs against is a merge of all of them and cannot answer which file a class name arrived in.
     */
    private static LoadedExec readExecContents(File file) throws IOException {
        ExecFileLoader toRead = new ExecFileLoader();
        JacocoExecFiles.load(toRead, file);
        return new LoadedExec(file, executionDataClassNames(toRead));
    }
    /**
     * Every given file keyed by its path below the source root it lives under — the form both SpotBugs
     * ({@code SourceLineAnnotation.getSourcePath}) and JaCoCo (package name plus source file name) report locations in.
     * Matching on that key is exact, where comparing path suffixes conflates two same-named files in different modules.
     */
    private static Map<String, File> indexBySourceRootRelativePath(Collection<File> files, Collection<Path> sourceRoots) {
        Map<String, File> toReturn = Maps.newLinkedHashMap();
        for (File file : files) {
            Path normalized = file.toPath().normalize();
            for (Path root : sourceRoots) {
                if (normalized.startsWith(root)) {
                    toReturn.put(FilenameUtils.separatorsToUnix(root.relativize(normalized).toString()), file);
                    break;
                }
            }
        }
        return toReturn;
    }
    private static Set<Path> sourceRoots(Collection<ProjectSpec> projects) {
        Set<Path> toReturn = Sets.newLinkedHashSet();
        for (ProjectSpec project : projects) {
            if (project instanceof JvmProjectSpec jvm) {
                jvm.getCompileSourceRoots().forEach(dir -> toReturn.add(dir.toPath().normalize()));
                jvm.getTestCompileSourceRoots().forEach(dir -> toReturn.add(dir.toPath().normalize()));
            }
        }
        return toReturn;
    }
    private static edu.umd.cs.findbugs.Project spotbugsProject(JvmProjectSpec jvm) {
        edu.umd.cs.findbugs.Project toReturn = new edu.umd.cs.findbugs.Project();
        toReturn.setProjectName(jvm.getName());
        toReturn.addFile(jvm.getOutputDirectory().getAbsolutePath());

        jvm.getCompileClasspathElements().forEach(element -> toReturn.addAuxClasspathEntry(element.getAbsolutePath()));
        jvm.getTestClasspathElements().forEach(element -> toReturn.addAuxClasspathEntry(element.getAbsolutePath()));

        toReturn.addSourceDirs(absolutePaths(jvm.getCompileSourceRoots()));
        toReturn.addSourceDirs(absolutePaths(jvm.getTestCompileSourceRoots()));
        return toReturn;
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
    private static Optional<Date> newestModified(Collection<File> files) {
        return files.stream()
                .map(File::lastModified)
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
    private static boolean hasFilesWithExtension(File dir, String extension) throws IOException {
        try (Stream<Path> walk = Files.walk(dir.toPath())) {
            return walk.anyMatch(p -> extension.equals(FilenameUtils.getExtension(p.toString())));
        }
    }
    private static void verifyClassesNotStale(ProjectSpec project, File outputDir) throws IOException {
        Optional<Date> lm = project.latestSourceModified();
        if (lm.isPresent()) {
            Date latestModified = lm.get();
            Optional<Date> latestClass = newestModified(FileUtils.listFiles(outputDir, CLASS_FILE_FILTER, TrueFileFilter.INSTANCE));

            if (latestClass.isPresent() && latestClass.get().toInstant().isBefore(latestModified.toInstant())) {
                throw new IOException(String.format(
                        "compiled classes in %s are older than sources (latest .class: %s, latest source: %s) — recompile before re-running spotbugs",
                        outputDir.getAbsolutePath(),
                        latestClass.get().toInstant(),
                        latestModified.toInstant()));
            }
        }
    }
    private static List<String> absolutePaths(Collection<File> files) {
        return files.stream().map(File::getAbsolutePath).toList();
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
    private static class Declaration {
        List<JavaSourceIdentity.Step> exact;
        List<JavaSourceIdentity.Step> member;
        Pair<List<JavaSourceIdentity.Step>, Integer> nameAndArity;
        List<JavaSourceIdentity.Step> name;
        @EqualsAndHashCode.Exclude
        List<String> parameters;
    }

    @Value
    private static class CoverageTotals {
        int classes;
        int packages;
        int lines;
        int coveredLines;
    }

    private static class UnhiddenDetectorFactoryCollection extends DetectorFactoryCollection {
        public UnhiddenDetectorFactoryCollection(Collection<Plugin> enabled) {
            super(enabled);
        }
    }
}
