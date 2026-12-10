package io.codiqo.maven.coverage;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.jar.JarFile;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.text.StringSubstitutor;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.model.path.DefaultPathTranslator;
import org.apache.maven.model.path.PathTranslator;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.sisu.Priority;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import lombok.extern.slf4j.Slf4j;

/**
 * core extension that makes codiqo the sole owner of coverage in the analysis fork: the fork runs with
 * -Djacoco.skip=true (the project's own jacoco is skipped, whatever its shape — per-module, aggregated destFile, or
 * misconfigured — and pinned skipped on every module, since a POM's own skip setting overrides the property,
 * skipProjectJacoco), and this participant attaches the JaCoCo agent to the surefire/failsafe fork of EVERY non-pom
 * reactor module with a uniform per-module destfile. an argLine reference to the project's agent property
 * (@{argLine}, ${argLine}, or a configured propertyName) is pointed, before the agent is appended, at codiqo's copy of
 * the property's value as the POM defines it, and a JaCoCo agent the argLine holds is removed
 * (resolveAgentPropertyTokens, withoutJacocoAgents), so none of the project's JaCoCo agents reaches a test JVM through
 * them. it runs inside the codiqo-forked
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
     * timeout injector's ({@code JUnitTimeoutInjector}). Only this participant resolves the project's JaCoCo agent
     * tokens, so only it can see that {@code <argLine>@{argLine} ${x}</argLine>} is the lone reference ${x} when they hold
     * nothing:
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

    /**
     * a reference filled in after this participant runs, ending a text: a late one surefire fills in,
     * {@code @{argLine}}, or an early one Maven's parameter evaluator fills in when the test mojo runs, ${x}
     */
    private static final Pattern TRAILING_REFERENCE = Pattern.compile("[@$]\\{[^}]*}$");
    /**
     * the prefix of the project properties that keep each JaCoCo agent property's value as the POM defines it for the
     * test argLine to refer to (resolveAgentPropertyTokens): codiqo's own names, which no plugin of the build writes
     */
    private static final String FROZEN_PROPERTY_PREFIX = "codiqo.frozen.";
    /**
     * an expression as Maven's parameter evaluator pairs one in a text: a ${ and the first closing brace after it, an
     * escaped {@code $${x}} included. A ${ with no closing brace after it is no expression: the text after the last
     * expression is plain text to the evaluator, whatever it holds, a ${ never closed included, and so is the whole text
     * where it has none ({@link #dollarTailStart})
     */
    private static final Pattern MAVEN_EXPRESSION = Pattern.compile("\\$\\{[^}]*}");
    /** what Maven's parameter evaluator reads as one {@code $} after the last expression of a text ({@link #readText}) */
    private static final String MAVEN_DOLLAR_ESCAPE = "$$";
    private static final String MAVEN_DOLLAR = "$";
    /** the prefix of the project context keys that mark a message logged for the module ({@link #logOnce}) */
    private static final String LOGGED_CONTEXT_PREFIX = "codiqo.logged.";
    private static final String JAVA_AGENT = "-javaagent:";
    private static final Pattern WHITESPACE = Pattern.compile("\\s");
    private static final char ARGUMENT_SEPARATOR = ' ';
    private static final String QUOTES = "'\"";
    private static final char QUOTE = '"';
    /** what makes codiqo quote its own agent argument: a character surefire would split it at or take out of it */
    private static final char[] QUOTING_TRIGGERS = ArrayUtils.add(QUOTES.toCharArray(), ARGUMENT_SEPARATOR);
    private static final char ESCAPE = '\\';
    /**
     * the argument a removed JaCoCo agent leaves in its place where a backslash's escape runs into or out of it
     * (withoutJacocoAgents): a system property nothing reads, whose leading dash ends an escape that runs into it, as the
     * agent's did, and which ends in a backslash, passing the escape on, where the agent did
     */
    private static final String STAND_IN = "-Dcodiqo.removedJacocoAgent=true";
    private static final String AGENT_OPTIONS_SEPARATOR = "=";
    private static final String JACOCO = "jacoco";
    /**
     * the options only JaCoCo's agent reads, among the comma-separated {@code key=value} options of a
     * {@code -javaagent:<jar>=<options>} argument: the agent options JaCoCo documents, less those another agent may read
     * as well (includes, output, port and the like)
     */
    private static final Set<String> JACOCO_ONLY_OPTIONS = Set.of("destfile", "exclclassloader", "inclbootstrapclasses", "inclnolocationclasses", "sessionid", "dumponexit", "classdumpdir");
    /**
     * where isJacocoAgent splits agent options, at every comma, keeping every part untrimmed, of which it reads only
     * those written as {@code key=}: JaCoCo's agent splits its options only at a comma followed by such a key
     * ({@code ,(?=[a-zA-Z0-9_\-]+=)}), so {@code includes=a,b} is one option to it and a {@code  destfile=} after a
     * space stays in the option before, while a JaCoCo-only key right after a comma starts an option of its own to both.
     * Trimmed, or with a bare {@code dumponexit} counted, another agent's options would read as JaCoCo's and that agent
     * would be cut out of the test JVM's arguments.
     */
    private static final char AGENT_OPTIONS_DELIMITER = ',';
    /**
     * Maven's own rule for aligning a path the POM gives to the module's directory, the one its parameter evaluator
     * also applies to a File parameter such as surefire's workingDirectory: whole where it is absolute, from the drive's
     * root where it is drive-relative on Windows, and from the module's directory otherwise, {@code ..} taken out
     */
    private static final PathTranslator PATHS = new DefaultPathTranslator();
    private static final String MAVEN_PLUGINS_GROUP_ID = "org.apache.maven.plugins";
    private static final String SUREFIRE_ARTIFACT_ID = "maven-surefire-plugin";
    private static final String FAILSAFE_ARTIFACT_ID = "maven-failsafe-plugin";

    private static final String JACOCO_GROUP_ID = "org.jacoco";
    private static final String JACOCO_MAVEN_PLUGIN_ARTIFACT_ID = "jacoco-maven-plugin";
    private static final String SKIP = "skip";

    private static final String CONFIGURATION = "configuration";
    private static final String ARG_LINE = "argLine";
    private static final String PROPERTY_NAME = "propertyName";
    private static final String JACOCO_PROPERTY_NAME = "jacoco.propertyName";
    private static final String PREMAIN_CLASS = "Premain-Class";
    /** the package of every JaCoCo runtime's agent class, {@code org.jacoco.agent.rt.internal_<hash>.PreMain} */
    private static final String JACOCO_PREMAIN_PACKAGE = "org.jacoco.agent.rt.";
    private static final String JACOCO_EXEC = "jacoco.exec";
    private static final String POM_PACKAGING = "pom";
    private static final String FORK_COUNT = "forkCount";
    private static final String FORK_MODE = "forkMode";
    private static final String WORKING_DIRECTORY = "workingDirectory";

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        String agentJar = System.getProperty(CoverageInjectorConfig.PROP_AGENT_JAR);
        if (StringUtils.isNotBlank(agentJar)) {
            for (MavenProject project : session.getAllProjects()) {
                inject(session, project, agentJar.trim());
                skipProjectJacoco(project);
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
        List<String> toReturn = Lists.newArrayList();
        List<Plugin> plugins = Lists.newArrayList();
        findDeclaredPlugin(project, SUREFIRE_ARTIFACT_ID).ifPresent(plugins::add);
        findDeclaredPlugin(project, FAILSAFE_ARTIFACT_ID).ifPresent(plugins::add);
        for (Plugin plugin : plugins) {
            List<Object> configurations = Lists.newArrayList();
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
    private static void inject(MavenSession session, MavenProject project, String agentJar) {
        if (isAggregator(project)) {
            return;
        }

        String destFile = destFile(project).getAbsolutePath();

        String javaAgent = withTestAgent(javaAgentArgument(agentJar + "=destfile=" + destFile + ",append=true"));

        /**
         * a reference to one of the JaCoCo agent properties: early, {@code ${name}}, unless Maven's {@code $${name}}
         * escapes it, or late, {@code @{name}}, which surefire fills in whatever precedes it, a {@code $} included; its
         * opening, {@code ${} or {@code @{}, is the first group and the name the second
         */
        Pattern agentPropertyReferences = Pattern.compile("((?<!\\$)\\$\\{|@\\{)(" + jacocoAgentPropertyNames(session, project).stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")}");

        /**
         * the value codiqo keeps of each agent property a reference uses, made, defined as a project property and
         * logged where the first reference to it is resolved, so that what codiqo logs it removed from a property is
         * what a test JVM would otherwise have got
         */
        Map<String, String> frozen = Maps.newHashMap();
        UnaryOperator<String> agentProperties = name -> frozen.computeIfAbsent(name, key -> {
            String value = agentPropertyValue(key, agentPropertyReferences, project, UnaryOperator.identity());
            project.getProperties().setProperty(FROZEN_PROPERTY_PREFIX + key, value);
            return value;
        });

        /**
         * the value surefire's ${argLine} fallback reads, which a created argLine replaces, as the test JVM gets it
         * ({@link #readPropertyValue}): Maven's parameter evaluator reads a system or user property (-DargLine,
         * .mvn/maven.config) ahead of the project's, so the project's own build passes that one, while surefire fills a
         * late @{argLine}, in either, from the project's properties alone. It is read only where an argLine is created,
         * so that what codiqo logs it removed is what the test JVM would otherwise have got.
         */
        Supplier<String> fallbackArgLine = () -> sessionProperty(session, ARG_LINE)
                .map(value -> withoutJacocoAgents(resolveAgentPropertyTokens(readPropertyValue(value.trim()), agentPropertyReferences, agentProperties), "the argLine property given to Maven", project))
                .orElseGet(() -> agentPropertyValue(ARG_LINE, agentPropertyReferences, project, JacocoAgentInjector::readPropertyValue));

        UnaryOperator<String> resolved = argLine -> resolveAgentPropertyTokens(argLine, agentPropertyReferences, agentProperties);
        injectAgent(resolveSurefire(project), javaAgent, resolved, fallbackArgLine, project);
        findDeclaredPlugin(project, FAILSAFE_ARTIFACT_ID).ifPresent(failsafe -> injectAgent(failsafe, javaAgent, resolved, fallbackArgLine, project));

        log.info("[codiqo] injected JaCoCo agent into {} test argLine (destfile: {})", project.getArtifactId(), destFile);
    }
    /**
     * Pins {@code skip} to true on the module's own jacoco-maven-plugin, on the plugin and on each of its executions, so
     * that no goal of it runs in the fork, as -Djacoco.skip=true intends. A POM that skips coverage along with the tests,
     * {@code <skip>${skipTests}</skip>}, overrides that property, and the test run passes -DskipTests=false, so every
     * goal of it ran anyway. check reads {@code ${project.build.directory}/jacoco.exec} unless told otherwise, which is
     * where codiqo's agent writes ({@link #destFile}), and held codiqo's coverage to the project's thresholds: codiqo's
     * agent records with none of the project's agent options, and a run codiqo holds may stop before every test ran, so a
     * check the project's own build passes failed the fork with "Coverage checks have not been met" and the commit went
     * down as a build failure. instrument instrumented the classes offline, and where the project's JaCoCo is not the
     * version of codiqo's agent their probes went to the project's own data file, so codiqo's held no coverage for the
     * module's production classes (seen with a project on 0.8.13, older than codiqo's agent; on one version the offline
     * runtime hands its probes to codiqo's agent). Pinning check alone fell short: an execution that runs check beside
     * report skips both, so the project's jacoco ran in such a fork only in part, where every other project's runs not at
     * all. What the project's jacoco gave the rest of its build is gone with it, as in every other project's fork: its
     * report, for a step that reads one, and the agent prepare-agent puts in its property for a JVM other than
     * surefire's and failsafe's (spring-boot:start, Tycho's test runner), which codiqo's agent does not reach. A declared execution
     * carries its own merged copy of the plugin's configuration, which is the one an execution-bound goal reads, while a
     * goal invoked by name reads the plugin's, so both are set, each set back once changed. An aggregator is pinned as
     * well: a root POM may merge every module's jacoco.exec, codiqo's data, and check the merged file. A plugin the module
     * only manages runs nowhere and is left alone.
     */
    private static void skipProjectJacoco(MavenProject project) {
        for (Plugin plugin : project.getBuild().getPlugins()) {
            if (isJacoco(plugin)) {
                plugin.setConfiguration(withSkip(plugin.getConfiguration()));
                plugin.getExecutions().forEach(execution -> execution.setConfiguration(withSkip(execution.getConfiguration())));

                log.info("[codiqo] skipped the jacoco-maven-plugin of {} (executions {})", project.getArtifactId(), plugin.getExecutions().stream().map(PluginExecution::getId).toList());
            }
        }
    }
    private static Xpp3Dom withSkip(Object configuration) {
        Xpp3Dom toReturn = Optional.ofNullable((Xpp3Dom) configuration).orElseGet(() -> new Xpp3Dom(CONFIGURATION));

        Xpp3Dom skip = toReturn.getChild(SKIP);
        if (Objects.isNull(skip)) {
            skip = new Xpp3Dom(SKIP);
            toReturn.addChild(skip);
        }
        skip.setValue(Boolean.TRUE.toString());
        return toReturn;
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
            return javaAgentArgument(Strings.CS.removeStart(testAgent, JAVA_AGENT)) + StringUtils.SPACE + jacocoAgent;
        }
        return jacocoAgent;
    }
    /**
     * A -javaagent argument of a test argLine, its jar and options in quotes when they hold a space or a quote (macOS
     * user directories, spaced CI workspaces, an apostrophe in a user's name), so surefire, which splits the argLine at
     * spaces and takes quotes out of it, keeps it one argument as written; plexus' default quotes for a space alone, and
     * a lone {@code '} in the path left surefire an argLine it refuses. A {@code "} in the path is escaped as
     * {@code \"}, which surefire passes on whole, backslash included, so the JVM does not find a jar whose path holds
     * one. The
     * quotes open after -javaagent:, never before it: surefire carries the escape of a backslash that ends the argument
     * before this one across the spaces in between, and reads a quote it reaches as a character of the argument, so
     * after {@code -Djava.io.tmpdir=C:\temp\} an argument that opened with a quote would leave one never closed and
     * surefire would refuse the argLine, failing every test fork. The dash ends that escape, as any character but a quote
     * does.
     */
    private static String javaAgentArgument(String agentAndOptions) {
        return JAVA_AGENT + org.codehaus.plexus.util.StringUtils.quoteAndEscape(agentAndOptions, QUOTE, new char[] { QUOTE }, QUOTING_TRIGGERS, ESCAPE, false);
    }
    private static void injectAgent(Plugin plugin, String javaAgent, UnaryOperator<String> resolved, Supplier<String> fallbackArgLine, MavenProject project) {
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
        appendAgent(config, javaAgent, resolved, fallbackArgLine, project, bound);

        for (PluginExecution execution : plugin.getExecutions()) {
            Xpp3Dom executionConfig = (Xpp3Dom) execution.getConfiguration();
            if (Objects.isNull(executionConfig)) {
                executionConfig = new Xpp3Dom(CONFIGURATION);
                execution.setConfiguration(executionConfig);
            }
            appendAgent(executionConfig, javaAgent, resolved, fallbackArgLine, project, bound);
        }
    }
    private static void appendAgent(Xpp3Dom config, String javaAgent, UnaryOperator<String> resolved, Supplier<String> fallbackArgLine, MavenProject project, boolean bound) {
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
        }

        if (BooleanUtils.and(new boolean[] { StringUtils.isBlank(argLine.getValue()), ObjectUtils.notEqual(Xpp3Dom.SELF_COMBINATION_OVERRIDE, argLine.getAttribute(Xpp3Dom.SELF_COMBINATION_MODE_ATTRIBUTE)) })) {
            /**
             * with no explicit argLine surefire falls back to ${argLine}, and so it does with a blank one
             * ({@code <argLine/>}), which Maven fills with the parameter's default as it fills a missing one, unless
             * {@code combine.self="override"} keeps it empty; the injected value replaces that fallback, so a static
             * argLine property (JVM opts some projects define there) must be carried over, as fallbackArgLine reads it.
             * It is carried as text, not as a late reference: Maven evaluates an expression the fallback's value holds
             * when the test mojo runs (a ${x} the POM defines nowhere, which defineLonePropertyReference then defines),
             * and only text in the configuration is evaluated, while a late reference would hand that expression to the
             * test JVM as literal text. The value is written back as text Maven reads into what the fallback passed on
             * ({@link #writeText}): a {@code -Dpattern=a$$b} the fallback passed on whole reached the test JVM as
             * {@code a$b} otherwise, in the fork alone
             */
            String carried = fallbackArgLine.get();
            defineLonePropertyReference(carried, project, bound);
            argLine.setValue(writeText(StringUtils.isBlank(carried) ? javaAgent : carried + StringUtils.SPACE + javaAgent));
            return;
        }

        String base = withoutJacocoAgents(resolved.apply(readText(StringUtils.defaultString(argLine.getValue()))), "a test argLine", project);
        defineLonePropertyReference(base, project, bound);
        argLine.setValue(writeText(StringUtils.isBlank(base) ? javaAgent : base + StringUtils.SPACE + javaAgent));
    }
    /**
     * Defines, as empty, the property named by the value the agent is appended to (an argLine once the agent's own
     * property tokens are resolved, or the ${argLine} value an argLine is created from) when that value is one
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
                log.info("[codiqo] defined {} as empty in {}: with the agent's own tokens resolved the test argLine is that one undefined reference, which the appended agent would leave as text", name, project.getArtifactId());
            }
        }
    }
    /**
     * Points each reference to a JaCoCo agent property at the property codiqo keeps that property's value as the POM
     * defines it in ({@link #FROZEN_PROPERTY_PREFIX}, {@link #agentPropertyValue}), keeping its kind, an early ${name} or a
     * late {@code @{name}}, or removes it where that value is empty.
     *
     * <p>Left in place, the reference goes wrong either way. A property nothing defines reaches the test JVM as literal
     * text and aborts the fork with "Unrecognized option" in every module that does not bind prepare-agent, the only
     * one that defines it, as empty, when skipped. A defined one is filled in from whatever the build has put there by
     * the time the test mojo runs (an early reference Maven still finds in the configuration, whose property the POM
     * does not define, since Maven fills in those it does while it reads the POM) or its JVM starts (a late one): the
     * project's own agent, from a prepare-agent whose own {@code <skip>${skipTests}</skip>} overrides the fork's
     * -Djacoco.skip=true (the test run passes -DskipTests=false), which aborts the test JVM beside codiqo's
     * ({@link #withoutJacocoAgents}), or another coverage plugin's, which rewrites every class ahead of codiqo's JaCoCo,
     * so that no class's recorded id matches the compiled class the analysis checks it against, and the module's
     * coverage is excluded. Removed instead, it drops the static JVM options projects keep in the property
     * ({@code --add-opens}, {@code -Xmx}), which their own build passes to the test JVM, and the tests that need them fail
     * in the fork alone (an InaccessibleObjectException where an {@code --add-opens} is missing).
     *
     * <p>The value is referred to, not pasted in, and each reference keeps its kind, so it is evaluated as the project's
     * own build evaluates the original: surefire fills a late reference in raw, after Maven's parameter evaluator has
     * run, and Maven evaluates an early one when the test mojo runs, expressions in the value included, while text pasted
     * into the argLine would be evaluated again ({@code $$} read as {@code $}, a value's trailing {@code $} escaping the
     * reference after it). An early reference turned late would also reach the test JVM as literal text through a
     * surefire older than 2.17, which fills none. The kept value is the one a late reference reads, raw, so an early one
     * reads a {@code $$} of it as the original only where a removed agent took no expression with it
     * ({@link #readPropertyValue}); an early reference left in the configuration names a property the POM does not
     * define, which holds nothing, unless an extension defined it after Maven read the POM. An empty value's reference is removed, which leaves a lone reference
     * after it for defineLonePropertyReference. A reference that is an argument of its own as surefire splits the
     * argLine ({@link #arguments}), unquoted with nothing glued to it, and that the escape of a backslash ending the
     * argument before it may run into ({@link #escapeMayRunOn}) gets {@link #STAND_IN} ahead of it, or in its place
     * where it is removed: in the project's own build prepare-agent's agent opens the value filled in there and ends
     * that escape, while the value codiqo refers to opens with the POM's own text, which may open with a quote. A
     * reference inside an argument takes no stand-in, which would join the text around it: glued to other text
     * ({@code @{argLine}${jacocoArgs}}), or in quotes, where it was once read off the spaces around it and
     * {@code "-Dchild.args=@{extra} @{argLine}"} handed the test JVM a property holding the stand-in. What a plugin
     * writes into the agent property during the build is not carried.
     */
    private static String resolveAgentPropertyTokens(String argLine, Pattern references, UnaryOperator<String> agentProperties) {
        /**
         * the text of the argument before each argument, keyed by the argument's exact span: a reference whose own span
         * is one of these is an argument of its own as surefire splits it, while one glued to other text or inside
         * quotes matches none, and so takes no stand-in. The whitespace is made spaces first, as surefire does, which
         * keeps every offset where it was in argLine.
         */
        Optional<List<Argument>> split = arguments(WHITESPACE.matcher(argLine).replaceAll(StringUtils.SPACE));
        Map<Pair<Integer, Integer>, String> textBefore = Maps.newHashMap();
        String previous = StringUtils.EMPTY;
        for (Argument argument : split.orElseGet(List::of)) {
            textBefore.put(Pair.of(argument.getStart(), argument.getEnd()), previous);
            previous = argument.getText();
        }

        return references.matcher(argLine).replaceAll(match -> {
            String name = match.group(2);
            String toReturn = StringUtils.isEmpty(agentProperties.apply(name)) ? StringUtils.EMPTY : match.group(1) + FROZEN_PROPERTY_PREFIX + name + StringSubstitutor.DEFAULT_VAR_END;

            /**
             * where the text does not split, a quote in it unclosed, the spaces around the reference are all there is to
             * go by: a value filled in later may end in a backslash that escapes that quote, so surefire splits what
             * codiqo cannot, and a reference after such a value is an argument of its own there and needs the stand-in
             */
            Optional<String> before = split.isPresent()
                    ? Optional.ofNullable(textBefore.get(Pair.of(match.start(), match.end())))
                    : Optional.of(argLine.substring(0, match.start()))
                            .filter(text -> BooleanUtils.and(new boolean[] { StringUtils.isWhitespace(StringUtils.right(text, 1)), StringUtils.isWhitespace(StringUtils.left(argLine.substring(match.end()), 1)) }))
                            .map(text -> StringUtils.stripEnd(text, null));
            if (before.filter(JacocoAgentInjector::escapeMayRunOn).isPresent()) {
                toReturn = StringUtils.trim(STAND_IN + StringUtils.SPACE + toReturn);
            }
            return Matcher.quoteReplacement(toReturn);
        }).trim();
    }
    /**
     * Removes every JaCoCo agent argument from an argLine codiqo's agent is appended to, or from a value one is built
     * from. Two JaCoCo agents cannot share a JVM: on Java 9 and later every JaCoCo agent, whatever its version, defines
     * its runtime as the class java.lang.$JaCoCo, so the second one's premain fails with "attempted duplicate class
     * definition for java.lang.$JaCoCo" and the JVM aborts before any test runs (seen with a 0.8.13 and a 0.8.16 agent
     * ahead of codiqo's 0.8.16). A JaCoCo agent the project wrote into its argLine or an agent property by hand would
     * therefore fail every test fork with "The forked VM terminated without properly saying goodbye", in the fork alone,
     * since the project's own build runs that agent by itself.
     *
     * <p>The argLine is split into arguments as surefire splits it ({@link #arguments}), so an agent named inside another
     * option ({@code -Dit.agent=-javaagent:...}) is not an argument of its own, and an argument is a JaCoCo agent when its
     * jar's file name holds {@code jacoco} or its options hold one only JaCoCo reads, such as destfile
     * ({@link #isJacocoAgent}): the agent ships as org.jacoco.agent-&lt;version&gt;-runtime.jar and jacocoagent.jar, and
     * copies of it usually keep the name, while one copied under a name of the project's own choosing is still given its
     * destfile; the directories it sits in say nothing (a checkout under a jacoco-tools directory holds other agents).
     * Failing both, a jar already there is JaCoCo's when its manifest names JaCoCo's agent as the Premain-Class: the
     * compile run makes a copy into target/ before the test run reads the build. Every other agent the
     * argLine keeps is logged, so a test JVM that fails beside codiqo's agent can be traced to it. Each agent is cut
     * out of the text, so every other argument keeps its own quotes, which hold together a path Maven fills in later
     * ({@code "-javaagent:${org.mockito:mockito-core:jar}"} under a local repository with a space in it). An argLine
     * without one is left exactly as it was, and so is one with a quote it never closes, for surefire to meet as it does
     * in the project's own build. An agent a backslash's escape may run into ({@link #escapeMayRunOn}: the argument before
     * it ends in a backslash, or in a reference whose value may) or runs out of leaves {@link #STAND_IN} in its place:
     * surefire carries a backslash's escape across the spaces after it to the next character, where the agent's leading
     * dash ended it, so cut out bare the agent would hand the escape of the argument before it to the argument after it
     * ({@code -Djava.io.tmpdir=C:\temp\ -javaagent:... "-Dfoo=a b"}), whose opening quote surefire would then read as a
     * character of it, leaving a quote never closed and an argLine it refuses; and an agent ending in a backslash would
     * take with it the escape it passed on.
     */
    private static String withoutJacocoAgents(String argLine, String where, MavenProject project) {
        if (Strings.CS.contains(argLine, JAVA_AGENT)) {
            String spaced = WHITESPACE.matcher(argLine).replaceAll(StringUtils.SPACE);
            Optional<List<Argument>> arguments = arguments(spaced);
            if (arguments.isPresent()) {
                List<Argument> agents = arguments.get().stream().filter(argument -> isJacocoAgent(argument.getText(), project)).toList();

                List<String> kept = arguments.get().stream().filter(not(agents::contains)).map(Argument::getText).filter(text -> text.startsWith(JAVA_AGENT)).toList();
                if (ObjectUtils.isNotEmpty(kept)) {
                    logOnce(project, log::info, String.format("[codiqo] kept the agent %s in %s of %s: neither its jar's name nor its options are JaCoCo's, and its jar names another Premain-Class or is not there yet to read", kept, where, project.getArtifactId()));
                }

                if (ObjectUtils.isNotEmpty(agents)) {
                    logOnce(project, log::info, String.format("[codiqo] removed the project's own JaCoCo agent %s from %s of %s: codiqo's agent is the only one its test JVMs get", agents.stream().map(Argument::getText).toList(), where, project.getArtifactId()));

                    StringBuilder toReturn = new StringBuilder();
                    int from = 0;
                    String before = StringUtils.EMPTY;
                    for (Argument argument : arguments.get()) {
                        if (agents.contains(argument)) {
                            toReturn.append(spaced, from, argument.getStart());

                            boolean escapeOut = Strings.CS.endsWith(argument.getText(), CharUtils.toString(ESCAPE));
                            if (BooleanUtils.or(new boolean[] { escapeMayRunOn(before), escapeOut })) {
                                toReturn.append(STAND_IN);
                                if (escapeOut) {
                                    toReturn.append(ESCAPE);
                                }
                            }
                            from = argument.getEnd();
                        }
                        before = argument.getText();
                    }
                    return toReturn.append(spaced.substring(from)).toString().trim();
                }
            } else {
                logOnce(project, log::warn, String.format("[codiqo] left %s of %s as it is: a quote in it is never closed", where, project.getArtifactId()));
            }
        }
        return argLine;
    }
    /**
     * The value a JaCoCo agent property ({@link #jacocoAgentPropertyNames}, which {@code references} finds) holds as the
     * POM defines it, read before any plugin runs, as the test argLine gets it: read as {@code reading} reads it (raw, as
     * surefire fills a late reference in, or as Maven's parameter evaluator hands the value on,
     * {@link #readPropertyValue}) before anything is removed from it, a reference it holds to another agent property
     * replaced with that property's value, without the references that one holds in turn, a reference to itself
     * removed, and without a JaCoCo agent ({@link #withoutJacocoAgents}); empty where the POM defines none.
     */
    private static String agentPropertyValue(String name, Pattern references, MavenProject project, UnaryOperator<String> reading) {
        String resolved = references.matcher(reading.apply(StringUtils.defaultString(project.getProperties().getProperty(name)))).replaceAll(match -> {
            String other = match.group(2);
            return name.equals(other) ? StringUtils.EMPTY : Matcher.quoteReplacement(references.matcher(StringUtils.defaultString(project.getProperties().getProperty(other))).replaceAll(StringUtils.EMPTY));
        });
        return withoutJacocoAgents(resolved.trim(), "the " + name + " property", project);
    }
    /**
     * whether a backslash's escape may run on past the end of an argument to what follows it: the argument ends in a
     * backslash, or in a reference surefire or Maven's parameter evaluator fills in later with a value that may end in
     * one, such as a property a plugin sets during the build to {@code -Djava.io.tmpdir=C:\tmp\}. The argument is
     * the text as surefire reads it, so a space it ends with came from its quotes and ends no escape run.
     */
    private static boolean escapeMayRunOn(String argument) {
        return BooleanUtils.or(new boolean[] { Strings.CS.endsWith(argument, CharUtils.toString(ESCAPE)), TRAILING_REFERENCE.matcher(argument).find() });
    }
    /**
     * An argLine as Maven's parameter evaluator hands it to the test JVM, where it differs from the text: the evaluator
     * passes the text ahead of each {@code ${...}} expression on raw and reads every {@code $$} after the last one as
     * {@code $}, or every {@code $$} of a text that holds none (checked against Maven's own evaluator:
     * {@code a$$b ${x} c$$d} gives {@code a$$b X c$d}). Removing an expression moves that boundary, so codiqo reads an
     * argLine this way before it removes anything from it and writes the result back with {@link #writeText}: cut out of
     * {@code -Dp=a$$b -javaagent:${settings.localRepository}/...} as written, a JaCoCo agent would leave text with no
     * expression, whose {@code $$} the test JVM would get as {@code $}, in the fork alone. The expressions themselves
     * stay text, for the evaluator to fill in when the test mojo runs.
     */
    private static String readText(String text) {
        int tail = dollarTailStart(text);
        return text.substring(0, tail) + Strings.CS.replace(text.substring(tail), MAVEN_DOLLAR_ESCAPE, MAVEN_DOLLAR);
    }
    /**
     * A property's value as Maven's parameter evaluator hands it on for {@code ${name}}: whole when it holds no
     * expression, and otherwise read from its first ${ on as {@link #readText} reads a text ({@code ${p}} with
     * {@code p} defined as {@code a$$b} gives {@code a$$b}). One value is not matched: where a {@code $} stands right
     * before the value's first ${, the evaluator keeps that {@code $} and fills the expression in, while the same
     * text in the configuration is the escape {@code $${x}}, which Maven passes on as the literal ${x}.
     */
    private static String readPropertyValue(String value) {
        int first = value.indexOf(StringSubstitutor.DEFAULT_VAR_START);
        return first < 0 ? value : value.substring(0, first) + readText(value.substring(first));
    }
    /**
     * The text Maven's parameter evaluator reads into an argLine as {@link #readText} gives it: every {@code $} after
     * its last expression doubled, so that the evaluator gives each back, codiqo's own agent path included.
     */
    private static String writeText(String argLine) {
        int tail = dollarTailStart(argLine);
        return argLine.substring(0, tail) + Strings.CS.replace(argLine.substring(tail), MAVEN_DOLLAR, MAVEN_DOLLAR_ESCAPE);
    }
    /** where the text Maven's parameter evaluator reads {@code $$} in begins: after its last expression, or at the start */
    private static int dollarTailStart(String text) {
        return MAVEN_EXPRESSION.matcher(text).results().mapToInt(MatchResult::end).max().orElse(0);
    }
    /**
     * Logs a message once for the module. The same argLine is cleaned for the plugin and again for each of its
     * executions, which carry their own merged copy of it, and the argLine property is read again, as the argLine
     * fallback reads it, for each argLine created, so each line would otherwise repeat several times per module, and a
     * parent argLine holding the Mockito agent would print its line two or more times on every module.
     */
    private static void logOnce(MavenProject project, Consumer<String> logger, String message) {
        String key = LOGGED_CONTEXT_PREFIX + message;
        if (Objects.isNull(project.getContextValue(key))) {
            project.setContextValue(key, Boolean.TRUE);
            logger.accept(message);
        }
    }
    /**
     * whether an argument is {@code -javaagent:} with a jar whose file name holds {@code jacoco}, with an option only
     * JaCoCo reads ({@link #JACOCO_ONLY_OPTIONS}), or with a jar that names JaCoCo's agent as its Premain-Class
     * ({@link #hasJacocoPremain}); the jar ends at the first {@code =}, as the JVM reads
     * {@code -javaagent:<jar>[=<options>]}
     */
    private static boolean isJacocoAgent(String argument, MavenProject project) {
        if (argument.startsWith(JAVA_AGENT)) {
            String agent = Strings.CS.removeStart(argument, JAVA_AGENT);
            String jar = StringUtils.substringBefore(agent, AGENT_OPTIONS_SEPARATOR);
            boolean jacocoJar = Strings.CI.contains(FilenameUtils.getName(jar), JACOCO);
            boolean jacocoOptions = Arrays.stream(StringUtils.splitPreserveAllTokens(StringUtils.substringAfter(agent, AGENT_OPTIONS_SEPARATOR), AGENT_OPTIONS_DELIMITER))
                    .filter(option -> Strings.CS.contains(option, AGENT_OPTIONS_SEPARATOR))
                    .map(option -> StringUtils.substringBefore(option, AGENT_OPTIONS_SEPARATOR))
                    .anyMatch(JACOCO_ONLY_OPTIONS::contains);
            if (BooleanUtils.or(new boolean[] { jacocoJar, jacocoOptions })) {
                return true;
            }

            /**
             * the test JVM opens a relative jar from the directory it starts in ({@link #workingDirectories}), so the
             * path is joined to each, not normalised the way Maven aligns a POM path: a {@code ..} after a linked
             * directory leads where the link points. A jar that opens with a separator without being absolute (Windows)
             * is opened from the root of the current drive or share instead, which this join does not find, so a
             * renamed JaCoCo copy named that way is kept.
             */
            File path = new File(jar);
            return workingDirectories(project).stream().map(directory -> path.isAbsolute() ? path : new File(directory, jar)).distinct().anyMatch(file -> hasJacocoPremain(file, project));
        }
        return false;
    }
    /**
     * whether an agent jar already there names JaCoCo's agent as its Premain-Class, as every JaCoCo runtime does
     * ({@code org.jacoco.agent.rt.internal_<hash>.PreMain}), whatever the jar is called
     */
    private static boolean hasJacocoPremain(File jar, MavenProject project) {
        if (jar.isFile()) {
            try (JarFile agent = new JarFile(jar)) {
                return Optional.ofNullable(agent.getManifest()).map(manifest -> manifest.getMainAttributes().getValue(PREMAIN_CLASS)).filter(premain -> premain.startsWith(JACOCO_PREMAIN_PACKAGE)).isPresent();
            } catch (IOException err) {
                logOnce(project, log::warn, String.format("[codiqo] took the agent jar %s for one that is not JaCoCo's: its manifest could not be read (%s)", jar, err));
            }
        }
        return false;
    }
    /**
     * The directories the module's test JVMs start in: each surefire or failsafe configuration's workingDirectory, the
     * plugin's and every execution's, read from the effective POM and aligned to the module's directory as Maven aligns
     * a File parameter ({@link #PATHS}); and the module's directory, the parameter's default, where a configuration sets
     * none or the lifecycle adds surefire itself. A relative agent jar is looked for in each, since one argLine reaches
     * every execution that reads the same agent property.
     */
    private static Set<File> workingDirectories(MavenProject project) {
        Set<File> toReturn = Sets.newLinkedHashSet();
        Optional<Plugin> surefire = findDeclaredPlugin(project, SUREFIRE_ARTIFACT_ID);
        if (surefire.isEmpty()) {
            toReturn.add(project.getBasedir());
        }

        Stream.concat(surefire.stream(), findDeclaredPlugin(project, FAILSAFE_ARTIFACT_ID).stream())
                .flatMap(plugin -> Stream.concat(Stream.of(plugin.getConfiguration()), plugin.getExecutions().stream().map(PluginExecution::getConfiguration)))
                .map(config -> Optional.ofNullable((Xpp3Dom) config).flatMap(dom -> value(project, dom, WORKING_DIRECTORY)).filter(StringUtils::isNotBlank))
                .forEach(configured -> toReturn.add(configured.map(directory -> new File(PATHS.alignToBaseDirectory(directory, project.getBasedir()))).orElseGet(project::getBasedir)));
        return toReturn;
    }
    private static Set<String> jacocoAgentPropertyNames(MavenSession session, MavenProject project) {
        Set<String> toReturn = Sets.newHashSet();
        toReturn.add(ARG_LINE);

        /**
         * prepare-agent's propertyName parameter reads the jacoco.propertyName property where no propertyName element
         * sets it, as Maven's parameter evaluator reads it (a system or user property ahead of the project's), so a POM
         * or .mvn/maven.config can name the agent property there alone, and a test argLine referring to it would
         * otherwise get the project's own agent from a prepare-agent that runs anyway
         */
        sessionProperty(session, JACOCO_PROPERTY_NAME).or(() -> Optional.ofNullable(project.getProperties().getProperty(JACOCO_PROPERTY_NAME))).filter(StringUtils::isNotBlank).map(String::trim).ifPresent(toReturn::add);

        List<Plugin> declared = Lists.newArrayList(project.getBuild().getPlugins());
        PluginManagement pluginManagement = project.getBuild().getPluginManagement();
        if (Objects.nonNull(pluginManagement)) {
            declared.addAll(pluginManagement.getPlugins());
        }

        declared.stream().filter(JacocoAgentInjector::isJacoco).forEach(plugin -> {
            addPropertyName(toReturn, (Xpp3Dom) plugin.getConfiguration());
            plugin.getExecutions().forEach(execution -> addPropertyName(toReturn, (Xpp3Dom) execution.getConfiguration()));
        });

        /**
         * a property the POM writes a JaCoCo agent into by hand is one as well, whatever its name: surefire fills a late
         * reference to it ({@code <argLine>@{coverageAgent} -Xmx1g</argLine>}) when the test JVM starts, after this
         * participant has cleaned the argLine's own text, and that agent would abort the JVM beside codiqo's
         */
        for (String name : project.getProperties().stringPropertyNames()) {
            String value = project.getProperties().getProperty(name);
            if (Strings.CS.contains(value, JAVA_AGENT)) {
                arguments(WHITESPACE.matcher(value).replaceAll(StringUtils.SPACE))
                        .filter(found -> found.stream().map(Argument::getText).anyMatch(text -> isJacocoAgent(text, project)))
                        .ifPresent(found -> toReturn.add(name));
            }
        }
        return toReturn;
    }
    /**
     * a property Maven's parameter evaluator reads ahead of the project's: a system property, which -D sets as well,
     * else a user one, the order its evaluator gives them
     */
    private static Optional<String> sessionProperty(MavenSession session, String name) {
        return Optional.ofNullable(session.getSystemProperties().getProperty(name)).or(() -> Optional.ofNullable(session.getUserProperties().getProperty(name)));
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
    /**
     * The arguments of an argLine whose whitespace is all spaces, as surefire 3 splits one after turning every
     * whitespace character into a space (its stripWhitespace, then the translateCommandline of the maven-shared-utils
     * it shades): a space ends an argument, a part in single or double quotes belongs to it whole, without the quotes,
     * wherever in the argument it starts, and a backslash before a quote, inside quotes or out, makes that quote part of
     * the argument and stays in it as well. The escape is read exactly as translateCommandline reads it, a space in
     * between included, since a quote read the other way moves where every later argument ends: a JaCoCo agent with an
     * escaped quote in its options would be cut short, and the remainder left as an argLine surefire refuses with
     * "unbalanced quotes", failing every test fork of a build that passes on its own. codiqo's own agent is written with
     * such escapes (plexus' quoteAndEscape). Each argument comes with its span, which translateCommandline does not give:
     * removing an agent cuts that span out of the text, and an argument written back from its unquoted text would lose
     * the quotes that keep it together. Where only the texts are needed (jacocoAgentPropertyNames) this split is used as
     * well, since a library's beside it would be a second split that has to agree with this one; and the
     * translateCommandline Maven itself carries, plexus-utils', reads no backslash escape at all, so it does not split as
     * surefire does. JacocoAgentInjectorTest holds this split to surefire's own translateCommandline
     * (surefire-shared-utils) on argLines it generates. Empty when a quote is never closed.
     */
    private static Optional<List<Argument>> arguments(String spaced) {
        List<Argument> toReturn = Lists.newArrayList();
        StringBuilder text = new StringBuilder();
        int start = -1;
        char quote = CharUtils.NUL;
        boolean escaped = false;
        for (int i = 0; i < spaced.length(); i++) {
            char c = spaced.charAt(i);
            if (quote == CharUtils.NUL) {
                if (c == ARGUMENT_SEPARATOR) {
                    if (ObjectUtils.isNotEmpty(text)) {
                        toReturn.add(new Argument(start, i, text.toString()));
                        text.setLength(0);
                    }
                    start = -1;
                } else {
                    start = start >= 0 ? start : i;
                    if (BooleanUtils.or(new boolean[] { escaped, StringUtils.indexOf(QUOTES, c) == StringUtils.INDEX_NOT_FOUND })) {
                        text.append(c);
                        escaped = c == ESCAPE;
                    } else {
                        quote = c;
                    }
                }
            } else if (BooleanUtils.or(new boolean[] { escaped, c != quote })) {
                text.append(c);
                escaped = c == ESCAPE;
            } else {
                quote = CharUtils.NUL;
            }
        }

        if (quote == CharUtils.NUL) {
            if (ObjectUtils.isNotEmpty(text)) {
                toReturn.add(new Argument(start, spaced.length(), text.toString()));
            }
            return Optional.of(toReturn);
        }
        return Optional.empty();
    }
    /** an argument of an argLine as surefire splits one: where it starts and ends in the argLine, and its unquoted text */
    private static final class Argument extends ImmutableTriple<Integer, Integer, String> {
        private Argument(int start, int end, String text) {
            super(start, end, text);
        }
        public int getStart() {
            return getLeft();
        }
        public int getEnd() {
            return getMiddle();
        }
        public String getText() {
            return getRight();
        }
    }
}
