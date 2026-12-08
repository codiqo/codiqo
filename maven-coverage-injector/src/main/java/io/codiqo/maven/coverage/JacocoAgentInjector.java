package io.codiqo.maven.coverage;

import static java.util.function.Predicate.not;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringSubstitutor;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.sisu.Priority;

import lombok.extern.slf4j.Slf4j;

/**
 * core extension that makes codiqo the sole owner of coverage in the analysis fork: the fork runs with
 * -Djacoco.skip=true (the project's own jacoco never executes, whatever its shape — per-module, aggregated destFile,
 * or misconfigured), and this participant attaches the JaCoCo agent to the surefire/failsafe fork of EVERY non-pom
 * reactor module with a uniform per-module destfile. because the project's prepare-agent is skipped, any argLine
 * reference to its agent property (@{argLine}, ${argLine}, or a configured propertyName) would reach the test JVM as
 * literal text and abort it — those tokens are stripped before the agent is appended. it runs inside the codiqo-forked
 * build (loaded via maven.ext.class.path); the codiqo plugin supplies the agent jar path through
 * {@link CoverageInjectorConfig#PROP_AGENT_JAR}; the extension stays inert when that property is absent.
 */
@Slf4j
@Singleton
@Named("codiqo-jacoco-injector")
@Priority(JacocoAgentInjector.PARTICIPANT_PRIORITY)
public class JacocoAgentInjector extends AbstractMavenLifecycleParticipant {
    /**
     * Sisu ranks the lifecycle participants Maven runs by this, highest first, and it must stay above the per-test
     * timeout injector's ({@code JUnitTimeoutInjector}). Only this participant strips the project's JaCoCo agent tokens,
     * so only it can see that {@code <argLine>@{argLine} ${x}</argLine>} is the lone reference ${x} once those are gone:
     * run after the timeout flags were appended, it saw a composite, defined nothing, and ${x} reached the test JVM as
     * literal text. Without a priority the order was only the order of the two jars on maven.ext.class.path.
     *
     * <p>The two values sit at the bottom of the range so that they order only these two participants. Sisu ranks a
     * participant without a priority at {@code Integer.MIN_VALUE} plus the rank of the injector that found it, and every
     * injector Plexus adds later ranks higher: the one for maven.ext.class.path, which holds this jar, ranks lowest, and
     * the project's {@code .mvn/extensions.xml} above it. Their participants therefore ran before this one; a priority
     * above theirs would run this participant first, and an agent such an extension appends to the argLine would then
     * land after JaCoCo, which {@code appendAgent} keeps last. A build extension the POM declares is not ordered by rank
     * at all: Maven looks its participants up after these, once per project realm, and runs them after both injectors.
     */
    public static final int PARTICIPANT_PRIORITY = Integer.MIN_VALUE + 1;

    /** surefire's late property evaluation, {@code @{argLine}} */
    private static final String LATE_PROPERTY_START = "@{";
    private static final String MAVEN_PLUGINS_GROUP_ID = "org.apache.maven.plugins";
    private static final String SUREFIRE_ARTIFACT_ID = "maven-surefire-plugin";
    private static final String FAILSAFE_ARTIFACT_ID = "maven-failsafe-plugin";

    private static final String JACOCO_GROUP_ID = "org.jacoco";
    private static final String JACOCO_MAVEN_PLUGIN_ARTIFACT_ID = "jacoco-maven-plugin";

