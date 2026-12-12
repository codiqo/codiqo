package io.codiqo.gradle;

import static java.util.function.Predicate.not;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.execution.TaskExecutionGraph;
import org.gradle.api.initialization.IncludedBuild;
import org.gradle.api.logging.Logger;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.reporting.Reporting;
import org.gradle.api.tasks.AbstractCopyTask;
import org.gradle.api.tasks.Delete;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskState;
import org.gradle.api.tasks.VerificationTask;
import org.gradle.api.tasks.compile.AbstractCompile;
import org.gradle.api.tasks.compile.GroovyCompile;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.javadoc.Javadoc;
import org.gradle.api.tasks.testing.Test;
import org.gradle.api.tasks.testing.TestReport;
import org.gradle.api.tasks.util.PatternFilterable;
import org.gradle.language.scala.tasks.AbstractScalaCompile;
import org.gradle.testing.jacoco.tasks.JacocoReportBase;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.HashMultiset;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Multiset;
import com.google.common.collect.Queues;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;

import io.codiqo.gradle.model.ModuleBuildData;
import io.codiqo.submit.outcome.ModuleBuild;
import lombok.Value;

/**
 * How each project of the build went ({@link ModuleBuild}), which the worker reads a failed build's compile errors from.
 * What the task graph says is read when it is ready, before any task runs: each project's directory, the source
 * directories of its source sets, and the projects whose tasks depend on its own tasks, which build on it as Maven's
 * downstream modules do (a project dependency makes the consumer's compileJava depend on whichever of the producer's
 * tasks its classpath needs, the producer's compileJava for a java-library's classes directory). How
 * each project's build ended is read from the state of its tasks once the analysis, ordered after all of them, runs, as
 * {@link BuildFailures} reads a failure.
 *
 * <p>
 * A task that reads a file of another project it does not declare as an input is not seen, nor is one that reaches
 * the other project's task only through an artifact transform, since {@link TaskExecutionGraph#getDependencies} lists
 * the tasks right before a task and skips every other node between them (a JVM compile task reads its classpath
 * directly, so its edge is there).
 */
public final class ModuleBuilds {
    /**
     * Gradle's exception for a JavaCompile that failed on compile errors, read from its class, as {@link BuildFailures}
     * reads its not-found reports: the class is internal to Gradle.
     */
    private static final String COMPILATION_FAILED = "CompilationFailedException";
    /**
     * The tasks with work of their own that compile nothing: reports (JaCoCo's report and coverage verification, an
     * aggregated test report), verifications (Checkstyle, PMD, SpotBugs), copies and archives (processResources, a jar, a
     * distribution's zip), Delete and Javadoc. A project that runs only these (a report aggregate, a distribution)
     * compiles nothing of its own.
     */
    private static final List<Class<?>> COMPILES_NOTHING = List.of(Reporting.class, JacocoReportBase.class, TestReport.class, VerificationTask.class,
            AbstractCopyTask.class, Delete.class, Javadoc.class);
    /**
     * The tasks whose failure is codiqo's own doing: JaCoCo's report and coverage verification, and an aggregated test
     * report, which read the tests codiqo runs and caps with a timeout. Any other task that failed, a Checkstyle
     * violation included, means the build did not fail on compile errors alone.
     */
    private static final List<Class<?>> CODIQO_REPORTS = List.of(JacocoReportBase.class, TestReport.class);

    private final List<Planned> projects;
    private final Path rootDirectory;
    private final Set<Path> projectDirectories;
    /**
     * How many projects each directory holds, the directory of each Gradle project and each included build counted at
     * every level above it. Only those count: the uncompiled source directories that are modules of their own lie inside
     * a project, and counting them would take the directory a project's own task reads above them for another project's.
     */
    private final Multiset<Path> projectsHeld = HashMultiset.create();
    private final Set<Path> parentDirectories;
    private final Set<Path> buildDirectories;
    private final Logger log;

