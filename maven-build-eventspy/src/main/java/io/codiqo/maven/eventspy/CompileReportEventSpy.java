package io.codiqo.maven.eventspy;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.eventspy.AbstractEventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.model.Activation;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.Profile;
import org.apache.maven.model.Resource;
import org.apache.maven.plugin.AbstractMojoExecutionException;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.project.MavenProject;
import org.apache.maven.toolchain.ToolchainManager;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluationException;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import lombok.extern.slf4j.Slf4j;

/**
 * Core extension (loaded via maven.ext.class.path inside the codiqo-forked build) that writes the {@link CompileReport}
 * to the file named by {@link CompileReport#PROP_REPORT_FILE} when the session ends: every reactor module, the paths
 * its build reads, the modules that can see it, and whether it built, built without its compiler being able to fail,
 * failed or never built. It stays inert when the property is absent.
 *
 * <p>
 * The modules that can see one come from Maven's reactor graph (dependencies, parents, build plugins and extensions)
 * and from every POM that names the module by {@code groupId} and {@code artifactId} at any version, in a dependency, a
 * build plugin, a plugin's dependency or a plugin's configuration (as two elements, or one
 * {@code groupId:artifactId[:version…]} value). The graph links a consumer only to the version the
 * reactor builds, so a consumer still naming the version a commit moved the module away from has no edge to it, and
 * there is none for a reactor module that maven-compiler-plugin runs as an annotation processor
 * ({@code annotationProcessorPaths}) or that maven-dependency-plugin unpacks or copies ({@code artifactItems}): a change
 * there would otherwise count as seen by nobody.
 *
 * <p>
 * The paths a module reads are taken from its effective POM when the session starts, and again once the module built,
 * when they hold the roots its plugins added; both readings are kept, since a plugin may swap a configured root for a
 * copy of its own. Besides its source roots and resource directories they hold every path outside the module's
 * directory, written yet or not, that a plugin's configuration names, in an element or an attribute, alone or as one
 * word of a longer value (split at whitespace, list separators, {@code =}, quotes and brackets, an {@code @} argument
 * file's name included), relative to the module or, for a path below the top of the build that exists there, to that
 * top, where a plugin
 * opening a path relative to its working directory finds it: build-helper's {@code add-source}, a generator's input in a
 * sibling module, a {@code -Akey=../spec} compiler argument, an antrun {@code fileset dir}, a sibling's build output. A
 * plugin adds its roots only while the module builds, so without them a module the build never reached would not count
 * as reading its sibling's files. A dependency's {@code systemPath}, a build filter and a profile's activation file
 * count the same way. The expressions known when the session starts ({@code ${session.executionRootDirectory}},
 * {@code ${settings.localRepository}}, {@code ${project.parent.basedir}}) are filled in; a word that starts with
 * another expression the mojo evaluates later and goes on as a path (holds a separator) counts as the whole build, a
 * word that is an expression alone ({@code ${argLine}}) names none, and an expression later in a word leaves the part
 * before it as the path.
 *
 * <p>
 * A module that failed on compile errors keeps maven-compiler-plugin's own list of them, the long message of its
 * {@code CompilationFailureException}: one {@code file:[line,column] message} entry per error. The list is kept only
 * from maven-compiler-plugin 3 running javac in Maven's JVM through its compiler API, without
 * {@code failOnWarning}: the plugin throws the same exception with the warnings as its list when a compilation fails
 * with no error it could read (the output of a forked javac it could not parse, a JDK toolchain in the build context
 * making it fork, {@code forceLegacyJavacApi} or its older name {@code forceJavacCompilerUse} making it parse javac's
 * text, as 2.x always did) or when {@code failOnWarning} turns warnings into a failure, and a list of warnings matches
 * the parent's while it hides every error the commit made.
 */
