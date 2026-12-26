package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.base.Joiner;
import com.google.common.collect.Lists;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import com.google.common.collect.Maps;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.model.AnalysisBuildFailureModel;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.CodeUnitModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.gradle.model.AnalysisRequest;
import io.codiqo.gradle.model.ModuleBuildData;
import io.codiqo.gradle.model.ModuleData;
import io.codiqo.submit.CommitBuildFailedException;
import io.codiqo.submit.ProjectHalts;
import io.codiqo.submit.SubmissionAssembly;
import io.codiqo.submit.auth.CredentialStore;
import io.codiqo.submit.outcome.BuildVerdict;
import io.codiqo.submit.outcome.CommitOutcome;
import io.codiqo.submit.outcome.CompileFailure;
import io.codiqo.submit.outcome.ModuleBuild;
import io.codiqo.util.DownloadFailedException;
import org.apache.commons.collections4.CollectionUtils;

/** a build-failed commit is routed as on Maven */
class AnalysisEngineDegradedTest {
    private static final SlfLogFactory LOGS = new SlfLogFactory();
    private static final Log LOG = LOGS.getLogger(AnalysisEngineDegradedTest.class);
    /** a call that should never be made fails here rather than reaching Codiqo's own API */
    private static final String UNREACHABLE_API = "http://127.0.0.1:1";
    private static final String PROJECT = "com.example:app";
    private static final String BUILD_FAILURE_DETAIL = "Execution failed for task ':compileJava'.";
    private static final String SOURCES = "src/main/java";
    private static final String APP_SOURCE = "app/src/main/java/p/app/App.java";
    private static final String OTHER_SOURCE = "other/src/main/java/p/other/Other.java";

    @TempDir
    Path tempDir;

    private Git git;
    private Repository repository;

    @BeforeEach
    void initRepo() throws Exception {
        git = Git.init().setInitialBranch("main").setDirectory(tempDir.toFile()).call();
        repository = new FileRepositoryBuilder().setGitDir(new File(tempDir.toFile(), ".git")).build();
    }
    @AfterEach
    void closeRepo() {
        repository.close();
        git.close();
    }
    /**
     * A tracked source directory the index cannot open fails the source-only index with an I/O error, the case the
     * fallback is for: the commit is scored from its diff, that is recorded in the build failure, and the whole-tree
     * module that only the index needed is not sent.
     */
    @Test
    void anUnreadableSourceTreeFallsBackToTheDiffAndRecordsIt() throws Exception {
        commit("src/main/java/b/B.java", "class B {}");
        commit("src/main/java/a/A.java", "class A {}");
        RevCommit broken = commit("src/main/java/a/A.java", "class A { void broken( }");

        AnalysisRequest request = request();
        RunArgs args = args(broken);

        Path unreadable = tempDir.resolve(Paths.get("src", "main", "java", "b"));
        Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(unreadable), "a user who can read any directory cannot make the index fail");