    private ModuleBuilds(List<Planned> projects, Project root) {
        this.projects = projects;
        this.rootDirectory = root.getProjectDir().toPath();
        this.projectDirectories = projects.stream().map(Planned::getBaseDirectory).map(Paths::get).collect(Collectors.toSet());
        this.parentDirectories = projects.stream().filter(Planned::isParent).map(Planned::getBaseDirectory).map(Paths::get).collect(Collectors.toSet());
        this.buildDirectories = root.getAllprojects().stream().map(project -> project.getLayout().getBuildDirectory().getAsFile().get().toPath()).collect(Collectors.toSet());
        this.log = root.getLogger();

        Stream.concat(root.getAllprojects().stream().map(Project::getProjectDir), root.getGradle().getIncludedBuilds().stream().map(IncludedBuild::getProjectDir))
                .map(File::toPath)
                .forEach(directory -> Stream.iterate(directory, Objects::nonNull, Path::getParent).forEach(projectsHeld::add));
    }
    /**
     * Every project's build, once each task the analysis is ordered after has finished, or none when a task's state or
     * options cannot be read: the analysis then sends the failed build without its compile errors, as when the projects
     * could not be planned, instead of failing before the commit's exclusion or degraded submission is sent.
     */
    public Optional<List<ModuleBuildData>> outcome() {
        try {
            return Optional.of(builds());
        } catch (RuntimeException err) {
            log.warn("codiqo: how the projects of the build ended could not be read, so the failed build sends no compile errors: {}", ExceptionUtils.getRootCauseMessage(err));
            return Optional.empty();
        }
    }
    private List<ModuleBuildData> builds() {
        List<ModuleBuildData> toReturn = Lists.newArrayList();
        for (Planned project : projects) {
            ModuleBuildData build = new ModuleBuildData();
            build.setId(project.getId());
            build.setBaseDirectory(project.getBaseDirectory());
            build.setAggregator(project.isAggregator());
            build.setParent(project.isParent());
            build.setInputs(inputs(project));
            build.setDownstream(project.getDownstream());

            ModuleBuild.Result result = result(project.getTasks(), project.getCompiling());
            if (BooleanUtils.and(new boolean[] { project.isPartial(), ModuleBuild.Result.SUCCEEDED == result })) {
                result = ModuleBuild.Result.UNCHECKED;
            }
            build.setResult(result);

            build.setCompilerOutputs(compilerOutputs(project.getTasks()));
            toReturn.add(build);
        }
        return toReturn;
    }
    /**
     * The paths a project reads: the source directories of the source sets it compiles, and the other projects' files the
     * tasks of it that ran declared as inputs ({@link #read}), as Maven's report lists a plugin's inputs. A generator
     * reading a sibling's API specification without depending on any of its tasks reads that sibling's file, and a
     * change to it can break the reader's code.
     *
     * <p>
     * Only the tasks that ran, or were up to date, are asked: Gradle resolved their inputs before they ran. Asking a task
     * that never ran would resolve the configurations behind its inputs from the analysis task, another project's
     * included, which Gradle refuses or warns about and which can start a download; its failure would count the project
     * as reading the whole build and so stop every hold. A task whose inputs still cannot be read could read anything:
     * its project counts as reading the whole build.
     */
    private List<String> inputs(Planned project) {
        Path own = Paths.get(project.getBaseDirectory());
        Set<String> toReturn = Sets.newLinkedHashSet(project.getInputs());
        for (Task task : project.getTasks()) {
            TaskState state = task.getState();
            if (BooleanUtils.and(new boolean[] { state.getExecuted(), BooleanUtils.or(new boolean[] { BooleanUtils.isFalse(state.getSkipped()), state.getUpToDate() }) })) {
                try {
                    for (File input : task.getInputs().getFiles().getFiles()) {
                        read(input.toPath(), own).map(Path::toString).ifPresent(toReturn::add);
                    }
                } catch (RuntimeException err) {
                    log.warn("codiqo: the inputs of {} could not be read, so its project counts as reading the whole build: {}", task.getPath(), ExceptionUtils.getRootCauseMessage(err));
                    toReturn.add(rootDirectory.toString());
                }
            }
        }
        return List.copyOf(toReturn);
    }
    /**
     * The path that stands for one input of a project's task, or none when the input is no file of another project the
     * reader would not see otherwise. A directory holding another project's directory, the root directory a task reads
     * whole, stands for itself. Any other input belongs to the deepest project holding it: none when that is no project
     * (a jar of a dependency), the reader itself, or a project with subprojects or an included build, whose every file is
     * seen by every project already, and which every walk through an aggregate root would otherwise reach; a file under a
     * build directory is left out too, since the task that made it is a dependency of its reader. A directory, or a file
     * directly in its project's directory, stands for itself; a deeper file stands for its directory, so that deleting or
     * renaming one of the files a task reads is still a change it sees, and a task reading a whole tree yields its
     * directories, not each of its files. A task's inputs hold every file of its classpath and its sources, thousands in
     * a large build, so each input is placed by walking its own ancestors, never by comparing it with every project.
     */
    private Optional<Path> read(Path input, Path own) {
        Optional<Path> toReturn = Optional.empty();
        List<Path> ancestors = Stream.iterate(input, Objects::nonNull, Path::getParent).toList();
        if (ancestors.stream().noneMatch(buildDirectories::contains)) {
            if (projectsHeld.count(input) > (own.startsWith(input) ? 1 : 0)) {
                toReturn = Optional.of(input);
            } else {
                toReturn = ancestors.stream()
                        .filter(projectDirectories::contains)
                        .findFirst()
                        .filter(not(own::equals))
                        .filter(not(parentDirectories::contains))
                        .map(owner -> BooleanUtils.or(new boolean[] { Files.isDirectory(input), owner.equals(input.getParent()) }) ? input : input.getParent());
            }
        }
        return toReturn;
    }
    /**
     * Every project of the build, as the ready task graph shows it, or none when a project cannot be read. The graph is
     * ready before any task runs, and a failure thrown here would fail the whole build, a passing commit's included, as
     * {@link GradleModelCollector} describes for a classpath: reading a source set no scheduled task uses can run a
     * configure action of the project's that throws, or ask for a directory through a property nobody set. Without the
     * projects, a failed build sends no compile errors, so no commit of it is held.
     */
    public static Optional<ModuleBuilds> plan(Project root, TaskExecutionGraph graph, Task analysis) {
        try {
            return Optional.of(new ModuleBuilds(projects(root, graph, analysis), root));
        } catch (RuntimeException err) {
            root.getLogger().warn("codiqo: the projects of the build could not be read, so a failed build sends no compile errors: {}", ExceptionUtils.getRootCauseMessage(err));
            return Optional.empty();
        }
    }
    /**
     * FAILED when a task failed, codiqo's own reports aside; NOT_BUILT when the project has no task that compiles, or one
     * of them never ran, as a task whose dependency failed does not under {@code --continue}; UNCHECKED when a
     * compilation could not fail.
     *
     * <p>
     * Only the tasks that compile tell whether the code was checked: a project's {@code check}, {@code build} or coverage
     * report depends on, finalizes or is ordered after its tests, and does not run when a test hit codiqo's timeout, while
     * its code compiled. The tasks that compile a JVM project are those Gradle says build the classes of each source set
     * it compiles, whatever their language (compileKotlin as much as compileJava), and every other JVM compile task it
     * schedules (one a build script registers over a directory no source set holds); in every project they are also every
     * task that has work of its own, may compile ({@link #COMPILES_NOTHING}) and waits for no test run (a frontend build
     * or a protoc Exec in a JVM project, a Kotlin Multiplatform project's KotlinCompile, which is no AbstractCompile),
     * since what such a task builds is not known. A project with none compiles nothing of its own. A failure of any task counts, whichever it was, but codiqo's own reports ({@link #CODIQO_REPORTS}): the build
     * then did not fail on compile errors alone.
     *
     * @param compiling the project's tasks that compile
     */
    @VisibleForTesting
    public static ModuleBuild.Result result(List<Task> tasks, List<Task> compiling) {
        if (failed(tasks).findAny().isPresent()) {
            return ModuleBuild.Result.FAILED;
        }
        if (BooleanUtils.or(new boolean[] { CollectionUtils.isEmpty(compiling), compiling.stream().map(Task::getState).anyMatch(not(TaskState::getExecuted)) })) {
            return ModuleBuild.Result.NOT_BUILT;
        }
        if (compiling.stream().anyMatch(ModuleBuilds::unchecked)) {
            return ModuleBuild.Result.UNCHECKED;
        }
        return ModuleBuild.Result.SUCCEEDED;
    }
    /**
     * The message of each failed task's CompilationFailedException, or none when a task failed in any other way, codiqo's
     * own reports aside. Each is a JavaCompile's, which carries javac's whole output on the Gradle releases that print it in the
     * build's failure ({@link JavaCompileOutput}); another compiler's failure, or a JavaCompile that failed before javac
     * ran (an annotation processor that could not be found), leaves the project's errors unread.
     */
    @VisibleForTesting
    public static List<String> compilerOutputs(List<Task> tasks) {
        List<String> toReturn = Lists.newArrayList();
        for (Task task : failed(tasks).toList()) {
            Optional<String> output = Optional.of(task)
                    .filter(JavaCompile.class::isInstance)
                    .flatMap(compile -> ExceptionUtils.getThrowableList(compile.getState().getFailure()).stream()
                            .filter(cause -> COMPILATION_FAILED.equals(cause.getClass().getSimpleName()))
                            .flatMap(cause -> Stream.ofNullable(cause.getMessage()))
                            .findFirst());
            if (output.isEmpty()) {
                return Lists.newArrayList();
            }
            toReturn.add(output.get());
        }
        return toReturn;
    }
    /**
     * Every project with its tasks but the analysis, which has not run when the build's outcome is read, and the Test
     * tasks, whose failures codiqo ignores and caps with a timeout. A configured project that schedules nothing but
     * lifecycle tasks and tasks that compile nothing, and leaves no JVM compile task out, compiles nothing of its own: the
     * root of a multi-project build, a report aggregate, a distribution, a java-platform, a Java project the build does
     * not reach, whose source directories are modules of their own that were never built. A project with
     * subprojects configures them: any file of it can break one of them. A build script configures any project wherever
     * it lies, which {@link GradleCommitBuild} answers for every build file; any other file of a project without
     * subprojects reaches another project only through a task the other project depends on or a file one of its tasks
     * reads, as its downstream and its readers say.
     *
     * <p>
     * A source set the build does not compile (an {@code integrationTest} or {@code jmh} source set {@code test} leaves
     * out, a dependency's tests) holds code nothing checked, while its project's compile tasks ran: each of its
     * directories is a module of its own that was never built, the deepest that holds its files. An included build
     * ({@code includeBuild('build-logic')}) is a module of its own too, one that configures every project: its plugins
     * apply to any of them, wherever it lies, and its classes are no Gradle script a name can tell. A source set is compiled
     * when every task Gradle says builds its classes is scheduled: its {@code classes} task stays scheduled when the build
     * excludes a compilation ({@code -x compileKotlin}), and is not scheduled when the build names the compilation alone.
     * A project with a JVM compile task the build does not schedule and no source set owns (an Android variant the build
     * leaves out) holds code nothing checked that no directory names: it is UNCHECKED where it would have built.
     */
    private static List<Planned> projects(Project root, TaskExecutionGraph graph, Task analysis) {
        List<Task> tasks = graph.getAllTasks().stream().filter(not(analysis::equals)).toList();
        Set<String> scheduled = tasks.stream().map(Task::getPath).collect(Collectors.toSet());

        SetMultimap<String, String> downstream = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        SetMultimap<Task, Task> dependents = MultimapBuilder.hashKeys().hashSetValues().build();
        for (Task task : tasks) {
            Set<Task> dependencies = graph.getDependencies(task);
            dependencies.forEach(dependency -> dependents.put(dependency, task));
            dependencies.stream()
                    .map(Task::getProject)
                    .filter(not(task.getProject()::equals))
                    .forEach(producer -> downstream.put(producer.getPath(), task.getProject().getPath()));
        }

        /**
         * The tasks that wait for a test run, a Test task being among the tasks they depend on, directly or not. Such a
         * task does not run when a test hits codiqo's timeout, while the code it would build compiled, so it is no task
         * that tells whether a project built. They are walked forward from the tests, so a long chain of tasks costs no
         * stack.
         */
        Set<Task> afterTests = Sets.newHashSet();
        Deque<Task> waited = tasks.stream().filter(Test.class::isInstance).collect(Collectors.toCollection(Queues::newArrayDeque));
        for (Task task = waited.poll(); Objects.nonNull(task); task = waited.poll()) {
            dependents.get(task).stream().filter(afterTests::add).forEach(waited::add);
        }

        ImmutableListMultimap<String, Task> byProject = Multimaps.index(tasks.stream().filter(not(Test.class::isInstance)).toList(), task -> task.getProject().getPath());
        List<Planned> toReturn = Lists.newArrayList();
        Map<String, Planned> uncompiled = Maps.newLinkedHashMap();
        for (Project project : root.getAllprojects()) {
            Optional<JavaPluginExtension> java = Optional.ofNullable(project.getExtensions().findByType(JavaPluginExtension.class));
            List<Task> own = byProject.get(project.getPath());
            Set<String> inputs = Sets.newLinkedHashSet();
            Set<Task> compiling = Sets.newLinkedHashSet();
            Set<String> sourceSetBuilders = Sets.newHashSet();
            if (java.isPresent()) {
                for (SourceSet sourceSet : java.get().getSourceSets()) {
                    List<String> directories = sourceSet.getAllSource().getSrcDirs().stream().map(File::getAbsolutePath).toList();
                    Set<? extends Task> builders = sourceSet.getOutput().getClassesDirs().getBuildDependencies().getDependencies(null);
                    builders.stream().map(Task::getPath).forEach(sourceSetBuilders::add);
                    if (BooleanUtils.and(new boolean[] { CollectionUtils.isNotEmpty(builders), builders.stream().map(Task::getPath).allMatch(scheduled::contains) })) {
                        inputs.addAll(directories);
                        compiling.addAll(builders);
                    } else {
                        directories.forEach(directory -> uncompiled.putIfAbsent(directory, new Planned(directory, directory, false, false, false, List.of(), List.of(), List.of(), List.of())));
                    }
                }
                own.stream().filter(AbstractCompile.class::isInstance).forEach(compiling::add);
            }
            own.stream()
                    .filter(task -> CollectionUtils.isNotEmpty(task.getActions()))
                    .filter(task -> COMPILES_NOTHING.stream().noneMatch(type -> type.isInstance(task)))
                    .filter(not(afterTests::contains))
                    .forEach(compiling::add);

            boolean partial = project.getTasks().withType(AbstractCompile.class).getNames().stream()
                    .map(project::absoluteProjectPath)
                    .filter(not(scheduled::contains))
                    .anyMatch(not(sourceSetBuilders::contains));

            /**
             * A project compiles nothing of its own only when it schedules no task that compiles, has no JVM compile task
             * the build left out, and was configured at all: an Android module the build does not reach, whose compile
             * tasks no source set owns, and a project configure-on-demand never configured, which shows no task, both
             * hold code nothing checked, and as aggregators their files would count as compiled.
             */
            boolean aggregator = BooleanUtils.and(new boolean[] { CollectionUtils.isEmpty(compiling), BooleanUtils.isFalse(partial), project.getState().getExecuted() });
            toReturn.add(new Planned(project.getPath(), project.getProjectDir().getAbsolutePath(), aggregator, CollectionUtils.isNotEmpty(project.getSubprojects()),
                    partial, List.copyOf(inputs), List.copyOf(downstream.get(project.getPath())), own, List.copyOf(compiling)));
        }
        for (IncludedBuild build : root.getGradle().getIncludedBuilds()) {
            String directory = build.getProjectDir().getAbsolutePath();
            toReturn.add(new Planned(directory, directory, true, true, false, List.of(), List.of(), List.of(), List.of()));
        }
        toReturn.addAll(uncompiled.values());
        return toReturn;
    }
    /** the tasks that failed, codiqo's own reports aside */
    private static Stream<Task> failed(List<Task> tasks) {
        return tasks.stream()
                .filter(task -> CODIQO_REPORTS.stream().noneMatch(type -> type.isInstance(task)))
                .filter(task -> Objects.nonNull(task.getState().getFailure()));
    }
    /**
     * A compilation that could not fail: a compile task told not to fail on its errors, or one that takes a source tree
     * and compiled none of it, skipped by a condition or its switch (skipped, yet neither up to date, nor taken from the
     * build cache, nor without source). A task that ran counts as checked even when it did no work, as Gradle's
     * incremental Java compiler reports when nothing needed recompiling.
     *
     * <p>
     * A skipped task counts only when it takes a source tree ({@link PatternFilterable}, which every SourceTask and every
     * Kotlin compilation, JVM, JS or Native, implements). A helper that takes none is skipped by its own condition on
     * every healthy build: the Kotlin Gradle plugin 2.4 registers {@code checkKotlinGradlePluginConfigurationErrors} with
     * an {@code onlyIf} that skips it unless a configuration error was found, and counting it left every Kotlin project
     * unchecked, so no commit of a Kotlin build was ever held.
     */
    private static boolean unchecked(Task task) {
        TaskState state = task.getState();
        boolean skipped = BooleanUtils.and(new boolean[] {
                task instanceof PatternFilterable, state.getSkipped(), BooleanUtils.isFalse(BooleanUtils.or(new boolean[] { state.getUpToDate(), state.getNoSource() })) });
        return BooleanUtils.or(new boolean[] { skipped, failsOnErrorOff(task) });
    }
    /**
     * Whether a compile task's switch to fail on its errors is off: Java's, Groovy's and Scala's tasks each have it, and a
     * Groovy or Scala task compiles its Java sources jointly under the Java switch as well.
     */
    private static boolean failsOnErrorOff(Task task) {
        return switch (task) {
            case JavaCompile compile -> BooleanUtils.isFalse(compile.getOptions().isFailOnError());
            case GroovyCompile compile -> BooleanUtils.isFalse(BooleanUtils.and(new boolean[] { compile.getGroovyOptions().isFailOnError(), compile.getOptions().isFailOnError() }));
            case AbstractScalaCompile compile -> BooleanUtils.isFalse(BooleanUtils.and(new boolean[] {
                    compile.getScalaCompileOptions().isFailOnError(), compile.getOptions().isFailOnError() }));
            default -> false;
        };
    }

    /** a project as the ready task graph shows it, with the tasks its outcome is read from */
    @Value
    private static class Planned {
        String id;
        String baseDirectory;
        boolean aggregator;
        boolean parent;
        boolean partial;
        List<String> inputs;
        List<String> downstream;
        List<Task> tasks;
        List<Task> compiling;
    }
}
