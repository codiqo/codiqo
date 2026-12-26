package io.codiqo.jdtls;

import static java.util.function.Predicate.not;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Validate;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.time.DurationFormatUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams;
import org.eclipse.lsp4j.CallHierarchyPrepareParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import com.google.common.collect.Lists;
import com.google.gson.Gson;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import io.codiqo.api.LanguageServerProjectImporter;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.Fetch;

public class JdtLspProjectImporter implements Lsp4jQuery, LanguageServerProjectImporter, Closeable {
    public static final int EXIT_OK = 0;
    public static final int EXIT_SIGTERM = 143;
    /**
     * The Eclipse launcher's exit code when the OSGi framework cannot start the application, most often because a bundle
     * cannot be resolved: jdt.ls 1.62.0 on Java 21 exits with it because its platform bundles require JavaSE 25. The
     * process itself prints only "An error has occurred. See the log file", so the reason is read from that log.
     */
    public static final int EXIT_LAUNCH_FAILED = 13;
    private static final long DETACH_TIMEOUT_SECONDS = 60;
    private static final long DETACH_POLL_MILLIS = 250;
    private static final String JAVA_EXTENSION = "java";
    private static final String FILE_URI_PREFIX = "file:";
    /** declared by codiqo-jdtls-extension's plugin.xml; renaming it there without here fails every analysis at import */
    private static final String AWAIT_INITIALIZATION_COMMAND = "codiqo.workspace.awaitInitialization";
    /** the codiqo-jdtls-extension command that finds a type or a member by its name, as code in a file would see it */
    private static final String DECLARATIONS_BY_NAME_COMMAND = "codiqo.declarations.byName";
    /** the codiqo-jdtls-extension command that finds the callers of a method the server's own search fails for */
    private static final String INCOMING_CALLS_COMMAND = "codiqo.callHierarchy.incomingCalls";
    private static final String IS_TEST_FILE_COMMAND = "java.project.isTestFile";
    /** the codiqo-jdtls-extension command that takes the source jars off the libraries */
    private static final String DETACH_LIBRARY_SOURCES_COMMAND = "codiqo.librarySources.detach";
    private static final Gson GSON = new Gson();
    /** reads LSP's own types, whose enums travel as numbers: {@link #GSON} reads a caller's kind and tags as null */
    private static final Gson LSP_GSON = new MessageJsonHandler(Map.of()).getGson();
    private static final TypeToken<List<CallHierarchyIncomingCall>> INCOMING_CALLS = new TypeToken<>() {};
    private static final EnumSet<SymbolKind> TYPE_KINDS = EnumSet.of(SymbolKind.Class, SymbolKind.Enum, SymbolKind.Interface);
    private static final Set<String> TYPELESS_SOURCES = Set.of("package-info.java", "module-info.java");
    /**
     * How long into the import each of its thread dumps is taken. On some large Maven reactors the import went on for
     * minutes after jdt.ls logged that its build jobs had finished, with the server's CPU idle and nothing in its log
     * saying what it waited for, while the review's code navigation waited for the import. A dump of the server's
     * threads names the job or the lock it waits on, since Eclipse names each worker thread after the job it runs. Most
     * imports end before the first dump; one that is only slow logs what it is doing, at the cost of some log lines.
     * The gaps double so that a wait which starts late still gets a dump while the number of dumps stays fixed: each
     * stage of the import may wait out the whole import timeout, so an import can run for about an hour, and a dump
     * every few minutes would fill the log. The dump is taken from outside the server, with jcmd: jdt.ls runs codiqo's
     * initialization command only once its search index has settled, so a dump the extension took could not see a wait
     * that happens inside the index.
     */
    private static final List<Duration> THREAD_DUMP_TIMES = List.of(
            Duration.ofMinutes(4), Duration.ofMinutes(6), Duration.ofMinutes(10), Duration.ofMinutes(18), Duration.ofMinutes(34));
    private static final Duration THREAD_DUMP_TIMEOUT = Duration.ofSeconds(30);
    private static final ThreadFactory THREAD_DUMP_THREADS = new ThreadFactoryBuilder().setNameFormat("codiqo-jdtls-thread-dump-%d").setDaemon(true).build();