@Slf4j
@Singleton
@Named("codiqo-compile-report-eventspy")
public class CompileReportEventSpy extends AbstractEventSpy {
    /** maven-compiler-plugin's failure, named by its class: the plugin is not on this extension's class path */
    private static final String COMPILATION_FAILURE = "org.apache.maven.plugin.compiler.CompilationFailureException";
    private static final String COMPILER = Plugin.constructKey(PluginDescriptor.getDefaultPluginGroupId(), "maven-compiler-plugin");
    /**
     * The maven-compiler-plugin major version whose {@code CompilationFailureException} carries javac's own list as this
     * reads it: 2 parsed javac's text, and 4 throws an exception of another type with another message.
     */
    private static final int COMPILER_API_MAJOR_VERSION = 3;
    /** the phases after {@code package}, where codiqo's compile run ({@code clean package -DskipTests}) stops */
    private static final Set<String> AFTER_PACKAGE = Set.of("pre-integration-test", "integration-test", "post-integration-test", "verify", "install", "deploy");
    private static final String JDK_TOOLCHAIN = "jdk";
    private static final String JAVAC = "javac";
    private static final String GROUP_ID = "groupId";
    private static final String ARTIFACT_ID = "artifactId";
    private static final String DEFAULT_VALUE = "default-value";
    private static final String LIST_SEPARATORS = " \t\r\n,;";
    /** what separates the words of a configured value: a list's separators, an argument's {@code =}, quotes, brackets */
    private static final String VALUE_SEPARATORS = LIST_SEPARATORS + "=\"'()[]" + File.pathSeparator;
    /** what separates the parts of coordinates written as one string ({@code groupId:artifactId:version:type:classifier}) */
    private static final String COORDINATE_SEPARATOR = ":";
    /** javac reads its arguments from the file an {@code @} names */
    private static final String ARGUMENT_FILE = "@";
    private static final String EXPRESSION_START = "${";
    /**
     * The expressions naming a path that Maven leaves in a plugin's configuration for the mojo to evaluate, and that are
     * known when the session starts: a shared surefire {@code argLine} attaches a javaagent from the local repository
     * ({@code -javaagent:${settings.localRepository}/org/mockito/…}), and a module names its parent's files through its
     * parent's directory.
     */
    private static final String EXECUTION_ROOT_EXPRESSION = "${session.executionRootDirectory}";
    private static final String LOCAL_REPOSITORY_EXPRESSION = "${settings.localRepository}";
    private static final String PARENT_BASEDIR_EXPRESSION = "${project.parent.basedir}";

    private final Map<String, CompileReport.ModuleBuild> modules = new LinkedHashMap<>();
    private final Set<String> unchecked = new LinkedHashSet<>();
    private final ToolchainManager toolchains;
    private Path root;
    private String localRepository;

