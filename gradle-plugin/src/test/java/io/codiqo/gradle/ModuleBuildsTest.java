package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.gradle.api.Action;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.Project;
import org.gradle.api.ProjectState;
import org.gradle.api.Task;
import org.gradle.api.execution.TaskExecutionGraph;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.ProjectLayout;
import org.gradle.api.file.SourceDirectorySet;
import org.gradle.api.initialization.IncludedBuild;
import org.gradle.api.internal.TaskInputsInternal;
import org.gradle.api.internal.tasks.TaskStateInternal;
import org.gradle.api.invocation.Gradle;
import org.gradle.api.logging.Logger;
import org.gradle.api.plugins.ExtensionContainer;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.plugins.quality.Checkstyle;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.SourceSetOutput;
import org.gradle.api.tasks.TaskDependency;
import org.gradle.api.tasks.TaskCollection;
import org.gradle.api.tasks.TaskContainer;
import org.gradle.api.tasks.TaskExecutionException;
import org.gradle.api.tasks.bundling.Zip;
import org.gradle.api.tasks.compile.AbstractCompile;
import org.gradle.api.tasks.util.PatternFilterable;
import org.gradle.api.tasks.compile.CompileOptions;
import org.gradle.api.tasks.compile.GroovyCompile;
import org.gradle.api.tasks.compile.GroovyCompileOptions;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.testing.jacoco.tasks.JacocoReport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.gradle.model.ModuleBuildData;
import io.codiqo.submit.outcome.ModuleBuild;

/**
 * How each project built, read from mocked task states the way Gradle sets them: {@code executed} once a task ran or
 * was skipped, {@code skipped} for every outcome but one that ran its actions, {@code upToDate} for one up to date or
 * taken from the cache, {@code noSource} for one without source, and a failure.
 */
class ModuleBuildsTest {
    private static final String OUTPUT = "Compilation failed; see the compiler output below.";

    private final Map<String, Project> projects = Maps.newLinkedHashMap();

    @TempDir
    File workTree;

    private Project root;
    private Gradle gradle;