    private static final String CONFIGURATION = "configuration";
    private static final String ARG_LINE = "argLine";
    private static final String PROPERTY_NAME = "propertyName";
    private static final String JACOCO_EXEC = "jacoco.exec";
    private static final String POM_PACKAGING = "pom";
    private static final String FORK_COUNT = "forkCount";
    private static final String FORK_MODE = "forkMode";

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        String agentJar = System.getProperty(CoverageInjectorConfig.PROP_AGENT_JAR);
        if (StringUtils.isNotBlank(agentJar)) {
            for (MavenProject project : session.getAllProjects()) {
                inject(project, agentJar.trim());
            }
            requireAttachable(session);
        }
    }
    /**
     * Fails the build before anything compiles when a module with tests runs them inside the build's own JVM
     * ({@code forkCount=0}, or {@code forkMode=never} on old plugin versions): the agent rides on the test JVM's
     * argLine, so such a module records no coverage at all. Found here it costs seconds; found by
     * {@link UninstrumentedModuleGuard} it costs the build up to that module's tests, and the review running beside them.
     * Inert unless the codiqo plugin asked for uninstrumented modules to fail the run.
     */
    private static void requireAttachable(MavenSession session) throws MavenExecutionException {
        String report = System.getProperty(CoverageInjectorConfig.PROP_UNINSTRUMENTED_REPORT);
        if (StringUtils.isNotBlank(report)) {
            List<String> inProcess = session.getAllProjects().stream()
                    .filter(not(JacocoAgentInjector::isAggregator))
                    .filter(JacocoAgentInjector::hasTestSources)
                    .flatMap(project -> inProcessTests(project).stream())
                    .toList();
            if (inProcess.size() > 0) {
                inProcess.forEach(problem -> UninstrumentedModuleGuard.record(report.trim(), problem));
                throw new MavenExecutionException("[codiqo] the JaCoCo agent cannot attach: " + inProcess.stream().collect(Collectors.joining("; ")), (File) null);
            }
        }
    }
    private static List<String> inProcessTests(MavenProject project) {
        List<String> toReturn = new ArrayList<>();
        List<Plugin> plugins = new ArrayList<>();
        findDeclaredPlugin(project, SUREFIRE_ARTIFACT_ID).ifPresent(plugins::add);
        findDeclaredPlugin(project, FAILSAFE_ARTIFACT_ID).ifPresent(plugins::add);
        for (Plugin plugin : plugins) {
            List<Object> configurations = new ArrayList<>();
            configurations.add(plugin.getConfiguration());
            plugin.getExecutions().forEach(execution -> configurations.add(execution.getConfiguration()));
            boolean inProcess = configurations.stream()
                    .filter(Xpp3Dom.class::isInstance)
                    .map(Xpp3Dom.class::cast)
                    .anyMatch(config -> BooleanUtils.or(new boolean[] {
                            value(project, config, FORK_COUNT).filter("0"::equals).isPresent(),
                            value(project, config, FORK_MODE).filter("never"::equals).isPresent() }));
            if (inProcess) {
                toReturn.add(String.format("%s:%s runs its %s tests in the build JVM (forkCount=0), where no agent attaches",
                        project.getGroupId(), project.getArtifactId(), plugin.getArtifactId()));
            }
        }
        return toReturn;
    }
    /** the child's value with ${property} references read from the project, as Maven will evaluate it */
    private static Optional<String> value(MavenProject project, Xpp3Dom config, String child) {
        return Optional.ofNullable(config.getChild(child))
                .map(Xpp3Dom::getValue)
                .map(raw -> StringUtils.trim(new StringSubstitutor(project.getProperties()::getProperty).replace(raw)));
    }
    private static boolean hasTestSources(MavenProject project) {
        return ArrayUtils.isNotEmpty(new File(project.getBuild().getTestSourceDirectory()).list());
    }
    private static void inject(MavenProject project, String agentJar) {
        if (isAggregator(project)) {
            return;
        }

        String destFile = destFile(project).getAbsolutePath();

        /**
         * quote the whole -javaagent argument so surefire/failsafe keep it as a single token when the agent jar or
         * destfile path contains a space (macOS user dirs, spaced CI workspaces); argLine is tokenized on whitespace,
         * so an unquoted spaced path would be truncated. mirrors jacoco-maven-plugin's own prepare-agent.
         */
        String javaAgent = withTestAgent(org.codehaus.plexus.util.StringUtils.quoteAndEscape("-javaagent:" + agentJar + "=destfile=" + destFile + ",append=true", '"'));

        Set<String> agentPropertyNames = jacocoAgentPropertyNames(project);
        String argLineProperty = StringUtils.trimToEmpty(project.getProperties().getProperty(ARG_LINE));

        injectAgent(resolveSurefire(project), javaAgent, agentPropertyNames, argLineProperty, project);
        findDeclaredPlugin(project, FAILSAFE_ARTIFACT_ID).ifPresent(failsafe -> injectAgent(failsafe, javaAgent, agentPropertyNames, argLineProperty, project));

        log.info("[codiqo] injected JaCoCo agent into {} test argLine (destfile: {})", project.getArtifactId(), destFile);
    }
    /** where the injected agent writes the module's coverage, which {@link UninstrumentedModuleGuard} checks for */
    public static File destFile(MavenProject project) {
        return new File(project.getBuild().getDirectory(), JACOCO_EXEC);
    }
    /** a pom module runs no tests, so it gets no agent */
    public static boolean isAggregator(MavenProject project) {
        return POM_PACKAGING.equals(project.getPackaging());
    }
    /**
     * codiqo's test agent writes this JaCoCo agent's coverage while the tests run and records the test threads, so a test
     * JVM the whole-fork timeout kills keeps both (TestRecords). It transforms no class, so it goes before JaCoCo, which
     * stays last for the reason appendAgent gives.
     */
    private static String withTestAgent(String jacocoAgent) {
        String testAgent = StringUtils.trimToEmpty(System.getProperty(CoverageInjectorConfig.PROP_TEST_AGENT));
        if (StringUtils.isNotEmpty(testAgent)) {
            return org.codehaus.plexus.util.StringUtils.quoteAndEscape(testAgent, '"') + StringUtils.SPACE + jacocoAgent;
        }
        return jacocoAgent;
    }
    private static void injectAgent(Plugin plugin, String javaAgent, Set<String> agentPropertyNames, String argLineProperty, MavenProject project) {
        /**
         * append to the plugin-level argLine, which reaches the executions the lifecycle adds later (surefire's
         * default-test), and to every declared execution. A declared execution already carries its own merged copy of
         * the plugin configuration by the time this participant runs, so the plugin-level value never reaches it:
         * Jetty's failsafe integration-test execution ran with the bare ${argLine} and wrote no coverage. An
         * execution-level argLine, where one is set, overrides the plugin-level one in the same way.
         */
        Xpp3Dom config = (Xpp3Dom) plugin.getConfiguration();
        if (Objects.isNull(config)) {
            config = new Xpp3Dom(CONFIGURATION);
            plugin.setConfiguration(config);
        }
        /**
         * read from the plugin list, never through getPluginsAsMap(): that builds and caches the module's plugin map,
         * which addPlugin never clears, so a plugin a later participant adds would be missing from
         * MavenProject.getPlugin for the rest of the build
         */
        boolean bound = project.getBuild().getPlugins().contains(plugin);
        appendAgent(config, javaAgent, agentPropertyNames, argLineProperty, project, bound);

        for (PluginExecution execution : plugin.getExecutions()) {
            Xpp3Dom executionConfig = (Xpp3Dom) execution.getConfiguration();
            if (Objects.isNull(executionConfig)) {
                executionConfig = new Xpp3Dom(CONFIGURATION);
                execution.setConfiguration(executionConfig);
            }
            appendAgent(executionConfig, javaAgent, agentPropertyNames, argLineProperty, project, bound);
        }
    }
    private static void appendAgent(Xpp3Dom config, String javaAgent, Set<String> agentPropertyNames, String argLineProperty, MavenProject project, boolean bound) {
        /**
         * the agent deliberately goes LAST: running jacoco before another transforming -javaagent (e.g. allure's
         * aspectjweaver) was verified to destroy recording in that JVM entirely (a server module went from 448 covered
         * methods to 0), while jacoco-last only shifts the class ids of the few classes the other agent rewrites — those
         * are excluded from coverage by the analysis-side mismatch guard
         */
        Xpp3Dom argLine = config.getChild(ARG_LINE);
        if (Objects.isNull(argLine)) {
            argLine = new Xpp3Dom(ARG_LINE);
            config.addChild(argLine);

            /**
             * with no explicit argLine surefire falls back to the ${argLine} PROJECT property; the injected value
             * replaces that fallback, so a static argLine property (JVM opts some projects define there) must be
             * carried over, without the agent's own tokens for the reason stripAgentPropertyTokens gives
             */
            String carried = stripAgentPropertyTokens(argLineProperty, agentPropertyNames);
            defineLonePropertyReference(carried, project, bound);
            argLine.setValue(StringUtils.isBlank(carried) ? javaAgent : carried + StringUtils.SPACE + javaAgent);
            return;
        }

        String base = stripAgentPropertyTokens(StringUtils.defaultString(argLine.getValue()), agentPropertyNames);
        defineLonePropertyReference(base, project, bound);
        argLine.setValue(StringUtils.isBlank(base) ? javaAgent : base + " " + javaAgent);
    }
    /**
     * Defines, as empty, the property named by the value the agent is appended to (an argLine once the agent's own
     * property tokens are stripped, or the argLine project property an argLine is created from) when that value is one
     * ${name} reference and nothing else, and the project does not define the property. Maven drops such an argLine: its
     * parameter evaluator returns null for an expression it cannot resolve when that expression is the whole value, and
     * the test JVM starts without one. Appending the agents makes the value a composite, in which Maven leaves an
     * unresolved expression as literal text, and the test JVM then refuses to start on it: spring-ai declares
     * {@code <argLine>${surefireArgLine}</argLine>} and defines the property nowhere, and every module's tests died with
     * "The forked VM terminated without properly saying goodbye", so every commit was excluded as a build failure.
     *
     * <p>The value is read exactly as Maven's {@code stripTokens} reads one, so this matches the values Maven treats as
     * one expression. The empty value keeps Maven's own outcome for the argLine. A system or user property of that name
     * still wins, since the evaluator reads those before the project's properties, and so does a plugin that sets the
     * property unconditionally during the build, since the expression is evaluated when the test mojo runs; one that sets
     * it only while it is undefined now finds it defined and leaves it empty. The definition is a project property, so
     * every other ${name} of the module resolves to empty as well where it stayed literal text or left a parameter unset,
     * in another plugin's configuration or in a filtered resource; that is why each one is logged, and why a plugin the
     * module only manages ({@code bound} false: failsafe in a parent's pluginManagement that the module never binds)
     * defines nothing. This participant runs before the per-test timeout injector ({@link #PARTICIPANT_PRIORITY}), which
     * applies the same rule to the raw argLine for a run without coverage.
     */
    private static void defineLonePropertyReference(String value, MavenProject project, boolean bound) {
        if (BooleanUtils.and(new boolean[] { bound, value.startsWith(StringSubstitutor.DEFAULT_VAR_START), value.indexOf(StringSubstitutor.DEFAULT_VAR_END) == value.length() - StringSubstitutor.DEFAULT_VAR_END.length() })) {
            String name = value.substring(StringSubstitutor.DEFAULT_VAR_START.length(), value.length() - StringSubstitutor.DEFAULT_VAR_END.length());
            if (BooleanUtils.and(new boolean[] { StringUtils.isNotEmpty(name), Objects.isNull(project.getProperties().getProperty(name)) })) {
                project.getProperties().setProperty(name, StringUtils.EMPTY);
                log.info("[codiqo] defined {} as empty in {}: without the skipped agent's tokens the test argLine is that one undefined reference, which the appended agent would leave as text", name, project.getArtifactId());
            }
        }
    }
    private static String stripAgentPropertyTokens(String argLine, Set<String> agentPropertyNames) {
        /**
         * the analysis fork runs with -Djacoco.skip=true, so the project's prepare-agent never populates its agent
         * property — a leftover @{argLine}/${propertyName} reference would reach the test JVM as literal text and
         * abort the fork with "Unrecognized option"
         */
        Map<String, String> removed = agentPropertyNames.stream().collect(Collectors.toMap(Function.identity(), name -> StringUtils.EMPTY));
        String toReturn = substitutor(removed, StringSubstitutor.DEFAULT_VAR_START).replace(argLine);
        return substitutor(removed, LATE_PROPERTY_START).replace(toReturn).trim();
    }
    /** only the agent's properties are removed: every other token, a {@code ${name:-x}} lookalike included, stays as written */
    private static StringSubstitutor substitutor(Map<String, String> removed, String prefix) {
        return new StringSubstitutor(removed, prefix, StringSubstitutor.DEFAULT_VAR_END).setValueDelimiterMatcher(null).setPreserveEscapes(true);
    }
    private static Set<String> jacocoAgentPropertyNames(MavenProject project) {
        Set<String> toReturn = new HashSet<>();
        toReturn.add(ARG_LINE);

        List<Plugin> declared = new ArrayList<>(project.getBuild().getPlugins());
        PluginManagement pluginManagement = project.getBuild().getPluginManagement();
        if (Objects.nonNull(pluginManagement)) {
            declared.addAll(pluginManagement.getPlugins());
        }

        declared.stream().filter(JacocoAgentInjector::isJacoco).forEach(plugin -> {
            addPropertyName(toReturn, (Xpp3Dom) plugin.getConfiguration());
            plugin.getExecutions().forEach(execution -> addPropertyName(toReturn, (Xpp3Dom) execution.getConfiguration()));
        });
        return toReturn;
    }
    private static void addPropertyName(Set<String> names, Xpp3Dom config) {
        if (Objects.nonNull(config)) {
            Xpp3Dom propertyName = config.getChild(PROPERTY_NAME);
            if (Objects.nonNull(propertyName) && StringUtils.isNotBlank(propertyName.getValue())) {
                names.add(propertyName.getValue().trim());
            }
        }
    }
    private static Plugin resolveSurefire(MavenProject project) {
        Optional<Plugin> declared = findDeclaredPlugin(project, SUREFIRE_ARTIFACT_ID);
        if (declared.isPresent()) {
            return declared.get();
        }

        Plugin created = new Plugin();
        created.setGroupId(MAVEN_PLUGINS_GROUP_ID);
        created.setArtifactId(SUREFIRE_ARTIFACT_ID);
        project.getBuild().addPlugin(created);
        return created;
    }
    private static Optional<Plugin> findDeclaredPlugin(MavenProject project, String artifactId) {
        Optional<Plugin> inBuild = project.getBuild().getPlugins().stream()
                .filter(plugin -> artifactId.equals(plugin.getArtifactId()))
                .findFirst();
        if (inBuild.isPresent()) {
            return inBuild;
        }

        PluginManagement pluginManagement = project.getBuild().getPluginManagement();
        if (Objects.nonNull(pluginManagement)) {
            return pluginManagement.getPlugins().stream()
                    .filter(plugin -> artifactId.equals(plugin.getArtifactId()))
                    .findFirst();
        }
        return Optional.empty();
    }
    private static boolean isJacoco(Plugin plugin) {
        return BooleanUtils.and(new boolean[] { JACOCO_GROUP_ID.equals(plugin.getGroupId()), JACOCO_MAVEN_PLUGIN_ARTIFACT_ID.equals(plugin.getArtifactId()) });
    }
}