    @Inject
    public CompileReportEventSpy(ToolchainManager toolchains) {
        this.toolchains = toolchains;
    }
    @Override
    public void onEvent(Object event) {
        String path = System.getProperty(CompileReport.PROP_REPORT_FILE);
        if (event instanceof ExecutionEvent execution && StringUtils.isNotBlank(path)) {
            ExecutionEvent.Type type = execution.getType();
            if (type == ExecutionEvent.Type.SessionStarted) {
                started(execution.getSession());
            } else if (type == ExecutionEvent.Type.MojoSucceeded) {
                mojoSucceeded(execution);
            } else if (type == ExecutionEvent.Type.MojoFailed) {
                mojoFailed(execution);
            } else if (type == ExecutionEvent.Type.ProjectSucceeded) {
                finished(execution.getProject(), CompileReport.Result.SUCCEEDED);
            } else if (type == ExecutionEvent.Type.ProjectFailed) {
                finished(execution.getProject(), CompileReport.Result.FAILED);
            } else if (type == ExecutionEvent.Type.SessionEnded) {
                write(path.trim());
            }
        }
    }
    private synchronized void started(MavenSession session) {
        ProjectDependencyGraph graph = session.getProjectDependencyGraph();
        Map<String, Set<MavenProject>> naming = namingConsumers(session.getProjects());

        modules.clear();
        unchecked.clear();
        root = Paths.get(session.getExecutionRootDirectory()).toAbsolutePath().normalize();
        localRepository = session.getRequest().getLocalRepositoryPath().getAbsolutePath();
        for (MavenProject project : session.getProjects()) {
            modules.put(key(project), new CompileReport.ModuleBuild(
                    key(project),
                    project.getBasedir().getAbsolutePath(),
                    project.getFile().getAbsolutePath(),
                    project.getPackaging(),
                    inputs(project),
                    downstream(project, graph, naming),
                    CompileReport.Result.NOT_BUILT,
                    StringUtils.EMPTY));
        }
    }
    /** the group and artifact ids first: the compiler's parameters are evaluated for no other mojo */
    private synchronized void mojoSucceeded(ExecutionEvent execution) {
        MojoExecution mojo = execution.getMojoExecution();
        if (isCompiler(mojo) && letsErrorsPass(execution.getSession(), mojo)) {
            unchecked.add(key(execution.getProject()));
        }
    }
    private synchronized void mojoFailed(ExecutionEvent execution) {
        MojoExecution mojo = execution.getMojoExecution();
        if (isCompiler(mojo) && reportsEveryError(execution.getSession(), mojo)) {
            modules.computeIfPresent(key(execution.getProject()), (id, module) -> module.withCompilerMessages(compilerMessages(execution.getException())));
        }
    }
    private synchronized void finished(MavenProject project, CompileReport.Result result) {
        boolean uncheckedCompile = BooleanUtils.or(new boolean[] { unchecked.contains(key(project)), compilesAfterPackage(project) });
        CompileReport.Result recorded = BooleanUtils.and(new boolean[] { CompileReport.Result.SUCCEEDED == result, uncheckedCompile })
                ? CompileReport.Result.UNCHECKED
                : result;
        modules.computeIfPresent(key(project), (id, module) -> {
            /** both readings: a plugin may have swapped a configured root for its own copy while the module built */
            Set<String> inputs = new LinkedHashSet<>(module.getInputs());
            inputs.addAll(inputs(project));
            return module.withResult(recorded).withInputs(new ArrayList<>(inputs));
        });
    }
    private synchronized void write(String path) {
        try {
            CompileReport.write(modules.values(), Paths.get(path));
        } catch (IOException err) {
            log.warn("[codiqo] failed to write the compile report to {}", path, err);
        }
    }
    /**
     * Whether the failed compilation's list holds every error javac reported, as the class Javadoc describes. A parameter
     * that cannot be evaluated counts as not.
     */
    private boolean reportsEveryError(MavenSession session, MojoExecution mojo) {
        PluginParameterExpressionEvaluator evaluator = new PluginParameterExpressionEvaluator(session, mojo);
        try {
            return BooleanUtils.and(new boolean[] {
                    JAVAC.equals(parameter(evaluator, mojo, "compilerId", JAVAC)),
                    BooleanUtils.isFalse(Boolean.parseBoolean(parameter(evaluator, mojo, "fork", BooleanUtils.FALSE))),
                    BooleanUtils.isFalse(Boolean.parseBoolean(parameter(evaluator, mojo, "failOnWarning", BooleanUtils.FALSE))),
                    NumberUtils.toInt(StringUtils.substringBefore(mojo.getVersion(), "."), 0) == COMPILER_API_MAJOR_VERSION,
                    BooleanUtils.isFalse(Boolean.parseBoolean(parameter(evaluator, mojo, "forceLegacyJavacApi", BooleanUtils.FALSE))),
                    BooleanUtils.isFalse(Boolean.parseBoolean(parameter(evaluator, mojo, "forceJavacCompilerUse", BooleanUtils.FALSE))),
                    BooleanUtils.isFalse(configured(mojo, "jdkToolchain")),
                    Objects.isNull(toolchains.getToolchainFromBuildContext(JDK_TOOLCHAIN, session)) });
        } catch (ExpressionEvaluationException err) {
            log.warn("[codiqo] could not read maven-compiler-plugin's configuration in {}, so its compile errors are not reported", mojo, err);
            return false;
        }
    }
    /** the absolute paths the project's build reads, as the class Javadoc describes */
    private List<String> inputs(MavenProject project) {
        Path basedir = project.getBasedir().toPath().toAbsolutePath().normalize();

        Map<String, String> known = new LinkedHashMap<>();
        known.put(EXECUTION_ROOT_EXPRESSION, root.toString());
        known.put(LOCAL_REPOSITORY_EXPRESSION, localRepository);
        Optional.ofNullable(project.getParent())
                .map(MavenProject::getBasedir)
                .ifPresent(parent -> known.put(PARENT_BASEDIR_EXPRESSION, parent.getAbsolutePath()));

        Set<Path> toReturn = new LinkedHashSet<>();
        Stream.of(project.getCompileSourceRoots(), project.getTestCompileSourceRoots())
                .flatMap(List::stream)
                .map(sourceRoot -> basedir.resolve(sourceRoot).normalize())
                .forEach(toReturn::add);
        Stream.of(project.getResources(), project.getTestResources())
                .flatMap(List::stream)
                .map(Resource::getDirectory)
                .filter(Objects::nonNull)
                .map(directory -> basedir.resolve(directory).normalize())
                .forEach(toReturn::add);

        Stream.concat(
                project.getDependencies().stream().map(Dependency::getSystemPath),
                project.getBuild().getFilters().stream())
                .filter(Objects::nonNull)
                .forEach(value -> valuePaths(value, basedir, known, toReturn));
        project.getModel().getProfiles().stream()
                .map(Profile::getActivation)
                .filter(Objects::nonNull)
                .map(Activation::getFile)
                .filter(Objects::nonNull)
                .flatMap(file -> Stream.of(file.getExists(), file.getMissing()))
                .filter(Objects::nonNull)
                .forEach(value -> valuePaths(value, basedir, known, toReturn));

        for (Plugin plugin : project.getBuildPlugins()) {
            namedPaths(plugin.getConfiguration(), basedir, known, toReturn);
            for (PluginExecution execution : plugin.getExecutions()) {
                namedPaths(execution.getConfiguration(), basedir, known, toReturn);
            }
        }
        return toReturn.stream().map(Path::toString).toList();
    }
    /** every path an element's text or an attribute names, as the class Javadoc describes */
    private void namedPaths(Object configuration, Path basedir, Map<String, String> known, Set<Path> target) {
        if (configuration instanceof Xpp3Dom node) {
            if (BooleanUtils.and(new boolean[] { node.getChildCount() == 0, StringUtils.isNotBlank(node.getValue()) })) {
                valuePaths(node.getValue(), basedir, known, target);
            }
            for (String attribute : node.getAttributeNames()) {
                valuePaths(StringUtils.defaultString(node.getAttribute(attribute)), basedir, known, target);
            }
            for (Xpp3Dom child : node.getChildren()) {
                namedPaths(child, basedir, known, target);
            }
        }
    }
    /**
     * The paths a configured value names: the whole value, as a path may hold a space or a comma, up to an expression
     * still left in it, and each of its words. Only a word is read as starting with an expression: in the whole value a
     * separator may belong to a later, unrelated word ({@code ${argLine} --add-opens java.base/java.lang=ALL-UNNAMED}).
     */
    private void valuePaths(String value, Path basedir, Map<String, String> known, Set<Path> target) {
        outside(basedir, basedir, StringUtils.substringBefore(filled(value.trim(), known), EXPRESSION_START)).ifPresent(target::add);
        for (String word : StringUtils.split(value, VALUE_SEPARATORS)) {
            namedPath(filled(Strings.CS.removeStart(word, ARGUMENT_FILE), known), basedir, target);
        }
    }
    /**
     * The path a word names, against the module's directory and, for a word naming a path below the top of the build
     * that exists there, against that top, as a plugin opening a path relative to its working directory reads it, with
     * the expressions known when the session started filled in. An expression still left
     * (a property a plugin sets while the build runs) leaves the part before it as the path read; a word that starts with
     * one and goes on as a path ({@code ${env.SPEC_HOME}/api.yaml}) could name any path, and the module counts as
     * reading the whole build. A word that is an expression alone ({@code ${argLine}}, {@code ${buildNumber}}) names no
     * path. A word with no separator ({@code .}, {@code target}, a module's name) is not read against the top: it would
     * make most modules read the whole build or a sibling they only name.
     */
    private void namedPath(String filled, Path basedir, Set<Path> target) {
        if (Strings.CS.startsWith(filled, EXPRESSION_START)) {
            if (hasDirectory(filled)) {
                target.add(root);
            }
        } else if (Strings.CS.contains(filled, EXPRESSION_START)) {
            outside(basedir, basedir, StringUtils.substringBefore(filled, EXPRESSION_START)).ifPresent(target::add);
        } else {
            outside(basedir, basedir, filled).ifPresent(target::add);
            if (hasDirectory(filled)) {
                outside(root, basedir, filled).filter(not(root::equals)).filter(Files::exists).ifPresent(target::add);
            }
        }
    }
    /** the value with every known expression replaced by the path it names */
    private static String filled(String value, Map<String, String> known) {
        String toReturn = value;
        for (Map.Entry<String, String> expression : known.entrySet()) {
            toReturn = Strings.CS.replace(toReturn, expression.getKey(), expression.getValue());
        }
        return toReturn;
    }
    /** every module that can see the project: its graph dependents and the modules naming it, transitively */
    private static List<String> downstream(MavenProject project, ProjectDependencyGraph graph, Map<String, Set<MavenProject>> naming) {
        Set<String> toReturn = new LinkedHashSet<>();
        Deque<MavenProject> pending = new ArrayDeque<>(List.of(project));
        for (MavenProject next = pending.poll(); Objects.nonNull(next); next = pending.poll()) {
            Stream.concat(graph.getDownstreamProjects(next, false).stream(), naming.getOrDefault(coordinates(next), Set.of()).stream())
                    .filter(consumer -> toReturn.add(key(consumer)))
                    .forEach(pending::push);
        }
        toReturn.remove(key(project));
        return new ArrayList<>(toReturn);
    }
    /** the projects naming each reactor module by {@code groupId:artifactId}, as the class Javadoc describes */
    private static Map<String, Set<MavenProject>> namingConsumers(List<MavenProject> projects) {
        Set<String> reactor = new LinkedHashSet<>();
        projects.forEach(project -> reactor.add(coordinates(project)));

        Map<String, Set<MavenProject>> toReturn = new LinkedHashMap<>();
        for (MavenProject project : projects) {
            Set<String> named = new LinkedHashSet<>();
            project.getDependencies().forEach(dependency -> addNamed(dependency.getGroupId(), dependency.getArtifactId(), named));
            for (Plugin plugin : project.getBuildPlugins()) {
                named.add(plugin.getKey());
                plugin.getDependencies().forEach(dependency -> addNamed(dependency.getGroupId(), dependency.getArtifactId(), named));
                named(plugin.getConfiguration(), named);
                for (PluginExecution execution : plugin.getExecutions()) {
                    named(execution.getConfiguration(), named);
                }
            }
            named.stream().filter(reactor::contains).forEach(module -> toReturn.computeIfAbsent(module, absent -> new LinkedHashSet<>()).add(project));
        }
        return toReturn;
    }
    private static void named(Object configuration, Set<String> target) {
        if (configuration instanceof Xpp3Dom node) {
            addNamed(childValue(node, GROUP_ID), childValue(node, ARTIFACT_ID), target);
            if (BooleanUtils.and(new boolean[] { node.getChildCount() == 0, StringUtils.isNotBlank(node.getValue()) })) {
                for (String word : StringUtils.split(node.getValue(), LIST_SEPARATORS)) {
                    String afterGroupId = StringUtils.substringAfter(word, COORDINATE_SEPARATOR);
                    addNamed(StringUtils.substringBefore(word, COORDINATE_SEPARATOR), StringUtils.substringBefore(afterGroupId, COORDINATE_SEPARATOR), target);
                }
            }
            for (Xpp3Dom child : node.getChildren()) {
                named(child, target);
            }
        }
    }
    /**
     * The configured value, resolved against a directory, as a path outside the module's directory, which the module's
     * own paths do not cover, whether or not it exists yet: a sibling's build output
     * ({@code ../api/target/generated-sources}) is only written once that sibling built. A directory the module lies in
     * (the top of the build, its parent's directory) is a working directory or a base a plugin is handed
     * ({@code <workingDirectory>${session.executionRootDirectory}</workingDirectory>}), not a tree it reads, and a file
     * there that no nested module holds is seen by every module already.
     */
    private static Optional<Path> outside(Path base, Path basedir, String value) {
        try {
            Path path = base.resolve(value).normalize();
            if (BooleanUtils.or(new boolean[] { path.startsWith(basedir), basedir.startsWith(path) })) {
                return Optional.empty();
            }
            return Optional.of(path);
        } catch (InvalidPathException err) {
            /**
             * A plugin's configuration holds every kind of value (a pattern, a URL, a list), and one that is no path on
             * this file system names nothing the module reads.
             */
            return Optional.empty();
        }
    }
    /** whether the word goes on as a path below a directory, written with either separator ({@code ../spec}, {@code ..\spec}) */
    private static boolean hasDirectory(String word) {
        return StringUtils.containsAny(word, '/', '\\');
    }
    private static boolean isCompiler(MojoExecution mojo) {
        return COMPILER.equals(Plugin.constructKey(mojo.getGroupId(), mojo.getArtifactId()));
    }
    /**
     * Whether the module compiles code in a phase after {@code package} (an integration-test source set compiled at
     * {@code pre-integration-test}), which codiqo's compile run never reaches: the module succeeds with that code
     * unchecked.
     */
    private static boolean compilesAfterPackage(MavenProject project) {
        return Optional.ofNullable(project.getPlugin(COMPILER))
                .map(Plugin::getExecutions)
                .orElseGet(List::of)
                .stream()
                .map(PluginExecution::getPhase)
                .filter(Objects::nonNull)
                .anyMatch(AFTER_PACKAGE::contains);
    }
    /**
     * Whether the compiler execution let the module succeed whatever its code: {@code failOnError} off, or the
     * compilation skipped ({@code skipMain} for main code, {@code skip} for tests). A parameter that cannot be evaluated
     * counts as letting them pass.
     */
    private static boolean letsErrorsPass(MavenSession session, MojoExecution mojo) {
        PluginParameterExpressionEvaluator evaluator = new PluginParameterExpressionEvaluator(session, mojo);
        try {
            return BooleanUtils.or(new boolean[] {
                    BooleanUtils.isFalse(Boolean.parseBoolean(parameter(evaluator, mojo, "failOnError", BooleanUtils.TRUE))),
                    Boolean.parseBoolean(parameter(evaluator, mojo, "skipMain", BooleanUtils.FALSE)),
                    Boolean.parseBoolean(parameter(evaluator, mojo, "skip", BooleanUtils.FALSE)) });
        } catch (ExpressionEvaluationException err) {
            log.warn("[codiqo] could not read maven-compiler-plugin's configuration in {}, so its module counts as unchecked", mojo, err);
            return true;
        }
    }
    /** a mojo parameter's value, else its declared default, else the plugin's own default */
    private static String parameter(PluginParameterExpressionEvaluator evaluator, MojoExecution mojo, String name, String fallback)
            throws ExpressionEvaluationException {
        Xpp3Dom configuration = mojo.getConfiguration();
        if (Objects.nonNull(configuration)) {
            Xpp3Dom node = configuration.getChild(name);
            if (Objects.nonNull(node)) {
                Object value = evaluator.evaluate(node.getValue());
                if (Objects.isNull(value)) {
                    value = evaluator.evaluate(node.getAttribute(DEFAULT_VALUE));
                }
                if (Objects.nonNull(value)) {
                    return value.toString();
                }
            }
        }
        return fallback;
    }
    private static String childValue(Xpp3Dom node, String name) {
        return Optional.ofNullable(node.getChild(name)).map(Xpp3Dom::getValue).map(StringUtils::trim).orElse(StringUtils.EMPTY);
    }
    /** whether the execution's configuration sets the parameter at all, as a map parameter such as jdkToolchain is set */
    private static boolean configured(MojoExecution mojo, String name) {
        return Optional.ofNullable(mojo.getConfiguration()).map(configuration -> configuration.getChild(name)).isPresent();
    }
    private static String compilerMessages(Throwable error) {
        return ExceptionUtils.getThrowableList(error).stream()
                .filter(cause -> COMPILATION_FAILURE.equals(cause.getClass().getName()))
                .filter(AbstractMojoExecutionException.class::isInstance)
                .map(AbstractMojoExecutionException.class::cast)
                .map(AbstractMojoExecutionException::getLongMessage)
                .filter(StringUtils::isNotBlank)
                .findFirst()
                .orElse(StringUtils.EMPTY);
    }
    private static void addNamed(String groupId, String artifactId, Set<String> target) {
        if (StringUtils.isNoneBlank(groupId, artifactId)) {
            target.add(ArtifactUtils.versionlessKey(groupId, artifactId));
        }
    }
    private static String key(MavenProject project) {
        return ArtifactUtils.key(project.getGroupId(), project.getArtifactId(), project.getVersion());
    }
    private static String coordinates(MavenProject project) {
        return ArtifactUtils.versionlessKey(project.getGroupId(), project.getArtifactId());
    }
}