    @BeforeEach
    void createRoot() {
        root = project(":", workTree, false, List.of());
        gradle = mock(Gradle.class);
        when(root.getGradle()).thenReturn(gradle);
    }
    @Test
    void aProjectBuiltWhenEachOfItsCompileTasksRanOrNeededNot() {
        Task compile = javaCompile(state(true, false, false, false, null), true);
        Task upToDate = javaCompile(state(true, true, true, false, null), true);
        Task noSource = javaCompile(state(true, true, false, true, null), true);
        Task lifecycle = task(state(true, true, true, false, null));
        assertEquals(ModuleBuild.Result.SUCCEEDED, ModuleBuilds.result(List.of(compile, upToDate, noSource, lifecycle), List.of(compile, upToDate, noSource)));
    }
    @Test
    void aFailedTaskFailsItsProjectAndATaskThatNeverRanLeavesItUnbuilt() {
        Task failed = javaCompile(state(true, false, false, false, new IllegalStateException()), true);
        assertEquals(ModuleBuild.Result.FAILED, ModuleBuilds.result(List.of(failed), List.of(failed)));

        Task notRun = javaCompile(state(false, false, false, false, null), true);
        assertEquals(ModuleBuild.Result.NOT_BUILT, ModuleBuilds.result(List.of(notRun), List.of(notRun)));
        assertEquals(ModuleBuild.Result.NOT_BUILT, ModuleBuilds.result(List.of(), List.of()));
    }
    /**
     * Only the tasks that compile tell whether a project's code was checked: a report that never ran, because the test it
     * follows hit codiqo's timeout, leaves a project whose code compiled built.
     */
    @Test
    void onlyTheTasksThatCompileTellWhetherTheCodeWasChecked() {
        Task compile = javaCompile(state(true, false, false, false, null), true);
        Task report = task(state(false, false, false, false, null));
        assertEquals(ModuleBuild.Result.SUCCEEDED, ModuleBuilds.result(List.of(compile, report), List.of(compile)));
        assertEquals(ModuleBuild.Result.NOT_BUILT, ModuleBuilds.result(List.of(report), List.of()), "no task of it compiles");
    }
    /**
     * A compilation told not to fail, Java's or Groovy's, or one a condition skipped, whatever its language, proves nothing
     * compiled, while one that ran with nothing to recompile, as Gradle's incremental compiler reports, did. A helper that
     * takes no source tree, Kotlin's configuration check, is skipped on every healthy build and proves nothing either way.
     */
    @Test
    void aCompilationThatCouldNotFailLeavesItsProjectUnchecked() {
        Task lenient = javaCompile(state(true, false, false, false, null), false);
        assertEquals(ModuleBuild.Result.UNCHECKED, ModuleBuilds.result(List.of(lenient), List.of(lenient)));
        Task skipped = javaCompile(state(true, true, false, false, null), true);
        assertEquals(ModuleBuild.Result.UNCHECKED, ModuleBuilds.result(List.of(skipped), List.of(skipped)));
        Task ran = javaCompile(state(true, false, false, false, null), true);
        assertEquals(ModuleBuild.Result.SUCCEEDED, ModuleBuilds.result(List.of(ran), List.of(ran)), "it ran");

        TaskStateInternal conditionSkipped = state(true, true, false, false, null);
        Task kotlin = mock(Task.class, withSettings().extraInterfaces(PatternFilterable.class));
        when(kotlin.getState()).thenReturn(conditionSkipped);
        assertEquals(ModuleBuild.Result.UNCHECKED, ModuleBuilds.result(List.of(kotlin), List.of(kotlin)), "a Kotlin compilation a condition skipped");
        Task check = task(state(true, true, false, false, null));
        assertEquals(ModuleBuild.Result.SUCCEEDED, ModuleBuilds.result(List.of(ran, check), List.of(ran, check)), "a configuration check with no error to report");

        GroovyCompile groovy = mock(GroovyCompile.class);
        TaskStateInternal state = state(true, false, false, false, null);
        when(groovy.getState()).thenReturn(state);
        GroovyCompileOptions groovyOptions = mock(GroovyCompileOptions.class);
        when(groovy.getGroovyOptions()).thenReturn(groovyOptions);
        CompileOptions options = mock(CompileOptions.class);
        when(options.isFailOnError()).thenReturn(true);
        when(groovy.getOptions()).thenReturn(options);
        assertEquals(ModuleBuild.Result.UNCHECKED, ModuleBuilds.result(List.of(groovy), List.of(groovy)), "groovyOptions.failOnError is off");

        when(groovyOptions.isFailOnError()).thenReturn(true);
        assertEquals(ModuleBuild.Result.SUCCEEDED, ModuleBuilds.result(List.of(groovy), List.of(groovy)));
    }
    @Test
    void aFailedJavaCompileGivesJavacsOutputAndAnyOtherFailureNone() {
        Task compile = javaCompile(state(true, false, false, false, new TaskExecutionException(mock(Task.class), new CompilationFailedException(OUTPUT))), true);
        assertEquals(List.of(OUTPUT), ModuleBuilds.compilerOutputs(List.of(compile, task(state(true, false, false, false, null)))));

        Task processor = javaCompile(state(true, false, false, false, new IllegalArgumentException("Annotation processor 'p.Nope' not found")), true);
        assertEquals(List.of(), ModuleBuilds.compilerOutputs(List.of(compile, processor)), "an error that is no compile error leaves every output unread");
        assertEquals(List.of(), ModuleBuilds.compilerOutputs(List.of(task(state(true, false, false, false, new CompilationFailedException(OUTPUT))))),
                "only javac's output is read");
    }
    /**
     * A Checkstyle violation fails its project, and leaves the build's errors unread: the build did not fail on compile
     * errors alone, so a commit that added the violation is never held as an inherited break. A failed coverage report,
     * which reads the tests codiqo runs and caps, fails nothing, as it fails no build.
     */
    @Test
    void aFailedCheckFailsItsProjectWhileAReportOfTheTestRunsDoesNot() {
        Task compile = javaCompile(state(true, false, false, false, null), true);
        Task checkstyle = mock(Checkstyle.class);
        TaskStateInternal violations = state(true, false, false, false, new IllegalStateException("Checkstyle rule violations were found."));
        when(checkstyle.getState()).thenReturn(violations);
        assertEquals(ModuleBuild.Result.FAILED, ModuleBuilds.result(List.of(compile, checkstyle), List.of(compile)));

        Task failedCompile = javaCompile(state(true, false, false, false, new TaskExecutionException(mock(Task.class), new CompilationFailedException(OUTPUT))), true);
        assertEquals(List.of(), ModuleBuilds.compilerOutputs(List.of(failedCompile, checkstyle)));

        Task report = mock(JacocoReport.class);
        TaskStateInternal unreadable = state(true, false, false, false, new IllegalStateException("Unable to read execution data file"));
        when(report.getState()).thenReturn(unreadable);
        assertEquals(ModuleBuild.Result.SUCCEEDED, ModuleBuilds.result(List.of(compile, report), List.of(compile)));
        assertEquals(List.of(OUTPUT), ModuleBuilds.compilerOutputs(List.of(failedCompile, report)));
    }
    /**
     * The tasks after a Test task never run under --continue when the test hit codiqo's timeout, and a project whose code
     * compiled is not one the build never reached for that, while a compilation that waits for another project's test
     * still counts. A project's dependants are the projects whose tasks depend on its tasks, and it reads the directory of
     * every file of another project a task of it declares. A project with subprojects configures them, a project without
     * a JVM plugin that runs only lifecycle tasks and reports compiles nothing of its own, one that runs another task with
     * work of its own may, and a source set the build does not compile is a module of its own that was never built.
     */
    @Test
    void planReadsEachProjectFromTheTaskGraph() {
        Task appCompile = javaCompile(state(true, false, false, false, null), true);
        Task webCompile = javaCompile(state(false, false, false, false, null), true);
        Task jmhCompile = javaCompile(state(false, false, false, false, null), true);

        Project platform = project(":platform", new File(workTree, "platform"), true, List.of());
        Project app = project(":platform:app", new File(workTree, "platform/app"), true,
                List.of(sourceSet(new File(workTree, "platform/app/src/main/java"), Set.of(appCompile))));
        Project web = project(":web", new File(workTree, "web"), true,
                List.of(sourceSet(new File(workTree, "web/src/main/java"), Set.of(webCompile)), sourceSet(new File(workTree, "web/src/jmh/java"), Set.of(jmhCompile))));
        Project frontend = project(":frontend", new File(workTree, "frontend"), false, List.of());
        when(platform.getSubprojects()).thenReturn(Set.of(app));
        when(root.getSubprojects()).thenReturn(Set.of(platform, web, frontend));
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        in(appCompile, app, "compileJava");
        Task appClasses = in(task(state(true, true, false, false, null)), app, "classes");
        TaskStateInternal timedOut = state(true, false, false, false, new IllegalStateException("timed out"));
        Task appTest = mock(org.gradle.api.tasks.testing.Test.class);
        when(appTest.getState()).thenReturn(timedOut);
        in(appTest, app, "test");
        Task appCheck = in(task(state(false, false, false, false, null)), app, "check");
        in(webCompile, web, "compileJava");
        in(jmhCompile, web, "compileJmhJava");
        File spec = new File(workTree, "platform/app/src/main/resources/api.yaml");
        Task bundle = reading(in(withActions(task(state(true, false, false, false, null))), frontend, "bundle"),
                spec, new File(workTree, "platform/app/build/libs/app.jar"), new File("/home/u/.gradle/caches/lib.jar"), new File(workTree, "frontend/src/index.ts"));
        TaskStateInternal notRun = state(false, false, false, false, null);
        Task rootReport = withActions(mock(JacocoReport.class));
        when(rootReport.getState()).thenReturn(notRun);
        in(rootReport, root, "report");
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");

        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(appCompile, appClasses, appTest, appCheck, webCompile, bundle, rootReport, analysis));
        when(graph.getDependencies(appCompile)).thenReturn(Set.of());
        when(graph.getDependencies(appTest)).thenReturn(Set.of(appCompile));
        when(graph.getDependencies(appCheck)).thenReturn(Set.of(appTest));
        when(graph.getDependencies(webCompile)).thenReturn(Set.of(appCompile, appTest));
        when(graph.getDependencies(analysis)).thenReturn(Set.of());

