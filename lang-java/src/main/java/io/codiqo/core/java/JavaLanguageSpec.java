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
import java.util.Collection;
import java.util.Date;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.io.filefilter.IOFileFilter;
import org.apache.commons.io.filefilter.TrueFileFilter;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;
import org.apache.commons.lang3.time.StopWatch;
import org.eclipse.lsp4j.SymbolKind;
import org.slf4j.event.Level;

import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.ArrayListMultimap;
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
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.jdtls.JdtLspProjectImporter;
import io.codiqo.jdtls.Lsp4jQuery;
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
    private static final String FINDBUGS_DESCRIPTOR = "findbugs" + FilenameUtils.EXTENSION_SEPARATOR_STR + XML_EXTENSION;
    private static final String JAR_URL_PREFIX = "jar:";

    private static final IOFileFilter CLASS_FILE_FILTER = FileFilterUtils.suffixFileFilter(FilenameUtils.EXTENSION_SEPARATOR_STR + CLASS_EXTENSION);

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
        new JvmCoverage(log, args).capture(summary, analysis);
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
                    if (ModuleFiles.hasClasses(outputDir)) {
                        verifyClassesNotStale(summary.getSourceDates().newestMain(project), outputDir);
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

        Map<String, File> filesBySourcePath = ModuleFiles.bySourcePath(summary.getBlocks().keySet(), projects.keySet());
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
    private static Optional<Date> newestModified(Collection<File> files) {
        return files.stream()
                .map(File::lastModified)
                .max(Long::compare)
                .map(Date::new);
    }
    private static void verifyClassesNotStale(Optional<Date> latestSource, File outputDir) throws IOException {
        if (latestSource.isPresent()) {
            Date latestModified = latestSource.get();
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

    @Value
    private static class Declaration {
        List<JavaSourceIdentity.Step> exact;
        List<JavaSourceIdentity.Step> member;
        Pair<List<JavaSourceIdentity.Step>, Integer> nameAndArity;
        List<JavaSourceIdentity.Step> name;
        @EqualsAndHashCode.Exclude
        List<String> parameters;
    }

    private static class UnhiddenDetectorFactoryCollection extends DetectorFactoryCollection {
        public UnhiddenDetectorFactoryCollection(Collection<Plugin> enabled) {
            super(enabled);
        }
    }
}
