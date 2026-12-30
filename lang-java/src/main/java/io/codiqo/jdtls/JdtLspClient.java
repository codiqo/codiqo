package io.codiqo.jdtls;

import java.io.Closeable;
import java.io.IOException;
import java.io.Serializable;
import java.net.Socket;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.lsp4j.CallHierarchyCapabilities;
import org.eclipse.lsp4j.ClientCapabilities;
import org.eclipse.lsp4j.CodeActionCapabilities;
import org.eclipse.lsp4j.CodeLensWorkspaceCapabilities;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionCapabilities;
import org.eclipse.lsp4j.CompletionItemCapabilities;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionItemKindCapabilities;
import org.eclipse.lsp4j.CompletionItemResolveSupportCapabilities;
import org.eclipse.lsp4j.DeclarationCapabilities;
import org.eclipse.lsp4j.DefinitionCapabilities;
import org.eclipse.lsp4j.DiagnosticCapabilities;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DiagnosticTag;
import org.eclipse.lsp4j.DiagnosticWorkspaceCapabilities;
import org.eclipse.lsp4j.DiagnosticsTagSupport;
import org.eclipse.lsp4j.DidChangeConfigurationCapabilities;
import org.eclipse.lsp4j.DidChangeWatchedFilesCapabilities;
import org.eclipse.lsp4j.DocumentSymbolCapabilities;
import org.eclipse.lsp4j.ExecuteCommandCapabilities;
import org.eclipse.lsp4j.FailureHandlingKind;
import org.eclipse.lsp4j.FormattingCapabilities;
import org.eclipse.lsp4j.GeneralClientCapabilities;
import org.eclipse.lsp4j.HoverCapabilities;
import org.eclipse.lsp4j.ImplementationCapabilities;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InlayHintCapabilities;
import org.eclipse.lsp4j.InlayHintWorkspaceCapabilities;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.OnTypeFormattingCapabilities;
import org.eclipse.lsp4j.ParameterInformationCapabilities;
import org.eclipse.lsp4j.PositionEncodingKind;
import org.eclipse.lsp4j.ProgressParams;
import org.eclipse.lsp4j.PublishDiagnosticsCapabilities;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.RangeFormattingCapabilities;
import org.eclipse.lsp4j.ReferencesCapabilities;
import org.eclipse.lsp4j.Registration;
import org.eclipse.lsp4j.RegistrationParams;
import org.eclipse.lsp4j.RenameCapabilities;
import org.eclipse.lsp4j.ResourceOperationKind;
import org.eclipse.lsp4j.SemanticTokensCapabilities;
import org.eclipse.lsp4j.SemanticTokensClientCapabilitiesRequests;
import org.eclipse.lsp4j.SemanticTokensClientCapabilitiesRequestsFull;
import org.eclipse.lsp4j.SemanticTokensWorkspaceCapabilities;
import org.eclipse.lsp4j.ShowDocumentParams;
import org.eclipse.lsp4j.ShowDocumentResult;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SignatureHelpCapabilities;
import org.eclipse.lsp4j.SignatureInformationCapabilities;
import org.eclipse.lsp4j.StaleRequestCapabilities;
import org.eclipse.lsp4j.SymbolCapabilities;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.SymbolKindCapabilities;
import org.eclipse.lsp4j.SynchronizationCapabilities;
import org.eclipse.lsp4j.TextDocumentClientCapabilities;
import org.eclipse.lsp4j.TokenFormat;
import org.eclipse.lsp4j.TypeDefinitionCapabilities;
import org.eclipse.lsp4j.TypeHierarchyCapabilities;
import org.eclipse.lsp4j.Unregistration;
import org.eclipse.lsp4j.UnregistrationParams;
import org.eclipse.lsp4j.WorkDoneProgressCreateParams;
import org.eclipse.lsp4j.WorkspaceClientCapabilities;
import org.eclipse.lsp4j.WorkspaceEditCapabilities;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification;
import org.eclipse.lsp4j.launch.LSPLauncher.Builder;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.slf4j.event.Level;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;