            AnalysisSubmissionModel submission = AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS)
                    .degradedSubmission(new BuildVerdict.Failed("build failed", AnalysisExcludeCategory.BUILD_FAILURE, BUILD_FAILURE_DETAIL, false, CompileFailure.none()))
                    .getSubmissionModel();

            AnalysisBuildFailureModel buildFailure = submission.getBuildFailure();
            assertEquals(AnalysisExcludeCategory.BUILD_FAILURE, buildFailure.getCategory());
            assertTrue(buildFailure.getDetail().startsWith(BUILD_FAILURE_DETAIL), "the build's own failure stays first: " + buildFailure.getDetail());
            assertTrue(Strings.CS.contains(buildFailure.getDetail(), SubmissionAssembly.DIFF_ONLY_FALLBACK_MARKER), buildFailure.getDetail());
            assertTrue(Strings.CS.contains(buildFailure.getDetail(), unreadable.toString()), "the root cause names what failed: " + buildFailure.getDetail());

            assertNotNull(submission.getProject(), "the project model is sent with a diff-only submission too");
            assertTrue(submission.getProject().getModules().isEmpty(), "without the module that stood for the whole tree");
        } finally {
            Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("rwx------"));
        }
    }
    /**
     * A failed build's source-only index leaves out the modules codiqo.excludeProjects names, as the full analysis does:
     * a changed file of one is still listed, with no code units, where the same run without the exclusion parses it.
     */
    @Test
    void aBrokenBuildLeavesOutTheModulesTheRunExcludes() throws Exception {
        commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int one() {\n        return 1;\n    }\n}\n");
        commit(OTHER_SOURCE, "package p.other;\n\nclass Other {\n    int one() {\n        return 1;\n    }\n}\n");
        Files.writeString(tempDir.resolve(OTHER_SOURCE), "package p.other;\n\nclass Other {\n    int one() {\n        return 1 + 1;\n    }\n}\n", StandardCharsets.UTF_8);
        git.add().addFilepattern(OTHER_SOURCE).call();
        RevCommit broken = commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int one() {\n        return 1 + 1;\n    }\n}\n");

        AnalysisRequest request = request();
        request.getModules().add(module("app"));
        request.getModules().add(module("other"));
        assertTrue(CollectionUtils.isNotEmpty(codeUnits(degraded(request, args(broken)), OTHER_SOURCE)), "without the exclusion the module's file is parsed");

        RunArgs excluding = args(broken);
        excluding.setExcludeProjects("other");
        AnalysisSubmissionModel submission = degraded(request, excluding);

        assertTrue(CollectionUtils.isNotEmpty(codeUnits(submission, APP_SOURCE)), "an analysed module's file keeps its code units");
        assertTrue(CollectionUtils.isEmpty(codeUnits(submission, OTHER_SOURCE)), "an excluded module's file is listed with no code units");
    }
    /**
     * A run told not to tolerate a broken build fails before the review starts, as on Maven. The credential store is
     * empty, so a review started first fails while it resolves the login, instead of on the build.
     */
    @Test
    void aBrokenBuildThatMustFailTheRunFailsItBeforeAnyReviewStarts() throws Exception {
        commit("src/main/java/a/A.java", "class A {}");
        RevCommit broken = commit("src/main/java/a/A.java", "class A { void broken( }");

        AnalysisRequest request = request();
        request.setAuthUrl("https://auth.invalid");
        RunArgs args = args(broken);
        args.setSkipOnBuildFailure(false);
        args.setReviewEnabled(true);

        String home = System.getProperty(CredentialStore.HOME_PROPERTY);
        System.setProperty(CredentialStore.HOME_PROPERTY, Files.createDirectory(tempDir.resolve("codiqo-home")).toString());
        try {
            CommitOutcome.Deferred deferred = assertInstanceOf(CommitOutcome.Deferred.class, AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS).run());

            CommitBuildFailedException err = assertInstanceOf(CommitBuildFailedException.class, deferred.getCause());
            assertTrue(Strings.CS.contains(err.getMessage(), BUILD_FAILURE_DETAIL), err.getMessage());
        } finally {
            if (Objects.isNull(home)) {
                System.clearProperty(CredentialStore.HOME_PROPERTY);
            } else {
                System.setProperty(CredentialStore.HOME_PROPERTY, home);
            }
        }
    }
    /** nothing analysable on a broken tree is excluded as such, as Maven does before its build, and fails no run */
    @Test
    void aCommitWithNothingAnalysableOnABrokenTreeIsExcludedForThat() throws Exception {
        List<String> calls = Lists.newCopyOnWriteArrayList();
        List<String> bodies = Lists.newCopyOnWriteArrayList();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects", exchange -> {
            calls.add(exchange.getRequestMethod() + StringUtils.SPACE + exchange.getRequestURI().getPath());
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();

        commit("src/main/java/a/A.java", "class A { void broken( }");
        RevCommit docs = commit("README.md", "# A");

        AnalysisRequest request = request();
        request.setApiUrl(String.format("http://127.0.0.1:%d", server.getAddress().getPort()));
        request.setApiKey("test-api-key");
        RunArgs args = args(docs);
        args.setSkipOnBuildFailure(false);
        try {
            assertInstanceOf(CommitOutcome.Excluded.class, AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS).run());
        } finally {
            server.stop(0);
        }

        assertEquals(List.of("PATCH /api/v1/projects/" + PROJECT + "/commits/" + docs.getName() + "/exclude"), calls, "the exclusion names the run's project");
        assertTrue(Strings.CS.contains(bodies.get(0), AnalysisExcludeCategory.NO_ANALYZABLE_DIFF.getValue()), bodies.get(0));
        assertTrue(Strings.CS.contains(bodies.get(0), "README.md"), "with the diff the backend records: " + bodies.get(0));
    }
    /**
     * A broken build nobody reviewed is excluded for it with its files and the driver-score statistics of its source, so
     * a later degraded re-score prices its real code volume rather than its config lines.
     */
    @Test
    void aBrokenBuildNobodyReviewedIsExcludedWithItsSourcesStatistics() throws Exception {
        List<String> bodies = Lists.newCopyOnWriteArrayList();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();

        commit("src/main/java/a/A.java", "package a;\n\nclass A {\n    int one() {\n        return 1;\n    }\n}\n");
        RevCommit broken = commit("src/main/java/a/A.java", "package a;\n\nclass A {\n    int one() {\n        return 1 + 1;\n    }\n}\n");

        AnalysisRequest request = request();
        request.setApiUrl(String.format("http://127.0.0.1:%d", server.getAddress().getPort()));
        request.setApiKey("test-api-key");
        RunArgs args = args(broken);
        args.setReviewEnabled(false);
        try {
            assertInstanceOf(CommitOutcome.Excluded.class, AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS).run());
        } finally {
            server.stop(0);
        }

        assertEquals(1, bodies.size());
        assertTrue(Strings.CS.contains(bodies.get(0), AnalysisExcludeCategory.BUILD_FAILURE.getValue()), bodies.get(0));
        assertTrue(Strings.CS.contains(bodies.get(0), "src/main/java/a/A.java"), "with its files: " + bodies.get(0));
        assertTrue(Strings.CS.contains(bodies.get(0), "driverScalers"), "with its source's driver-score statistics: " + bodies.get(0));
    }
    /**
     * A failed build sends the compile errors of its failed projects, read from javac's output as Gradle reported it, and
     * whether the commit's changes compiled wherever they are visible: a commit that changed only a project that built
     * can be held as one that inherited the break, while one that changed the project that failed cannot.
     */
    @Test
    void aBrokenBuildSendsItsCompileErrorsAndWhetherTheChangesCompiled() throws Exception {
        commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int run() {\n        return Api.missing();\n    }\n}\n");
        RevCommit elsewhere = commit(OTHER_SOURCE, "package p.other;\n\nclass Other {\n}\n");

        JsonNode sent = excluded(elsewhere, moduleBuilds());
        JsonNode error = sent.get("compileErrors").iterator().next();
        assertEquals(1, sent.get("compileErrors").size(), sent.toString());
        assertEquals(APP_SOURCE, error.get("path").asString());
        assertEquals(5, error.get("line").asInt());
        assertEquals("cannot find symbol\nsymbol:   method missing()\nlocation: class Api", error.get("message").asString());
        assertTrue(sent.get("changesCompiled").asBoolean(), "only a project that built sees the change: " + sent);

        RevCommit inTheFailedProject = commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int run() {\n        return Api.missing() + 1;\n    }\n}\n");
        JsonNode own = excluded(inTheFailedProject, moduleBuilds());
        assertEquals(1, own.get("compileErrors").size(), "the errors still go, for a later commit to be compared with: " + own);
        assertFalse(own.get("changesCompiled").asBoolean(), "the project that failed sees the change: " + own);
    }
    /**
     * A Gradle script can configure any project of its build wherever it lies ({@code project(':app') {}} in a leaf
     * project's script), so a change to one is seen by every project, the one that failed included, even when its own
     * project built and configures no subproject.
     */
    @Test
    void aChangeToAGradleScriptIsSeenByEveryProject() throws Exception {
        commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int run() {\n        return Api.missing();\n    }\n}\n");
        RevCommit script = commit("other/build.gradle", "project(':app') { configurations.implementation.dependencies.clear() }\n");

        assertFalse(excluded(script, moduleBuilds()).get("changesCompiled").asBoolean(), "seen by :app too, which failed");
    }
    /**
     * A project with subprojects configures them, so any file of it, its own sources included, is seen by every project,
     * the one that failed included, even when the project compiles code of its own and built. Seen by that project alone,
     * the same change counts as compiled.
     */
    @Test
    void aFileOfAProjectWithSubprojectsIsSeenByEveryProject() throws Exception {
        commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int run() {\n        return Api.missing();\n    }\n}\n");
        RevCommit file = commit(OTHER_SOURCE, "package p.other;\n\nclass Other {\n}\n");

        assertTrue(excluded(file, moduleBuilds()).get("changesCompiled").asBoolean(), "seen by :other alone, which built");

        List<ModuleBuildData> builds = moduleBuilds();
        builds.stream().filter(build -> ":other".equals(build.getId())).forEach(build -> build.setParent(true));
        assertFalse(excluded(file, builds).get("changesCompiled").asBoolean(), "seen by :app too, which failed");
    }
    /**
     * A source directory the build did not compile is a module of its own, and can be any path the project configured:
     * one whose real path cannot be read, a symbolic link to itself, counts as reading the whole work tree, so the
     * commit is excluded for its build, never failed on the analysis's side.
     */
    @Test
    void aModuleDirectoryWhoseRealPathCannotBeReadReadsTheWholeWorkTree() throws Exception {
        commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int run() {\n        return Api.missing();\n    }\n}\n");
        RevCommit elsewhere = commit(OTHER_SOURCE, "package p.other;\n\nclass Other {\n}\n");

        Path loop = tempDir.resolve("other/bench/link");
        Files.createDirectories(loop.getParent());
        Files.createSymbolicLink(loop, loop.getFileName());

        List<ModuleBuildData> builds = moduleBuilds();
        builds.add(moduleBuild(loop.toString(), loop, false, ModuleBuild.Result.NOT_BUILT, List.of()));
        JsonNode sent = excluded(elsewhere, builds);
        assertEquals(1, sent.get("compileErrors").size(), sent.toString());
        assertFalse(sent.get("changesCompiled").asBoolean(), "the uncompiled directory may hold the change: " + sent);
    }
    /**
     * A run that does not tolerate a broken build fails on it, and reads none of its compile errors, as on Maven: a file
     * they name that cannot be read would otherwise turn the author's failure into one on codiqo's side.
     */
    @Test
    void aBuildThatIsNotToleratedReadsNoCompileErrors() throws Exception {
        commit(APP_SOURCE, "package p.app;\n\nclass App {\n    int run() {\n        return Api.missing();\n    }\n}\n");
        RevCommit elsewhere = commit(OTHER_SOURCE, "package p.other;\n\nclass Other {\n}\n");

        AnalysisRequest request = request();
        request.setModuleBuilds(moduleBuilds());
        RunArgs args = args(elsewhere);
        args.setSkipOnBuildFailure(false);
        BuildVerdict.Failed failed = assertInstanceOf(BuildVerdict.Failed.class, new GradleCommitBuild(request, args, LOGS).compile());
        assertTrue(failed.getCompileFailure().getErrors().isEmpty(), failed.getCompileFailure().toString());

        args.setSkipOnBuildFailure(true);
        BuildVerdict.Failed tolerated = assertInstanceOf(BuildVerdict.Failed.class, new GradleCommitBuild(request, args, LOGS).compile());
        assertEquals(1, tolerated.getCompileFailure().getErrors().size(), "the same build, tolerated, sends them");
    }
    /** a lombok that could not be downloaded leaves the project to its next run, one no repository has halts it */
    @Test
    void onlyALombokNoRepositoryHasHaltsTheProject() throws Exception {
        RevCommit commit = commit(APP_SOURCE, "package p.app;\n\nclass App {\n}\n");
        AnalysisRequest request = request();
        request.setBuildFailureDetail(null);
        request.setLombokAgentError("codiqo could not resolve lombok");

        GradleCommitBuild build = new GradleCommitBuild(request, args(commit), LOGS);
        assertTrue(ProjectHalts.haltsNothing(assertThrows(DownloadFailedException.class, build::compile)));

        request.setLombokAgentMissing(true);
        assertFalse(ProjectHalts.haltsNothing(assertThrows(IllegalStateException.class, build::compile)));
    }
    /** a build whose projects were not read, as when a classpath did not resolve, sends no compile errors */
    @Test
    void aBrokenBuildWithoutItsProjectsSendsNoCompileErrors() throws Exception {
        RevCommit broken = commit(APP_SOURCE, "package p.app;\n\nclass App {\n}\n");

        JsonNode sent = excluded(broken, List.of());
        JsonNode errors = sent.get("compileErrors");
        assertTrue(Objects.isNull(errors) || errors.isEmpty(), sent.toString());
        assertFalse(sent.get("changesCompiled").asBoolean(), sent.toString());
    }
    /** a download the build could not make is the environment's failure, and the commit is excluded for it as such */
    @Test
    void aDownloadTheBuildCouldNotMakeExcludesTheCommitAsTheEnvironments() throws Exception {
        List<String> bodies = Lists.newCopyOnWriteArrayList();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();

        commit("src/main/java/a/A.java", "class A {}");
        RevCommit commit = commit("src/main/java/a/A.java", "class A { int a; }");

        AnalysisRequest request = request();
        request.setBuildFailureCategory(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE);
        request.setApiUrl(String.format("http://127.0.0.1:%d", server.getAddress().getPort()));
        request.setApiKey("test-api-key");
        try {
            RunArgs args = args(commit);
            assertInstanceOf(CommitOutcome.Excluded.class, AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS).run());
        } finally {
            server.stop(0);
        }

        assertEquals(1, bodies.size());
        assertTrue(Strings.CS.contains(bodies.get(0), AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE.getValue()), bodies.get(0));
    }
    /** a compiler that crashed is the toolchain's failure, not the commit's: the project is halted, as on Maven */
    @Test
    void aCompilerCrashHaltsTheProject() throws Exception {
        commit("src/main/java/a/A.java", "class A {}");
        RevCommit commit = commit("src/main/java/a/A.java", "class A { int a; }");

        AnalysisRequest request = request();
        request.setCompilerCrash("App.java:4: error: An unhandled exception was thrown by the Error Prone static analysis plugin.");

        RunArgs args = args(commit);
        CommitOutcome.Halted halted = assertInstanceOf(CommitOutcome.Halted.class, AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS).run());

        assertTrue(Strings.CS.contains(halted.getCause().getMessage(), "An unhandled exception was thrown by the Error Prone static analysis plugin"), halted.getCause().getMessage());
    }
    /** the body of the exclusion a run without a review sends for the commit's broken build */
    private JsonNode excluded(RevCommit commit, List<ModuleBuildData> moduleBuilds) throws Exception {
        AnalysisRequest request = request();
        request.setApiKey("test-api-key");
        request.setModuleBuilds(moduleBuilds);
        RunArgs args = args(commit);

        List<String> bodies = Lists.newCopyOnWriteArrayList();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            request.setApiUrl(String.format("http://127.0.0.1:%d", server.getAddress().getPort()));
            assertInstanceOf(CommitOutcome.Excluded.class, AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS).run());
        } finally {
            server.stop(0);
        }

        assertEquals(1, bodies.size());
        return new ObjectMapper().readTree(bodies.iterator().next());
    }
    /** the root, which compiles nothing, the app project javac failed in, and another project that built */
    private List<ModuleBuildData> moduleBuilds() {
        String output = Joiner.on(StringUtils.LF).join(
                "Compilation failed; see the compiler output below.",
                tempDir.resolve(APP_SOURCE) + ":5: error: cannot find symbol",
                "        return Api.missing();",
                "                  ^",
                "  symbol:   method missing()",
                "  location: class Api",
                "1 error");
        return Lists.newArrayList(
                moduleBuild(":", tempDir, true, ModuleBuild.Result.NOT_BUILT, List.of()),
                moduleBuild(":app", tempDir.resolve("app"), false, ModuleBuild.Result.FAILED, List.of(output)),
                moduleBuild(":other", tempDir.resolve("other"), false, ModuleBuild.Result.SUCCEEDED, List.of()));
    }
    /** a project that compiles nothing of its own is the root here, whose build script configures the others */
    private static ModuleBuildData moduleBuild(String id, Path directory, boolean root, ModuleBuild.Result result, List<String> compilerOutputs) {
        ModuleBuildData toReturn = new ModuleBuildData();
        toReturn.setId(id);
        toReturn.setBaseDirectory(directory.toString());
        toReturn.setAggregator(root);
        toReturn.setParent(root);
        toReturn.setResult(result);
        toReturn.setInputs(List.of(directory.resolve(SOURCES).toString()));
        toReturn.setCompilerOutputs(compilerOutputs);
        return toReturn;
    }
    private static AnalysisSubmissionModel degraded(AnalysisRequest request, RunArgs args) throws Exception {
        return AnalysisEngine.commitRun(request, AnalysisEngine.server(request, args, LOG), args, LOGS)
                .degradedSubmission(new BuildVerdict.Failed("build failed", AnalysisExcludeCategory.BUILD_FAILURE, BUILD_FAILURE_DETAIL, false, CompileFailure.none()))
                .getSubmissionModel();
    }
    /** a leaf project of the build, as the collector reads it from Gradle's model */
    private ModuleData module(String name) {
        ModuleData toReturn = new ModuleData();
        toReturn.setId(":" + name);
        toReturn.setGroupId("com.example");
        toReturn.setArtifactId(name);
        toReturn.setBaseDirectory(tempDir.resolve(name).toString());
        return toReturn;
    }
    private static List<CodeUnitModel> codeUnits(AnalysisSubmissionModel submission, String path) {
        return Maps.uniqueIndex(submission.getFiles(), FileChangeModel::getPath).get(path).getCodeUnits();
    }
    private static AnalysisRequest request() {
        AnalysisRequest toReturn = new AnalysisRequest();
        toReturn.setRootPath(":");
        toReturn.setRootCode(PROJECT);
        toReturn.setRootName("app");
        toReturn.setApiUrl(UNREACHABLE_API);
        toReturn.setResourceUrl(RunArgs.DEFAULT_RESOURCE_URL);
        toReturn.setBuildFailureDetail(BUILD_FAILURE_DETAIL);
        toReturn.setBuildFailureCategory(AnalysisExcludeCategory.BUILD_FAILURE);
        return toReturn;
    }
    private RunArgs args(RevCommit commit) {
        RunArgs toReturn = new RunArgs();
        toReturn.setGit(repository);
        toReturn.setCommitId(commit.getName());
        toReturn.setReviewEnabled(false);
        toReturn.setConnectTimeout(Duration.ofSeconds(5));
        toReturn.setReadTimeout(Duration.ofSeconds(5));
        return toReturn;
    }
    private RevCommit commit(String path, String content) throws Exception {
        Path file = tempDir.resolve(Paths.get(path));
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        git.add().addFilepattern(path).call();
        return git.commit().setMessage("change " + path).setSign(false).call();
    }
}