        Map<String, ModuleBuildData> builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        ModuleBuildData rootBuild = builds.get(":");
        assertTrue(rootBuild.isAggregator());
        assertTrue(rootBuild.isParent());
        assertEquals(ModuleBuild.Result.NOT_BUILT, rootBuild.getResult(), "it runs only a report, and the analysis is no task of its build");

        ModuleBuildData frontendBuild = builds.get(":frontend");
        assertFalse(frontendBuild.isAggregator(), "its bundle task may compile");
        assertFalse(frontendBuild.isParent(), "it has no subprojects, and its build script is build logic wherever it lies");
        assertEquals(ModuleBuild.Result.SUCCEEDED, frontendBuild.getResult());
        assertEquals(List.of(spec.getParent()), frontendBuild.getInputs(),
                "the directory of a file of another project, none of a build directory, a dependency or its own");

        ModuleBuildData platformBuild = builds.get(":platform");
        assertTrue(platformBuild.isAggregator(), "it applies a JVM plugin, and the build schedules nothing of it");
        assertTrue(platformBuild.isParent(), "its build script configures :platform:app");

        ModuleBuildData appBuild = builds.get(":platform:app");
        assertFalse(appBuild.isParent());
        assertEquals(ModuleBuild.Result.SUCCEEDED, appBuild.getResult(), "its test and the check after it count for nothing");
        assertEquals(List.of(":web"), appBuild.getDownstream());
        assertEquals(List.of(new File(workTree, "platform/app/src/main/java").getAbsolutePath()), appBuild.getInputs());