import io.codiqo.api.BuildTool;
import io.codiqo.api.RunArgs;
import io.codiqo.api.jdtls.ServiceStatus;
import io.codiqo.api.jdtls.ServiceStatusAdapter;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.DaemonExecutors;

public class JdtLspClient implements LanguageClient, Supplier<LanguageServer>, Closeable {
    private final CompletableFuture<StatusReport> ready = new CompletableFuture<>();
    private final ExecutorService executor = DaemonExecutors.newCachedDaemonPool("codiqo-jdtls");
    private final Log log;
    private final RunArgs args;
    private final Map<String, Object> runtime;
    private final Path extensionBundle;
    private final Launcher<JdtLanguageServer> launcher;
    private final Future<Void> startListening;

    public JdtLspClient(LogFactory logFactory, RunArgs args, Map<String, Object> runtime, Path extensionBundle, Socket socket) throws IOException {
        this.log = logFactory.getLogger(getClass());
        this.args = Objects.requireNonNull(args);
        this.runtime = Objects.requireNonNull(runtime);
        this.extensionBundle = Objects.requireNonNull(extensionBundle);
        this.launcher = new Builder<JdtLanguageServer>()
                .setLocalService(this)
                .setRemoteInterface(JdtLanguageServer.class)
                .setInput(socket.getInputStream())
                .setOutput(socket.getOutputStream())
                .setExecutorService(executor)
                .configureGson(gb -> gb.registerTypeAdapter(ServiceStatus.class, new ServiceStatusAdapter()))
                .create();
        this.startListening = launcher.startListening();
    }
    public CompletableFuture<StatusReport> ready() {
        return ready;
    }
    public JdtLanguageServer jdt() {
        return launcher.getRemoteProxy();
    }
    @Override
    public LanguageServer get() {
        return launcher.getRemoteProxy();
    }
    @JsonNotification("language/status")
    public void languageStatus(StatusReport params) {
        log.info("%s - %s", params.getType().getJsonValue(), params.getMessage());

        switch (params.getType()) {
            case SERVICE_READY: {
                ready.complete(params);
                break;
            }
            case ERROR:
            case MESSAGE:
            case PROJECT_STATUS:
            case STARTED:
            case STARTING:
            default:
                break;
        }
    }
    @JsonNotification("language/actionableNotification")
    public void actionableNotification(ActionableNotification notification) {
        if (Objects.nonNull(notification.getCommands())) {
            for (Command cmd : notification.getCommands()) {
                log.info(cmd.toString());
            }
        }
    }
    public InitializeResult initialize() throws InterruptedException, ExecutionException, TimeoutException {
        Path projectRoot = args.getGit().getWorkTree().toPath().normalize();

        int pid = (int) ProcessHandle.current().pid();

        InitializeParams params = new InitializeParams();
        params.setRootPath(projectRoot.toString());
        params.setRootUri(projectRoot.toUri().toString());
        params.setProcessId(pid);
        params.setLocale("en");
        params.setTrace("verbose");
        params.setWorkspaceFolders(List.of(new WorkspaceFolder(projectRoot.toUri().toString(), projectRoot.getFileName().toString())));

        ClientCapabilities cap = new ClientCapabilities();
        WorkspaceClientCapabilities ws = new WorkspaceClientCapabilities();
        ws.setApplyEdit(true);
        ws.setConfiguration(true);
        ws.setWorkspaceFolders(true);

        WorkspaceEditCapabilities workspaceEdit = new WorkspaceEditCapabilities();
        workspaceEdit.setDocumentChanges(true);
        workspaceEdit.setResourceOperations(List.of(ResourceOperationKind.Create, ResourceOperationKind.Rename, ResourceOperationKind.Delete));
        workspaceEdit.setFailureHandling(FailureHandlingKind.TextOnlyTransactional);
        workspaceEdit.setNormalizesLineEndings(true);
        ws.setWorkspaceEdit(workspaceEdit);
        ws.setDidChangeConfiguration(new DidChangeConfigurationCapabilities(true));

        DidChangeWatchedFilesCapabilities didChangeWatched = new DidChangeWatchedFilesCapabilities(true);
        didChangeWatched.setRelativePatternSupport(true);
        ws.setDidChangeWatchedFiles(didChangeWatched);
        SymbolCapabilities sym = new SymbolCapabilities();
        sym.setDynamicRegistration(true);
        sym.setSymbolKind(new SymbolKindCapabilities(Arrays.asList(SymbolKind.values())));
        ws.setSymbol(sym);
        ws.setExecuteCommand(new ExecuteCommandCapabilities(true));
        ws.setSemanticTokens(new SemanticTokensWorkspaceCapabilities(true));
        ws.setCodeLens(new CodeLensWorkspaceCapabilities(true));
        ws.setInlayHint(new InlayHintWorkspaceCapabilities(true));
        ws.setDiagnostics(new DiagnosticWorkspaceCapabilities(true));
        cap.setWorkspace(ws);

        TextDocumentClientCapabilities textDocument = new TextDocumentClientCapabilities();
        SynchronizationCapabilities sync = new SynchronizationCapabilities(true, true, true);
        sync.setDynamicRegistration(true);
        textDocument.setSynchronization(sync);

        PublishDiagnosticsCapabilities publishDiagnostics = new PublishDiagnosticsCapabilities();
        publishDiagnostics.setRelatedInformation(true);
        publishDiagnostics.setTagSupport(new DiagnosticsTagSupport(List.of(DiagnosticTag.Unnecessary, DiagnosticTag.Deprecated)));
        publishDiagnostics.setCodeDescriptionSupport(true);
        publishDiagnostics.setDataSupport(true);
        textDocument.setPublishDiagnostics(publishDiagnostics);

        CompletionCapabilities completion = new CompletionCapabilities();
        completion.setDynamicRegistration(true);
        completion.setContextSupport(true);
        CompletionItemCapabilities compItem = new CompletionItemCapabilities(false);
        compItem.setCommitCharactersSupport(true);
        compItem.setDocumentationFormat(List.of(MarkupKind.MARKDOWN, MarkupKind.PLAINTEXT));
        compItem.setDeprecatedSupport(true);
        compItem.setPreselectSupport(true);
        compItem.setResolveSupport(new CompletionItemResolveSupportCapabilities(List.of("documentation", "detail", "additionalTextEdits")));
        compItem.setLabelDetailsSupport(true);
        completion.setCompletionItem(compItem);
        /** the enum is the range: a hardcoded 1..n silently declines support for any kind lsp4j adds */
        completion.setCompletionItemKind(new CompletionItemKindCapabilities(Arrays.asList(CompletionItemKind.values())));
        textDocument.setCompletion(completion);
        textDocument.setHover(new HoverCapabilities(List.of(MarkupKind.MARKDOWN, MarkupKind.PLAINTEXT), true));

        SignatureHelpCapabilities signatureHelp = new SignatureHelpCapabilities();
        signatureHelp.setDynamicRegistration(true);
        SignatureInformationCapabilities sigInfo = new SignatureInformationCapabilities(List.of(MarkupKind.MARKDOWN, MarkupKind.PLAINTEXT));
        sigInfo.setParameterInformation(new ParameterInformationCapabilities(true));
        sigInfo.setActiveParameterSupport(true);
        signatureHelp.setSignatureInformation(sigInfo);
        textDocument.setSignatureHelp(signatureHelp);
        textDocument.setDefinition(new DefinitionCapabilities(true, true));
        textDocument.setTypeDefinition(new TypeDefinitionCapabilities(true, true));
        textDocument.setImplementation(new ImplementationCapabilities(true, true));
        textDocument.setReferences(new ReferencesCapabilities(true));

        DocumentSymbolCapabilities documentSymbol = new DocumentSymbolCapabilities(true);
        documentSymbol.setSymbolKind(new SymbolKindCapabilities(Arrays.asList(SymbolKind.values())));
        documentSymbol.setHierarchicalDocumentSymbolSupport(true);
        documentSymbol.setLabelSupport(true);
        textDocument.setDocumentSymbol(documentSymbol);
        textDocument.setCodeAction(new CodeActionCapabilities(true));
        textDocument.setFormatting(new FormattingCapabilities(true));
        textDocument.setRangeFormatting(new RangeFormattingCapabilities(true));
        textDocument.setOnTypeFormatting(new OnTypeFormattingCapabilities(true));

        RenameCapabilities rename = new RenameCapabilities(true, true);
        rename.setHonorsChangeAnnotations(true);
        textDocument.setRename(rename);
        textDocument.setDeclaration(new DeclarationCapabilities(true, true));
        textDocument.setCallHierarchy(new CallHierarchyCapabilities(true));
        textDocument.setTypeHierarchy(new TypeHierarchyCapabilities(true));

        SemanticTokensCapabilities semanticTokens = new SemanticTokensCapabilities(true);
        semanticTokens.setTokenTypes(
                List.of(
                        "namespace",
                        "type",
                        "class",
                        "enum",
                        "interface",
                        "struct",
                        "typeParameter",
                        "parameter",
                        "variable",
                        "property",
                        "enumMember",
                        "event",
                        "function",
                        "method",
                        "macro",
                        "keyword",
                        "modifier",
                        "comment",
                        "string",
                        "number",
                        "regexp",
                        "operator",
                        "decorator"));
        semanticTokens.setTokenModifiers(
                List.of(
                        "declaration",
                        "definition",
                        "readonly",
                        "static",
                        "deprecated",
                        "abstract",
                        "async",
                        "modification",
                        "documentation",
                        "defaultLibrary"));
        semanticTokens.setFormats(List.of(TokenFormat.Relative));
        semanticTokens.setRequests(new SemanticTokensClientCapabilitiesRequests(new SemanticTokensClientCapabilitiesRequestsFull(true), true));
        textDocument.setSemanticTokens(semanticTokens);
        textDocument.setInlayHint(new InlayHintCapabilities(true));
        textDocument.setDiagnostic(new DiagnosticCapabilities(true));
        cap.setTextDocument(textDocument);

        GeneralClientCapabilities general = new GeneralClientCapabilities();
        general.setStaleRequestSupport(new StaleRequestCapabilities(true,
                List.of(
                        "textDocument/semanticTokens/full",
                        "textDocument/semanticTokens/range",
                        "textDocument/semanticTokens/full/delta")));
        general.setPositionEncodings(List.of(PositionEncodingKind.UTF16));
        cap.setGeneral(general);
        params.setCapabilities(cap);

        Map<String, Object> java = Maps.newHashMap();

        Map<String, Object> jdt = Maps.newHashMap();
        Map<String, Object> ls = Maps.newHashMap();
        ls.put("lombokSupport", Map.of("enabled", true));
        ls.put("protobufSupport", Map.of("enabled", true));
        ls.put("androidSupport", Map.of("enabled", true));
        ls.put("aspectjSupportEnabled", Map.of("enabled", true));
        ls.put("javac", Map.of("enabled", false));
        jdt.put("ls", ls);

        java.put("jdt", jdt);
        java.put("errors", Map.of("incompleteClasspath", Map.of("severity", "warning")));

        Map<String, Object> configuration = Maps.newHashMap();
        configuration.put("checkProjectSettingsExclusions", false);
        configuration.put("updateBuildConfiguration", "automatic");
        configuration.put("workspaceCacheLimit", 90);
        configuration.put("runtimes", List.of(runtime));

        Map<String, Object> mavenConfig = Maps.newHashMap();
        mavenConfig.put("notCoveredPluginExecutionSeverity", "warning");
        mavenConfig.put("defaultMojoExecutionAction", "ignore");
        mavenConfig.put("lifecycleMappings", null);
        if (Objects.nonNull(args.getMavenUserSettings())) {
            mavenConfig.put("userSettings", args.getMavenUserSettings().getAbsolutePath());
        }
        configuration.put("maven", mavenConfig);
        java.put("configuration", configuration);

        java.put("trace", Map.of("server", "verbose"));

        Map<String, Object> importOpts = Maps.newHashMap();

        /**
         * deliberately NOT offline, even though the userSettings above point m2e at a local repository the fork
         * already pinned. m2e resolves more than the fork does — plugin descriptors for lifecycle mapping, parents
         * reached before a POM's own <repositories> — and closing the network turned every one of those misses into
         * a workspace with no Java project, so every call-hierarchy query answered nothing while coverage and PMD
         * still looked correct. The pins hold anyway: that repository carries one timestamp per snapshot in freshly
         * written metadata, and updateSnapshots below stays false.
         */
        Map<String, Object> mavenImport = Maps.newHashMap();
        mavenImport.put("enabled", importerEnabled(BuildTool.MAVEN));
        mavenImport.put("offline", Map.of("enabled", false));
        mavenImport.put("disableTestClasspathFlag", false);
        importOpts.put("maven", mavenImport);

        importOpts.put("gradle", gradleImport(args, importerEnabled(BuildTool.GRADLE)));

        importOpts.put("exclusions", List.of(
                "**/node_modules/**",
                "**/.metadata/**",
                "**/archetype-resources/**",
                "**/META-INF/maven/**"));
        importOpts.put("generatesMetadataFilesAtProjectRoot", false);
        java.put("import", importOpts);

        java.put("maven", Map.of("downloadSources", false, "updateSnapshots", false));
        java.put("eclipse", Map.of("downloadSources", false));
        java.put("signatureHelp", Map.of("enabled", true, "description", Map.of("enabled", true)));

        java.put("referencesCodeLens", Map.of("enabled", true));
        java.put("implementationsCodeLens", "all");

        Map<String, Object> format = Maps.newHashMap();
        format.put("enabled", true);
        format.put("comments", Map.of("enabled", true));
        format.put("onType", Map.of("enabled", true));
        format.put("insertSpaces", true);
        format.put("tabSize", 4);
        java.put("format", format);

        java.put("saveActions", Map.of("organizeImports", false));

        Map<String, Object> project = Maps.newHashMap();
        project.put("referencedLibraries", List.of("lib/**/*.jar"));
        project.put("importOnFirstTimeStartup", "automatic");
        project.put("importHint", true);
        project.put("resourceFilters", List.of("node_modules", "\\.git"));
        project.put("encoding", "ignore");
        project.put("sourcePaths", List.of());
        project.put("outputPath", null);
        java.put("project", project);

        java.put("autobuild", Map.of("enabled", args.isAutoBuild()));
        java.put("maxConcurrentBuilds", Runtime.getRuntime().availableProcessors());
        java.put("selectionRange", Map.of("enabled", true));

        java.put("server", Map.of("launchMode", "Standard"));
        java.put("imports", Map.of("gradle", Map.of("wrapper", Map.of("checksums", List.of()))));
        java.put("typeHierarchy", Map.of("lazyLoad", false));
        java.put("templates", Map.of("fileHeader", List.of(), "typeComment", List.of()));
        java.put("symbols", Map.of("includeSourceMethodDeclarations", false));
        /**
         * Callers and references are searched in the sources of the workspace's projects only. With any other value, and on
         * a server older than 1.64.0 with every value, jdt.ls searches the callers in the library jars and the JDK too: a
         * caller there is outside the analysed project, and one class file JDT cannot resolve fails the search, as
         * scala-library 2.13's Ordering$$anon$1 did with its self-bounded type variable for every one-argument apply(..)
         * lookup (eclipse-jdt/eclipse.jdt.core#5561). The scope holds the test folders, so JdtCodeNavigation leaves the
         * tests out of the references itself.
         */
        java.put("search", Map.of("scope", "projectOnly"));
        /**
         * jdt.ls searches the text of decompiled classes unless it is told not to. Where it places a library's member there is
         * wrong for some (see LibraryOutline, which places them all), and only the review's questions read it: the analysis's
         * caller searches cover the project's sources.
         */
        java.put("references", Map.of("includeAccessors", true, "includeDecompiledSources", false));

        java.put("quickfix", Map.of("showAt", "line"));
        java.put("codeAction", Map.of("sortMembers", Map.of("avoidVolatileChanges", true)));
        java.put("inlayHints", Map.of("parameterNames", Map.of("enabled", "literals", "exclusions", List.of())));

        Map<String, Object> codeGeneration = Maps.newHashMap();
        codeGeneration.put("generateComments", false);
        codeGeneration.put("useBlocks", false);
        codeGeneration.put("insertionLocation", "lastMember");
        codeGeneration.put("addFinalForNewDeclaration", "none");

        codeGeneration.put("hashCodeEquals", Map.of("useJava7Objects", true, "useInstanceof", true, "generateComments", false));

        codeGeneration.put("toString", Map.of(
                "codeStyle", "STRING_CONCATENATION",
                "template", "${object.className} [${member.name()}=${member.value}, ${otherMembers}]",
                "skipNullValues", false,
                "listArrayContents", true,
                "limitElements", 0));
        java.put("codeGeneration", codeGeneration);

        /**
         * Null analysis is off: codiqo reads no diagnostic of it (publishDiagnostics only logs), and in "automatic" mode
         * jdt.ls, once its build jobs finish and before it ends the workspace's initialization, resolves the runtime
         * classpath of every Java project to look for the configured null annotation types. Through m2e that re-reads
         * each Maven project with its dependencies, online. A large multi-module project behind a remote registry took
         * eight and a half minutes to import in two CI runs; the four and a half minutes after jdt.ls's build jobs
         * finished passed without a line from it, and a thread dump inside them showed the initialization job, called
         * from this update, waiting on HTTP in MavenRuntimeClasspathProvider. Turned on again, the update returns, and
         * the review's lookups wait for the initialization to end.
         */
        java.put("compile", Map.of("nullAnalysis", Map.of("mode", "disabled")));

        java.put("sharedIndexes", Map.of("enabled", args.isJdtUseSharedIndex() ? "auto" : "off"));

        Map<String, Object> completions = Maps.newHashMap();
        completions.put("enabled", true);
        completions.put("overwrite", true);
        completions.put("favoriteStaticMembers",
                List.of(
                        "org.junit.Assert.*",
                        "org.junit.Assume.*",
                        "org.junit.jupiter.api.Assertions.*",
                        "org.junit.jupiter.api.Assumptions.*",
                        "org.junit.jupiter.api.DynamicContainer.*",
                        "org.junit.jupiter.api.DynamicTest.*",
                        "org.mockito.Mockito.*",
                        "org.mockito.ArgumentMatchers.*",
                        "org.mockito.Answers.*",
                        "org.assertj.core.api.Assertions.*"));
        completions.put("filteredTypes",
                List.of(
                        "java.awt.*",
                        "com.sun.*",
                        "sun.*",
                        "jdk.*",
                        "org.graalvm.*",
                        "io.micrometer.shaded.*"));
        completions.put("guessMethodArguments", "insertParameterNames");
        completions.put("importOrder", List.of("java", "javax", "org", "com"));
        completions.put("maxResults", 0);
        completions.put("postfix", Map.of("enabled", true));
        completions.put("chain", Map.of("enabled", false));
        completions.put("lazyResolveTextEdit", Map.of("enabled", true));
        completions.put("matchCase", "off");
        completions.put("collapseCompletionItems", false);
        java.put("completion", completions);

        java.put("foldingRange", Map.of("enabled", true));
        java.put("cleanup", Map.of("actionsOnSave", List.of()));
        java.put("recommendations", Map.of("dependency", Map.of("analytics", Map.of("show", true))));
        java.put("diagnostic", Map.of("filter", List.of()));
        java.put("silentNotification", false);
        java.put("showBuildStatusOnStart", Map.of("enabled", "notification"));
        java.put("help", Map.of("firstView", "auto", "showReleaseNotes", false, "collectErrorLog", true));

        java.put("test", Map.of("defaultConfig", StringUtils.EMPTY, "config", Map.of()));
        java.put("dependency", Map.of("showMembers", false, "syncWithFolderExplorer", true, "autoRefresh", true, "packagePresentation", "flat"));
        java.put("refactoring", Map.of("extract", Map.of("interface", Map.of("replace", true))));
        java.put("edit", Map.of("smartSemicolonDetection", Map.of("enabled", false), "validateAllOpenBuffersOnChanges", true));

        java.put("memberSortOrder", "T,SF,SI,SM,F,I,C,M");
        java.put("rename", Map.of("enabled", true));
        java.put("telemetry", Map.of("enabled", false));

        /**
         * Without classFileContentsSupport jdt.ls leaves out of a definition every place that lies in a class file (a JDK
         * or library class), since a client that cannot ask for its contents could not open it; the review's agents ask
         * for that code through java/classFileContents. The callers are the project's own either way (see
         * JdtLspProjectImporter.callHierarchyIncomingCalls).
         */
        Map<String, Serializable> toApply = Map.<String, Serializable>of("bundles", (Serializable) List.of(extensionBundle.toString()), "settings", (Serializable) Map.of("java", java),
                "extendedClientCapabilities", (Serializable) Map.of("classFileContentsSupport", true));
        params.setInitializationOptions(toApply);

        LanguageServer remoteProxy = launcher.getRemoteProxy();
        CompletableFuture<InitializeResult> task = remoteProxy.initialize(params);
        InitializeResult initResult = task.whenComplete((result, err) -> {
            if (Objects.nonNull(result)) {
                log.info("initialized project with server: %s", result.getServerInfo());
            } else {
                log.error(err.getMessage(), err);
            }
        }).get(args.getImportTimeout().getSeconds(), TimeUnit.SECONDS);

        /** the LSP spec requires this notification, and it is what makes JDT LS copy shared indexes */
        remoteProxy.initialized(new org.eclipse.lsp4j.InitializedParams());

        return initResult;
    }
    @Override
    public void telemetryEvent(Object object) {
        log.log(Level.DEBUG, "telemetry: " + object);
    }
    @Override
    public void publishDiagnostics(PublishDiagnosticsParams params) {
        /**
         * a failed project import arrives here as an Error diagnostic on the module POM, and it is the only
         * signal that the workspace has no Java model — at info level it stayed buried in millions of build
         * lines while every call-hierarchy query silently answered null and the analysis reported zero callers
         */
        params.getDiagnostics().forEach(diag -> log.log(
                DiagnosticSeverity.Error.equals(diag.getSeverity()) ? Level.WARN : Level.INFO,
                "[%s] L %s:%s - %s",
                diag.getSeverity(),
                diag.getRange().getStart().getLine(),
                diag.getRange().getStart().getCharacter(),
                diag.getMessage()));
    }
    @Override
    public void showMessage(MessageParams params) {
        log.info(params.toString());
    }
    @Override
    public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams params) {
        log.info("message request:" + params.getMessage());
        return CompletableFuture.completedFuture(null);
    }
    /**
     * The server's text is an argument, never the format: it names Java elements by keys such as {@code {key=La/B;}}, whose
     * brace the logger reads as a placeholder and fails on, which put a stack trace in the log instead of the message.
     */
    @Override
    public void logMessage(MessageParams params) {
        switch (params.getType()) {
            case Error: {
                log.error("%s", params.getMessage());
                break;
            }
            case Warning: {
                log.warn("%s", params.getMessage());
                break;
            }
            case Info: {
                log.info("%s", params.getMessage());
                break;
            }
            case Log: {
                log.log(Level.DEBUG, "%s", params.getMessage());
                break;
            }
            default: {
                throw new IllegalArgumentException("Unexpected value: " + params.getType());
            }
        }
    }
    @Override
    public CompletableFuture<Void> createProgress(WorkDoneProgressCreateParams params) {
        return CompletableFuture.completedFuture(null);
    }
    @Override
    public void notifyProgress(ProgressParams params) {
        log.log(Level.DEBUG, "progress: " + params);
    }
    @Override
    public CompletableFuture<Void> registerCapability(RegistrationParams params) {
        for (Registration reg : params.getRegistrations()) {
            log.info("registering capability: %s (method: %s)", reg.getId(), reg.getMethod());
        }
        return CompletableFuture.completedFuture(null);
    }
    @Override
    public CompletableFuture<Void> unregisterCapability(UnregistrationParams params) {
        for (Unregistration unreg : params.getUnregisterations()) {
            log.info("unregistering capability: %s (method: %s)", unreg.getId(), unreg.getMethod());
        }
        return CompletableFuture.completedFuture(null);
    }
    @Override
    public CompletableFuture<ShowDocumentResult> showDocument(ShowDocumentParams params) {
        log.info("show document: " + params.getUri());
        return CompletableFuture.completedFuture(new ShowDocumentResult(true));
    }
    @Override
    public void close() throws IOException {
        try {
            log.info("gracefully shutting down LSP client now ...");
            LanguageServer remoteProxy = launcher.getRemoteProxy();
            remoteProxy.shutdown().get(1, TimeUnit.MINUTES);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new IOException(err);
        } catch (ExecutionException err) {
            throw new IOException(err.getCause());
        } catch (TimeoutException err) {
            throw new IOException(err);
        } finally {
            release();
        }
    }
    /**
     * Stops listening and lets the client's threads end, without asking the server to shut down: a server that has
     * exited never answers, and the shutdown request waited out its whole minute.
     */
    public void release() {
        startListening.cancel(true);
        executor.shutdown();
    }
    private boolean importerEnabled(BuildTool importer) {
        BuildTool buildTool = args.getBuildTool();
        if (Objects.isNull(buildTool)) {
            return true;
        }
        return buildTool == importer;
    }
    /**
     * java.import.gradle: the import runs the build's own Gradle through its wrapper, on the JDK and with the toolchain
     * arguments that Gradle ran with in the build ({@link RunArgs#getGradleJavaHome()}). Run on the server's Java 25
     * instead, Gradle 8.14.1 failed to start ("Can't use Java 25 and Gradle 8.14.1 to import Gradle project"), no file
     * mapped to a project, and every caller count was zero. On Linux the server cannot find a fitting JDK by itself, as
     * JDK detection is off (see JdtLspProcess); on macOS it still registers the installed JDKs and picked one of them.
     */
    @VisibleForTesting
    public static Map<String, Object> gradleImport(RunArgs args, boolean enabled) {
        Map<String, Object> toReturn = Maps.newHashMap();
        toReturn.put("enabled", enabled);
        toReturn.put("wrapper", Map.of("enabled", true));
        toReturn.put("offline", Map.of("enabled", false));
        toReturn.put("annotationProcessing", Map.of("enabled", true));
        toReturn.put("arguments", args.getGradleArguments());
        Optional.ofNullable(args.getGradleJavaHome()).ifPresent(home -> toReturn.put("java", Map.of("home", home.getAbsolutePath())));
        return toReturn;
    }
}