    private final CompletableFuture<JdtLspClient> clientFuture = new CompletableFuture<>();
    private final AtomicReference<JdtLspClient> curr = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final LogFactory logFactory;
    private final Log log;
    private final RunArgs args;
    private final Fetch fetch;
    private int port;
    private JdtLspProcess jdt;
    private ServerSocket serverSocket;

    public JdtLspProjectImporter(LogFactory logFactory, RunArgs args, Fetch fetch) {
        this.logFactory = logFactory;
        this.log = logFactory.getLogger(getClass());
        this.args = Objects.requireNonNull(args);
        this.fetch = fetch;
    }
    /**
     * The import, then the projects the build described: those are known only once the build's tests ran (a module's
     * coverage file among them), while the import reads only the work tree, so a build can import before its tests
     * and the analysis reuses that import here.
     */
    @Override
    public void load(ModuleSet modules) {
        for (;;) {
            try {
                importWorkTree();
                detachShadowingProjects(modules);
                detachLibrarySources();
                return;
            } catch (Throwable err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }
    /** starts jdt.ls and waits until it imported the work tree, once: a later call finds it imported */
    public void importWorkTree() {
        if (Objects.isNull(jdt)) {
            StopWatch stopWatch = StopWatch.createStarted();
            for (;;) {
                try {
                    start();

                    JdtLspProcess server = jdt;
                    Instant started = stopWatch.getStartInstant();
                    ScheduledThreadPoolExecutor threadDumps = new ScheduledThreadPoolExecutor(1, THREAD_DUMP_THREADS);
                    /**
                     * The dumps not taken yet are dropped when the import ends. A scheduled executor runs its delayed
                     * tasks after shutdown by default, and the wait for its end below would then hold every import for
                     * half the dump timeout.
                     */
                    threadDumps.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                    for (Duration after : THREAD_DUMP_TIMES) {
                        threadDumps.schedule(() -> logThreadDump(server, started), after.toMillis(), TimeUnit.MILLISECONDS);
                    }
                    try {
                        JdtLspClient c = getClient();
                        c.initialize();
                        try {
                            c.ready().get(args.getImportTimeout().getSeconds(), TimeUnit.SECONDS);
                        } catch (TimeoutException err) {
                            throw named(err, "jdt.ls did not report the work tree imported within " + args.getImportTimeout());
                        }
                        awaitWorkspaceInitialization();
                        detachLibrarySources();
                    } finally {
                        /**
                         * A dump in progress is waited for, so that none runs on after the import has ended, or
                         * against a server the failed import is closing below.
                         */
                        MoreExecutors.shutdownAndAwaitTermination(threadDumps, THREAD_DUMP_TIMEOUT);
                    }

                    stopWatch.stop();
                    log.info("JDT loaded project: %s in: %s ", args.getGit().getWorkTree(), stopWatch);
                    return;
                } catch (Throwable err) {
                    /**
                     * A server that could not import is stopped at once: a commit's run imports before its tests, and
                     * a server left importing would hold its memory and CPU through the test run for nothing.
                     */
                    try {
                        close();
                    } catch (IOException closing) {
                        err.addSuppressed(closing);
                    }
                    ExceptionUtils.wrapAndThrow(err);
                }
            }
        }
    }
    /**
     * Removes the non-Java projects that would win the URI lookup for sources a module declares outside its own
     * directory (see {@link ShadowingProjects}). Only the workspace entry goes: jdt.ls deletes with
     * deleteContent=false, so the work tree is untouched. The deletion runs as a workspace job, so this waits until
     * the projects are gone and the sources they hid resolve, rather than racing the first query.
     *
     * <p>Never wait for it with java/buildWorkspace: autobuild is off for a reason, and a build compiles into m2e's
     * output folders, which for a module like kryo's are linked to the forked build's own target/classes. ECJ's class
     * files replace javac's, the class ids stop matching the JaCoCo execution data, and coverage drops to zero.
     */
    private void detachShadowingProjects(ModuleSet modules) {
        List<File> externalRoots = ShadowingProjects.externalSourceRoots(modules.getProjects());
        if (CollectionUtils.isEmpty(externalRoots)) {
            return;
        }
        /**
         * best effort: the import itself succeeded, and a language server that rejects these commands (a pinned older
         * jdtls-version) should cost the callers of those sources, not the whole analysis
         */
        try {
            detachShadowingProjects(externalRoots);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            log.warn("interrupted while removing the projects that hide source roots declared outside their module; queries on those sources may report no callers");
        } catch (Exception err) {
            log.warn("could not remove the projects that hide source roots declared outside their module (%s); queries on those sources may report no callers",
                    ExceptionUtils.getRootCause(err));
        }
    }
    private void detachShadowingProjects(List<File> externalRoots) throws Exception {
        Set<URI> javaProjects = Sets.newHashSet(projectUris(false));
        List<URI> nonJavaProjects = projectUris(true).stream().filter(not(javaProjects::contains)).toList();
        List<URI> shadowing = ShadowingProjects.select(nonJavaProjects, externalRoots);
        if (CollectionUtils.isEmpty(shadowing)) {
            return;
        }

        log.info("removing %d non-Java project(s) from the language server workspace, since they hold source roots declared outside their module and would hide them from call hierarchy queries: %s",
                shadowing.size(),
                shadowing);
        List<String> toDelete = shadowing.stream().map(URI::toString).toList();
        executeCommand("java.project.changeImportedProjects", List.of(List.of(), List.of(), toDelete));

        /**
         * the deletion showing is not enough: the job goes on to refresh the Java model, and a query sent before that
         * finds the module's linked copy without its packages ("com.example [in src [in main]] does not exist"). One
         * source file per root answering with symbols is the capability the shadowing took away, so that is the wait
         */
        List<String> probes = Lists.newArrayList();
        for (File root : externalRoots) {
            probeSourceFile(root).ifPresent(file -> probes.add(file.toPath().normalize().toUri().toString()));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DETACH_TIMEOUT_SECONDS);
        while (BooleanUtils.or(new boolean[] { projectUris(true).stream().anyMatch(shadowing::contains), anyUnresolved(probes) })) {
            if (System.nanoTime() >= deadline) {
                log.warn("the language server still lists %s or cannot resolve %s after %ds; queries on sources under them may report no callers",
                        shadowing,
                        probes,
                        DETACH_TIMEOUT_SECONDS);
                return;
            }
            TimeUnit.MILLISECONDS.sleep(DETACH_POLL_MILLIS);
        }
    }
    private boolean anyUnresolved(List<String> uris) throws Exception {
        for (String uri : uris) {
            if (CollectionUtils.isEmpty(documentSymbol(uri).get(args.getLspQueryTimeout().getSeconds(), TimeUnit.SECONDS))) {
                return true;
            }
        }
        return false;
    }
    private List<URI> projectUris(boolean includeNonJava) throws Exception {
        /**
         * the option travels as a JSON string: jdt.ls receives command arguments as plain objects, so a JSON object
         * arrives as a map, which JSONUtility.toModel turns into null and the handler then dereferences
         */
        List<Object> arguments = Lists.newArrayList();
        if (includeNonJava) {
            JsonObject options = new JsonObject();
            options.addProperty("includeNonJava", true);
            arguments.add(options.toString());
        }
        Object result = executeCommand("java.project.getAll", arguments);
        List<URI> uris = Lists.newArrayList();
        if (result instanceof JsonArray array) {
            array.forEach(element -> uris.add(URI.create(element.getAsString())));
        } else if (result instanceof Collection<?> collection) {
            collection.forEach(element -> uris.add(URI.create(String.valueOf(element))));
        } else {
            // an empty answer here would remove nothing and log nothing, and the callers would silently go missing
            throw new IllegalStateException("unexpected java.project.getAll reply: " + result);
        }
        return uris;
    }
    /**
     * Waits until jdt.ls has initialized the imported workspace, which it goes on doing after it reported ServiceReady:
     * the import ends only then, since queries asked earlier found projects still being configured, and the POMs
     * relaxed for the import were given back while m2e still read them (see codiqo-jdtls-extension's
     * WorkspaceInitialization). An initialization that outlasts the import timeout fails the import.
     */
    private void awaitWorkspaceInitialization() throws Exception {
        Object initialized = executeCommand(AWAIT_INITIALIZATION_COMMAND, List.of(args.getImportTimeout().toMillis()), args.getImportTimeout().plus(args.getLspQueryTimeout()));
        if (BooleanUtils.toBoolean(String.valueOf(initialized))) {
            return;
        }
        throw new TimeoutException("jdt.ls did not finish initializing the imported workspace within " + args.getImportTimeout());
    }
    /**
     * Has the server decompile every library class, since it reads a source jar's Scala or Kotlin as Java and fails on it
     * (see codiqo-jdtls-extension's LibrarySources). Sent once the workspace is initialized, because the import is what
     * attaches the source jars, and again once the shadowing projects are gone, because m2e then configures the modules
     * below them again and attaches the jars a second time.
     *
     * <p>It is given the import's time limit, not a query's. jdt.ls withholds every workspace command that is not one of its
     * hardcoded index-independent ones until its index has settled (JDTLanguageServer.executeCommand waits in
     * IndexManager.waitForIndex), and on loaded CI runners indexing a freshly imported workspace outlasted a query's 30
     * seconds by a wide margin, which failed the whole import.
     *
     * <p>It is sent twice. The first one waits for m2e to configure the modules again, which can give the index new work, and
     * nothing would wait for that but the first question, with a query's limit. The second one waits for it with the import's.
     */
    private void detachLibrarySources() throws Exception {
        Number libraries = (Number) executeCommand(DETACH_LIBRARY_SOURCES_COMMAND, List.of(), args.getImportTimeout());
        executeCommand(DETACH_LIBRARY_SOURCES_COMMAND, List.of(), args.getImportTimeout());
        log.info("took the source archives off %d classpath entries", libraries.intValue());
    }
    /**
     * A server that is gone has no threads to show, and its exit is already logged. jcmd finds the server by its pid,
     * which the system may give to another process once the server has exited, so a dump is logged only when the server
     * is still running after jcmd returned: this JVM keeps a child's pid from being reused until it has seen that child
     * exit, so the threads jcmd printed were the server's.
     */
    private void logThreadDump(JdtLspProcess server, Instant started) {
        if (server.isAlive()) {
            String importing = DurationFormatUtils.formatDurationHMS(Duration.between(started, Instant.now()).toMillis());
            try {
                String dump = server.threadDump(THREAD_DUMP_TIMEOUT);
                if (server.isAlive()) {
                    log.info("jdt.ls has been importing the work tree for %s; its threads:%n%s", importing, dump);
                }
            } catch (InterruptedException err) {
                Thread.currentThread().interrupt();
            } catch (IOException err) {
                log.warn("could not print the threads of jdt.ls, which has been importing the work tree for %s: %s", importing, err.getMessage());
            }
        }
    }
    private Object executeCommand(String command, List<Object> arguments) throws Exception {
        return executeCommand(command, arguments, args.getLspQueryTimeout());
    }
    private Object executeCommand(String command, List<Object> arguments, Duration timeout) throws Exception {
        ExecuteCommandParams params = new ExecuteCommandParams(command, arguments);
        return getLangServer().getWorkspaceService().executeCommand(params).get(timeout.getSeconds(), TimeUnit.SECONDS);
    }
    private void start() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            this.port = socket.getLocalPort();
        }
        this.serverSocket = new ServerSocket(port);
        this.jdt = new JdtLspProcess(logFactory, args, fetch, port);
        this.jdt.onExit().thenAccept(exitCode -> {
            switch (exitCode) {
                case EXIT_OK:
                case EXIT_SIGTERM:
                    break;
                default:
                    String message = "JDT LSP process exited with code: " + exitCode;
                    if (exitCode == EXIT_LAUNCH_FAILED) {
                        message += jdt.launchFailure().map(cause -> ", the Eclipse launcher could not start it: " + cause).orElse(StringUtils.EMPTY);
                    }
                    log.error(message);
                    clientFuture.completeExceptionally(new IllegalStateException(message));
                    break;
            }
        });

        Thread acceptThread = new Thread(() -> {
            try {
                JdtLspClient toSet = new JdtLspClient(logFactory, args, jdt.getRuntime(), jdt.getExtensionBundle(), serverSocket.accept());
                curr.set(toSet);
                clientFuture.complete(toSet);
                log.info("JDT LSP client connected on port :" + port);
            } catch (Throwable err) {
                if (serverSocket.isClosed()) {
                    return;
                }
                clientFuture.completeExceptionally(err);
            }
        }, "jdt-lsp-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }
    @Override
    public CompletableFuture<List<? extends WorkspaceSymbol>> symbol(String query) {
        WorkspaceService service = getLangServer().getWorkspaceService();
        WorkspaceSymbolParams params = new WorkspaceSymbolParams(query);
        return service.symbol(params).thenApply(either -> {
            Validate.isTrue(BooleanUtils.isTrue(either.isRight()));
            Validate.isTrue(BooleanUtils.isFalse(either.isLeft()));
            return either.getRight();
        });
    }
    @Override
    public CompletableFuture<WorkspaceSymbol> resolveWorkspaceSymbol(WorkspaceSymbol query) {
        WorkspaceService service = getLangServer().getWorkspaceService();
        return service.resolveWorkspaceSymbol(query);
    }
    @Override
    public CompletableFuture<List<CallHierarchyItem>> prepareCallHierarchy(Location location) {
        TextDocumentService service = getLangServer().getTextDocumentService();
        CallHierarchyPrepareParams params = new CallHierarchyPrepareParams(new TextDocumentIdentifier(location.getUri()), location.getRange().getStart());
        return service.prepareCallHierarchy(params);
    }
    /**
     * The callers in the project's own files. A server older than 1.64.0, which codiqo.jdtlsVersion can name, searches the
     * libraries whatever java.search.scope says and names a caller there by a jdt:// URI: it is no code of the project, and
     * no file the submission could read, which would fail it.
     *
     * <p>
     * The server answers null both for a search it could not start and for one that failed, and one caller its model of the
     * file does not have, such as one in an anonymous class inside a lambda, fails it for every caller of the method. The
     * extension, whose search takes such a caller, is asked then. Its null, for a file no project holds or a position
     * without a member, stays null.
     */
    @Override
    public CompletableFuture<List<CallHierarchyIncomingCall>> callHierarchyIncomingCalls(CallHierarchyItem item) {
        CompletableFuture<List<CallHierarchyIncomingCall>> asked = getLangServer().getTextDocumentService()
                .callHierarchyIncomingCalls(new CallHierarchyIncomingCallsParams(item));
        AtomicReference<CompletableFuture<List<CallHierarchyIncomingCall>>> running = new AtomicReference<>(asked);
        CompletableFuture<List<CallHierarchyIncomingCall>> answered = asked.thenCompose(found -> {
            if (Objects.isNull(found)) {
                running.set(extensionIncomingCalls(item));
            }
            return running.get();
        });
        answered.whenComplete((_, _) -> {
            if (answered.isCancelled()) {
                running.get().cancel(true);
            }
        });
        return read(answered, found -> {
            if (Objects.isNull(found)) {
                return found;
            }
            return found.stream().filter(call -> Strings.CS.startsWith(call.getFrom().getUri(), FILE_URI_PREFIX)).toList();
        });
    }
    @Override
    public CompletableFuture<List<CallHierarchyOutgoingCall>> callHierarchyOutgoingCalls(CallHierarchyItem item) {
        TextDocumentService service = getLangServer().getTextDocumentService();
        CallHierarchyOutgoingCallsParams params = new CallHierarchyOutgoingCallsParams(item);
        return service.callHierarchyOutgoingCalls(params);
    }
    @Override
    public CompletableFuture<List<? extends Location>> definition(Location location) {
        TextDocumentService service = getLangServer().getTextDocumentService();
        DefinitionParams params = new DefinitionParams();
        params.setTextDocument(new TextDocumentIdentifier(location.getUri()));
        params.setPosition(location.getRange().getStart());
        return locations(service.definition(params));
    }
    @Override
    public CompletableFuture<List<? extends Location>> references(Location location) {
        TextDocumentService service = getLangServer().getTextDocumentService();
        ReferenceParams params = new ReferenceParams();
        /** the declaration is no reference: with it, a symbol nothing uses would read as used once */
        params.setContext(new ReferenceContext(false));
        params.setTextDocument(new TextDocumentIdentifier(location.getUri()));
        params.setPosition(location.getRange().getStart());
        return service.references(params);
    }
    @Override
    public CompletableFuture<List<? extends Location>> implementation(Location location) {
        TextDocumentService service = getLangServer().getTextDocumentService();
        ImplementationParams params = new ImplementationParams();
        params.setTextDocument(new TextDocumentIdentifier(location.getUri()));
        params.setPosition(location.getRange().getStart());
        return locations(service.implementation(params));
    }
    @Override
    public CompletableFuture<SemanticTokens> semanticTokens(String uri) {
        return getLangServer().getTextDocumentService().semanticTokensFull(new SemanticTokensParams(new TextDocumentIdentifier(uri)));
    }
    @Override
    public CompletableFuture<List<? extends Location>> typeDefinition(Location location) {
        TextDocumentService service = getLangServer().getTextDocumentService();
        TypeDefinitionParams params = new TypeDefinitionParams();
        params.setTextDocument(new TextDocumentIdentifier(location.getUri()));
        params.setPosition(location.getRange().getStart());
        return service.typeDefinition(params).thenApply(either -> {
            Validate.isTrue(BooleanUtils.isTrue(either.isLeft()));
            Validate.isTrue(BooleanUtils.isFalse(either.isRight()));
            return either.getLeft();
        });
    }
    @Override
    public CompletableFuture<NamedDeclarations> declarationsNamed(String uri, String name) {
        ExecuteCommandParams params = new ExecuteCommandParams(DECLARATIONS_BY_NAME_COMMAND, List.of(uri, name));
        return read(getLangServer().getWorkspaceService().executeCommand(params), found -> GSON.fromJson(GSON.toJsonTree(found), NamedDeclarations.class));
    }
    @Override
    public CompletableFuture<Boolean> isTestFile(String uri) {
        ExecuteCommandParams params = new ExecuteCommandParams(IS_TEST_FILE_COMMAND, List.of(uri));
        return read(getLangServer().getWorkspaceService().executeCommand(params), Boolean.class::cast);
    }
    /**
     * jdt.ls answers {@code java/classFileContents} with the class's source, whose jar it downloads when the local
     * repository does not have it, or with the class decompiled when there is none.
     */
    @Override
    public CompletableFuture<String> classFileContents(String uri) {
        return getClient().jdt().classFileContents(new TextDocumentIdentifier(uri));
    }
    @Override
    public CompletableFuture<List<DocumentSymbol>> documentSymbol(String uri) {
        TextDocumentService service = getLangServer().getTextDocumentService();
        DocumentSymbolParams params = new DocumentSymbolParams();
        params.setTextDocument(new TextDocumentIdentifier(uri));
        return read(service.documentSymbol(params), l -> l.stream().map(either -> {
            Validate.isTrue(BooleanUtils.isFalse(either.isLeft()));
            Validate.isTrue(BooleanUtils.isTrue(either.isRight()));
            return either.getRight();
        }).collect(Collectors.toList()));
    }
    /** whether the server this started has exited: killed, crashed or closed */
    public boolean hasExited() {
        return Objects.nonNull(jdt) && BooleanUtils.negate(jdt.isAlive());
    }
    /** closes once: a failed import closes the server before the registry that owns it does */
    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            try {
                JdtLspClient toClose = curr.get();
                if (Objects.nonNull(toClose)) {
                    if (hasExited()) {
                        toClose.release();
                    } else {
                        toClose.close();
                    }
                }
            } finally {
                try {
                    if (Objects.nonNull(jdt)) {
                        jdt.close();
                    }
                } finally {
                    if (Objects.nonNull(serverSocket)) {
                        serverSocket.close();
                        log.info("disposed server socket on port: " + port);
                    }
                }
            }
        }
    }
    /** asks at the position the server's own search starts from: a type's name, any other item's whole declaration */
    private CompletableFuture<List<CallHierarchyIncomingCall>> extensionIncomingCalls(CallHierarchyItem item) {
        Position at = item.getRange().getStart();
        if (TYPE_KINDS.contains(item.getKind())) {
            at = item.getSelectionRange().getStart();
        }
        ExecuteCommandParams params = new ExecuteCommandParams(INCOMING_CALLS_COMMAND, List.of(item.getUri(), at.getLine(), at.getCharacter()));
        return read(getLangServer().getWorkspaceService().executeCommand(params), found -> LSP_GSON.fromJson(LSP_GSON.toJsonTree(found), INCOMING_CALLS));
    }
    private JdtLspClient getClient() {
        for (;;) {
            try {
                return clientFuture.get(args.getImportTimeout().getSeconds(), TimeUnit.SECONDS);
            } catch (TimeoutException err) {
                ExceptionUtils.wrapAndThrow(named(err, "jdt.ls did not connect within " + args.getImportTimeout()));
            } catch (Exception err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }
    private LanguageServer getLangServer() {
        return getClient().get();
    }
    /**
     * a file that declares a type, so an empty symbol list can only mean the language server cannot see it
     */
    /**
     * The locations of a definition or implementation answer. jdt.ls answers null when nothing at the position can be
     * searched from (a file outside every project it imported, a name the compiler did not resolve), which stays null
     * for the caller to explain.
     */
    private static CompletableFuture<List<? extends Location>> locations(CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> asked) {
        return read(asked, either -> {
            if (Objects.isNull(either)) {
                return null;
            }
            Validate.isTrue(BooleanUtils.isTrue(either.isLeft()));
            return either.getLeft();
        });
    }
    /**
     * What the request answers, read into another form. Cancelling it cancels the request: lsp4j sends
     * {@code $/cancelRequest} only for the future its endpoint returned, so a caller that stopped waiting would otherwise
     * leave jdt.ls searching while the next questions queue behind it.
     */
    private static <T, R> CompletableFuture<R> read(CompletableFuture<T> asked, Function<T, R> reader) {
        CompletableFuture<R> toReturn = asked.thenApply(reader);
        toReturn.whenComplete((_, _) -> {
            if (toReturn.isCancelled()) {
                asked.cancel(true);
            }
        });
        return toReturn;
    }
    /**
     * A timeout that says what timed out. CompletableFuture's own carries no message, and the halt and the review's
     * agents read the root cause's, which read "TimeoutException: " and nothing else; the original is kept as
     * suppressed, for its stack, rather than as the cause, which would be the root cause again.
     */
    private static TimeoutException named(TimeoutException bare, String message) {
        TimeoutException toReturn = new TimeoutException(message);
        toReturn.addSuppressed(bare);
        return toReturn;
    }
    private static Optional<File> probeSourceFile(File root) throws IOException {
        try (Stream<File> files = FileUtils.streamFiles(root, true, JAVA_EXTENSION)) {
            return files.filter(file -> !TYPELESS_SOURCES.contains(file.getName())).filter(file -> FileUtils.sizeOf(file) > 0).findFirst();
        }
    }
}