        ModuleBuildData webBuild = builds.get(":web");
        assertEquals(ModuleBuild.Result.NOT_BUILT, webBuild.getResult(), "its compilation waited for a test that did not finish");
        assertEquals(List.of(new File(workTree, "web/src/main/java").getAbsolutePath()), webBuild.getInputs(), "its jmh source set is not compiled");

        String jmh = new File(workTree, "web/src/jmh/java").getAbsolutePath();
        ModuleBuildData jmhBuild = builds.get(jmh);
        assertEquals(jmh, jmhBuild.getBaseDirectory(), "the deepest module directory of the files no task compiled");
        assertEquals(ModuleBuild.Result.NOT_BUILT, jmhBuild.getResult());
        assertFalse(jmhBuild.isAggregator());
    }
    /**
     * A task that ran reads the directory of a deeper file of another project, a file directly in a project's directory
     * alone, a directory alone, and a directory holding other projects whole; the files of a project with subprojects are
     * seen by every project already. A task that never ran is not asked, and one whose inputs cannot be read could read
     * anything. A JVM compile task no source set owns compiles the project's code too, and its project was not built when
     * it never ran.
     */
    @Test
    void aProjectReadsWhatItsTasksThatRanDeclare() throws IOException {
        Task compile = javaCompile(state(true, false, false, false, null), true);
        Task stubs = javaCompile(state(false, false, false, false, null), true);
        Project app = project(":app", new File(workTree, "app"), true, List.of(sourceSet(new File(workTree, "app/src/main/java"), Set.of(compile))));
        Project schema = project(":schema", new File(workTree, "schema"), false, List.of());
        Project client = project(":client", new File(workTree, "client"), false, List.of());
        Project tool = project(":tool", new File(workTree, "tool"), false, List.of());
        when(root.getSubprojects()).thenReturn(Set.of(app, schema, client, tool));
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        in(compile, app, "compileJava");
        in(stubs, app, "compileApiStubs");
        File model = new File(workTree, "schema/src/main/resources/model.json");
        File specs = new File(workTree, "schema/src/main/specs");
        FileUtils.forceMkdir(specs);
        File readme = new File(workTree, "schema/README.md");
        Task generate = reading(in(withActions(task(state(true, false, false, false, null))), client, "generateModels"),
                model, specs, readme, new File(workTree, "LICENSE"), workTree, new File(workTree, "schema/build/generated/model.java"));
        Task neverRan = in(withActions(task(state(false, false, false, false, null))), client, "lint");
        unreadable(neverRan);
        Task broken = in(withActions(task(state(true, false, false, false, null))), tool, "bundle");
        unreadable(broken);
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(compile, stubs, generate, neverRan, broken, analysis));

        Map<String, ModuleBuildData> builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        assertEquals(ModuleBuild.Result.NOT_BUILT, builds.get(":app").getResult(), "its stub compilation never ran");
        assertEquals(Set.of(model.getParent(), specs.getPath(), readme.getPath(), workTree.getPath()), Set.copyOf(builds.get(":client").getInputs()));
        assertEquals(List.of(workTree.getPath()), builds.get(":tool").getInputs());
    }
    /**
     * An included build's plugins apply to any project wherever it lies, and its classes are no Gradle script a name can
     * tell: it is a module that configures every project and compiles nothing of the build's own.
     */
    @Test
    void anIncludedBuildConfiguresEveryProject() {
        project(":app", new File(workTree, "app"), true, List.of());
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));
        File conventions = new File(workTree, "app/conventions");
        IncludedBuild included = mock(IncludedBuild.class);
        when(included.getProjectDir()).thenReturn(conventions);
        when(gradle.getIncludedBuilds()).thenReturn(List.of(included));

        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(analysis));

        ModuleBuildData build = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId)
                .get(conventions.getAbsolutePath());
        assertTrue(build.isParent());
        assertTrue(build.isAggregator());
        assertEquals(ModuleBuild.Result.NOT_BUILT, build.getResult());
    }
    /**
     * A build step of another kind in a JVM project, a frontend build, builds code too, and its project was not built when
     * it never ran; one that waits for a test run does not count, since it does not run when a test hits codiqo's
     * timeout, and neither does one that waits for the JaCoCo report, which Gradle orders after the test without
     * depending on it and which fails on the coverage file a killed test JVM left cut. A JVM compile task the build does
     * not schedule and no source set owns, an Android variant the build leaves out, leaves code unchecked.
     */
    @Test
    void everyBuildStepOfAJvmProjectCounts() {
        Task compile = javaCompile(state(true, false, false, false, null), true);
        Project web = project(":web", new File(workTree, "web"), true, List.of(sourceSet(new File(workTree, "web/src/main/java"), Set.of(compile))));
        Task compileOther = javaCompile(state(true, false, false, false, null), true);
        Project android = project(":android", new File(workTree, "android"), true, List.of());
        when(android.getTasks().withType(AbstractCompile.class).getNames()).thenReturn(Sets.newTreeSet(Set.of("compileDebugJavaWithJavac", "compileReleaseJavaWithJavac")));
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        in(compile, web, "compileJava");
        Task npm = in(withActions(task(state(false, false, false, false, null))), web, "npmBuild");
        TaskStateInternal cutShort = state(true, false, false, false, new IllegalStateException("timed out"));
        Task test = mock(org.gradle.api.tasks.testing.Test.class);
        when(test.getState()).thenReturn(cutShort);
        in(test, web, "test");
        Task publish = in(withActions(task(state(false, false, false, false, null))), web, "publishCoverage");
        Task report = mock(JacocoReport.class);
        TaskStateInternal unreadable = state(true, false, false, false, new IllegalStateException("Unable to read execution data file"));
        when(report.getState()).thenReturn(unreadable);
        in(report, web, "jacocoTestReport");
        Task badge = in(withActions(task(state(false, false, false, false, null))), web, "coverageBadge");
        in(compileOther, android, "compileDebugJavaWithJavac");
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(compile, npm, test, publish, report, badge, compileOther, analysis));
        when(graph.getDependencies(publish)).thenReturn(Set.of(test));
        when(graph.getDependencies(badge)).thenReturn(Set.of(report));

        Map<String, ModuleBuildData> builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        assertEquals(ModuleBuild.Result.NOT_BUILT, builds.get(":web").getResult(), "its frontend build never ran");
        assertEquals(ModuleBuild.Result.UNCHECKED, builds.get(":android").getResult(), "its release variant was not compiled");

        TaskStateInternal ran = state(true, false, false, false, null);
        when(npm.getState()).thenReturn(ran);
        builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        assertEquals(ModuleBuild.Result.SUCCEEDED, builds.get(":web").getResult(), "the coverage upload and the badge wait for the test run, and the report's failure counts for nothing");
    }
    /**
     * A project the build does not reach compiles nothing of its own only when nothing of it is left to compile: an
     * Android module, whose compile tasks no source set owns, and a project configure-on-demand never configured, which
     * shows no task, hold code nothing checked.
     */
    @Test
    void anUnreachedProjectWithCodeIsNoAggregator() {
        Project android = project(":mobile", new File(workTree, "mobile"), false, List.of());
        when(android.getTasks().withType(AbstractCompile.class).getNames()).thenReturn(Sets.newTreeSet(Set.of("compileDebugJavaWithJavac")));
        Project unconfigured = project(":lazy", new File(workTree, "lazy"), false, List.of());
        ProjectState notEvaluated = mock(ProjectState.class);
        when(unconfigured.getState()).thenReturn(notEvaluated);
        project(":platform", new File(workTree, "platform"), false, List.of());
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(analysis));

        Map<String, ModuleBuildData> builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        assertFalse(builds.get(":mobile").isAggregator());
        assertEquals(ModuleBuild.Result.NOT_BUILT, builds.get(":mobile").getResult());
        assertFalse(builds.get(":lazy").isAggregator());
        assertTrue(builds.get(":platform").isAggregator());
    }
    /**
     * A JVM project that schedules no JVM compile task, as a Kotlin Multiplatform project whose KotlinCompile is no
     * AbstractCompile, is read from its tasks with work of their own, and one that schedules no such task compiles nothing
     * of its own.
     */
    @Test
    void aJvmProjectWithoutAJvmCompileTaskIsReadFromItsOtherTasks() {
        Project multiplatform = project(":shared", new File(workTree, "shared"), true, List.of());
        project(":idle", new File(workTree, "idle"), true, List.of());
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        Task kotlin = in(withActions(task(state(true, false, false, false, null))), multiplatform, "compileKotlinJvm");
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(kotlin, analysis));

        Map<String, ModuleBuildData> builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        assertFalse(builds.get(":shared").isAggregator());
        assertEquals(ModuleBuild.Result.SUCCEEDED, builds.get(":shared").getResult());
        assertTrue(builds.get(":idle").isAggregator(), "nothing of it is scheduled");
    }
    /**
     * A distribution's archive never runs when a jar it packs did not build, and compiles nothing: its project hides no
     * compile error of the projects it packs, as a Maven pom module the build never reached does not.
     */
    @Test
    void aDistributionCompilesNothingOfItsOwn() {
        Project distribution = project(":distribution", new File(workTree, "distribution"), false, List.of());
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        Task zip = withActions(mock(Zip.class));
        TaskStateInternal notRun = state(false, false, false, false, null);
        when(zip.getState()).thenReturn(notRun);
        in(zip, distribution, "distZip");
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(zip, analysis));

        ModuleBuildData build = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId).get(":distribution");
        assertTrue(build.isAggregator());
        assertEquals(ModuleBuild.Result.NOT_BUILT, build.getResult());
    }
    /**
     * A source set is compiled only when every task Gradle says builds its classes is scheduled: a build that excludes
     * compileKotlin still schedules compileJava and classes, and the Kotlin code of the source set did not compile.
     */
    @Test
    void aSourceSetWithAnExcludedCompileTaskIsNotCompiled() {
        Task compileJava = javaCompile(state(true, true, false, true, null), true);
        Task compileKotlin = task(state(false, false, false, false, null));
        String main = new File(workTree, "app/src/main/kotlin").getAbsolutePath();
        Project app = project(":app", new File(workTree, "app"), true, List.of(sourceSet(new File(main), Set.of(compileJava, compileKotlin))));
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        in(compileJava, app, "compileJava");
        in(compileKotlin, app, "compileKotlin");
        Task classes = in(task(state(true, true, false, false, null)), app, "classes");
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(compileJava, classes, analysis));

        Map<String, ModuleBuildData> builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        assertEquals(List.of(), builds.get(":app").getInputs());
        assertEquals(ModuleBuild.Result.NOT_BUILT, builds.get(main).getResult());
    }
    /** a build that names compileTestJava schedules no testClasses, and the test source set still compiled */
    @Test
    void aSourceSetCompiledByItsCompileTaskAloneIsCompiled() {
        Task compileTests = javaCompile(state(true, false, false, false, null), true);
        String tests = new File(workTree, "app/src/test/java").getAbsolutePath();
        Project app = project(":app", new File(workTree, "app"), true, List.of(sourceSet(new File(tests), Set.of(compileTests))));
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        in(compileTests, app, "compileTestJava");
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(compileTests, analysis));

        Map<String, ModuleBuildData> builds = Maps.uniqueIndex(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().orElseThrow(), ModuleBuildData::getId);
        assertEquals(List.of(tests), builds.get(":app").getInputs());
        assertEquals(ModuleBuild.Result.SUCCEEDED, builds.get(":app").getResult());
        assertFalse(builds.containsKey(tests), "no module of its own: " + builds.keySet());
    }
    /** a task whose options cannot be read leaves the build without its outcome, and so without compile errors */
    @Test
    void anOutcomeThatCannotBeReadLeavesTheBuildWithoutIt() {
        JavaCompile compile = mock(JavaCompile.class);
        TaskStateInternal compiled = state(true, false, false, false, null);
        when(compile.getState()).thenReturn(compiled);
        when(compile.getOptions()).thenThrow(new IllegalStateException("options of a task subclass"));
        reading(compile);
        Project app = project(":app", new File(workTree, "app"), true, List.of(sourceSet(new File(workTree, "app/src/main/java"), Set.of(compile))));
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        in(compile, app, "compileJava");
        Task analysis = in(task(state(false, false, false, false, null)), root, "codiqoSubmitAnalysis");
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(compile, analysis));

        assertTrue(ModuleBuilds.plan(root, graph, analysis).orElseThrow().outcome().isEmpty());
    }
    /** a project whose source sets cannot be read leaves the build without its projects, and so without compile errors */
    @Test
    void aProjectThatCannotBeReadLeavesTheBuildWithoutItsProjects() {
        project(":web", new File(workTree, "web"), true, List.of(unreadable()));
        when(root.getAllprojects()).thenReturn(Set.copyOf(projects.values()));

        Task analysis = task(state(false, false, false, false, null));
        TaskExecutionGraph graph = mock(TaskExecutionGraph.class);
        when(graph.getAllTasks()).thenReturn(List.of(analysis));

        assertTrue(ModuleBuilds.plan(root, graph, analysis).isEmpty());
    }
    @SuppressWarnings("unchecked")
    private Project project(String path, File directory, boolean java, List<SourceSet> sourceSets) {
        Project toReturn = mock(Project.class);
        when(toReturn.getPath()).thenReturn(path);
        when(toReturn.absoluteProjectPath(anyString())).thenAnswer(invocation -> StringUtils.removeEnd(path, ":") + ":" + invocation.getArgument(0));
        TaskCollection<AbstractCompile> compileTasks = mock(TaskCollection.class);
        TaskContainer tasks = mock(TaskContainer.class);
        when(tasks.withType(AbstractCompile.class)).thenReturn(compileTasks);
        when(toReturn.getTasks()).thenReturn(tasks);
        when(toReturn.getProjectDir()).thenReturn(directory);
        when(toReturn.getLogger()).thenReturn(mock(Logger.class));
        ProjectState configured = mock(ProjectState.class);
        when(configured.getExecuted()).thenReturn(true);
        when(toReturn.getState()).thenReturn(configured);

        Provider<File> buildDirectory = mock(Provider.class);
        when(buildDirectory.get()).thenReturn(new File(directory, "build"));
        DirectoryProperty property = mock(DirectoryProperty.class);
        when(property.getAsFile()).thenReturn(buildDirectory);
        ProjectLayout layout = mock(ProjectLayout.class);
        when(layout.getBuildDirectory()).thenReturn(property);
        when(toReturn.getLayout()).thenReturn(layout);

        ExtensionContainer extensions = mock(ExtensionContainer.class);
        if (java) {
            JavaPluginExtension extension = mock(JavaPluginExtension.class);
            SourceSetContainer container = mock(SourceSetContainer.class);
            when(container.iterator()).thenAnswer(invocation -> sourceSets.iterator());
            when(extension.getSourceSets()).thenReturn(container);
            when(extensions.findByType(JavaPluginExtension.class)).thenReturn(extension);
        }
        when(toReturn.getExtensions()).thenReturn(extensions);
        projects.put(path, toReturn);
        return toReturn;
    }
    /** a source set with its one directory, whose classes the given tasks build, as Gradle says through its classes directories */
    private static SourceSet sourceSet(File directory, Set<Task> builders) {
        SourceSet toReturn = mock(SourceSet.class);
        SourceDirectorySet source = mock(SourceDirectorySet.class);
        when(source.getSrcDirs()).thenReturn(Set.of(directory));
        when(toReturn.getAllSource()).thenReturn(source);

        TaskDependency dependencies = mock(TaskDependency.class);
        when(dependencies.getDependencies(isNull())).thenAnswer(invocation -> builders);
        FileCollection classes = mock(FileCollection.class);
        when(classes.getBuildDependencies()).thenReturn(dependencies);
        SourceSetOutput output = mock(SourceSetOutput.class);
        when(output.getClassesDirs()).thenReturn(classes);
        when(toReturn.getOutput()).thenReturn(output);
        return toReturn;
    }
    /** the task, whose inputs name a configuration that does not resolve */
    private static void unreadable(Task task) {
        TaskInputsInternal inputs = mock(TaskInputsInternal.class);
        when(inputs.getFiles()).thenThrow(new IllegalStateException("Could not resolve all files for configuration ':tool:runtime'."));
        when(task.getInputs()).thenReturn(inputs);
    }
    /** a source set that names its directory through a property nobody set */
    private static SourceSet unreadable() {
        SourceSet toReturn = mock(SourceSet.class);
        SourceDirectorySet source = mock(SourceDirectorySet.class);
        when(source.getSrcDirs()).thenThrow(new InvalidUserDataException("Cannot query the value of this property because it has no value available."));
        when(toReturn.getAllSource()).thenReturn(source);
        return toReturn;
    }
    /** the task, as a task of the project with its name */
    private static Task in(Task task, Project project, String name) {
        String path = StringUtils.removeEnd(project.getPath(), ":") + ":" + name;
        when(task.getProject()).thenReturn(project);
        when(task.getPath()).thenReturn(path);
        return task;
    }
    /** the task, reading the files given; Gradle's own tasks return its internal inputs class */
    private static Task reading(Task task, File... files) {
        FileCollection collection = mock(FileCollection.class);
        when(collection.getFiles()).thenReturn(Set.of(files));
        TaskInputsInternal inputs = mock(TaskInputsInternal.class);
        when(inputs.getFiles()).thenReturn(collection);
        when(task.getInputs()).thenReturn(inputs);
        return task;
    }
    private static Task javaCompile(TaskStateInternal state, boolean failOnError) {
        JavaCompile toReturn = mock(JavaCompile.class);
        when(toReturn.getState()).thenReturn(state);
        CompileOptions options = mock(CompileOptions.class);
        when(options.isFailOnError()).thenReturn(failOnError);
        when(toReturn.getOptions()).thenReturn(options);
        return reading(toReturn);
    }
    /** the task with an action of its own, which a lifecycle task such as {@code build} does not have */
    @SuppressWarnings("unchecked")
    private static Task withActions(Task task) {
        Action<? super Task> action = mock(Action.class);
        when(task.getActions()).thenReturn(List.of(action));
        return task;
    }
    private static Task task(TaskStateInternal state) {
        Task toReturn = mock(Task.class);
        when(toReturn.getState()).thenReturn(state);
        return reading(toReturn);
    }
    /**
     * A task's state as Gradle sets it: an up-to-date, cached or source-less task is skipped too, and a task a condition
     * skipped is skipped alone. Gradle's own tasks return its internal state class, and check the type of what a mock
     * returns.
     */
    private static TaskStateInternal state(boolean executed, boolean skipped, boolean upToDate, boolean noSource, Throwable failure) {
        TaskStateInternal toReturn = mock(TaskStateInternal.class);
        when(toReturn.getExecuted()).thenReturn(executed);
        when(toReturn.getSkipped()).thenReturn(skipped);
        when(toReturn.getUpToDate()).thenReturn(upToDate);
        when(toReturn.getNoSource()).thenReturn(noSource);
        when(toReturn.getFailure()).thenReturn(failure);
        return toReturn;
    }

    /** named as Gradle's internal exception for a compilation that failed on its errors, which is read by its name */
    private static class CompilationFailedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CompilationFailedException(String message) {
            super(message);
        }
    }
}
