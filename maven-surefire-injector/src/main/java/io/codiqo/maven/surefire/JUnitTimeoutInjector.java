package io.codiqo.maven.surefire;

import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.commons.text.StringSubstitutor;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.sisu.Priority;

import lombok.extern.slf4j.Slf4j;

/**
 * core extension that caps every JUnit 5/6 test with a default timeout so a single hanging test does not consume the
 * whole-fork budget and abort the module's analysis. the timeout is delivered as JUnit Platform configuration
 * parameters passed as {@code -D} system properties on the surefire/failsafe {@code argLine} of every non-pom reactor
 * module — JUnit reads configuration parameters from JVM system properties, so this reaches the launcher even in JUnit
 * 6. (the {@code <properties><configurationParameters>} element is NOT usable here: a lifecycle participant that adds it
 * at runtime is silently dropped by surefire's mojo configurator, whereas argLine — the same channel the JaCoCo agent
 * injector uses — is honored.) it runs inside the codiqo-forked build (loaded via maven.ext.class.path); the codiqo
 * plugin supplies the timeout through {@link SurefireInjectorConfig#PROP_PER_TEST_TIMEOUT_SECONDS}; the extension stays
 * inert when that property is absent or non-positive. JUnit 4 and TestNG have no equivalent global default and simply
 * ignore the unknown -D.
 *
 * <p>The timeout is {@code timeout.default}, so test and lifecycle methods are timed alike, and they run on the test
 * framework's own thread ({@code SAME_THREAD}). On a thread of the timeout's own ({@code SEPARATE_THREAD}) the state
 * Spring's test support and other extensions keep per thread was gone: a {@code @DataJpaTest} test ran outside its
 * transaction and committed a row the next test then found, {@code @WithMockUser}'s user was missing, and an embedded
 * broker an extension started that way was null in 69 of one project's 1,347 tests that pass without codiqo. At the
 * timeout JUnit interrupts the test, which ends a sleep, a lock wait or a {@code Future.get} and fails the test, and the
 * fork's {@code -Dmaven.test.failure.ignore=true} tolerates that. A test stuck in something that ignores an interrupt
 * (a blocking socket read, a monitor deadlock, a CPU spin) runs on until the whole-fork {@code surefire.timeout} kills
 * the test JVM: the test agent the coverage injector attaches keeps that JVM's coverage and names the test
 * ({@code TestRecords}), and the commit is scored with its score held. A {@code -D} system property overrides the
 * project's {@code junit-platform.properties}, so a project's own {@code timeout.default} and thread mode are replaced;
 * its own {@code timeout.testable.method.default} or {@code timeout.lifecycle.method.default} is more specific and
 * still wins. {@code codiqo.perTestTimeoutMinutes=0} turns the per-test timeout off.
 */
@Slf4j
@Singleton
@Named("codiqo-junit-timeout-injector")
@Priority(JUnitTimeoutInjector.PARTICIPANT_PRIORITY)
public class JUnitTimeoutInjector extends AbstractMavenLifecycleParticipant {
    /**
     * Sisu ranks the lifecycle participants Maven runs by this, highest first, and it must stay below the coverage
     * injector's ({@code JacocoAgentInjector.PARTICIPANT_PRIORITY}), which has to see each argLine before the timeout
     * flags are appended to it: only it resolves the project's JaCoCo agent tokens, and so only it can tell that
     * {@code @{argLine} ${x}} is the lone reference ${x} when they hold nothing. It is the lowest rank there is, so every
     * other participant ranked with it, those of the project's {@code .mvn/extensions.xml} included, still runs before
     * this one; the coverage injector's Javadoc gives the ranks, and why a POM's build extensions run after both.
     */
    public static final int PARTICIPANT_PRIORITY = Integer.MIN_VALUE;

    private static final String CONFIGURATION = "configuration";
    private static final String ARG_LINE = "argLine";
    private static final String POM_PACKAGING = "pom";
    /**
     * an expression as Maven's parameter evaluator pairs one in a text: a ${ and the first closing brace after it; a ${
     * with no closing brace after it is no expression
     */
    private static final Pattern MAVEN_EXPRESSION = Pattern.compile("\\$\\{[^}]*}");
    /** what Maven's parameter evaluator reads as one {@code $} in configuration text that holds no expression */
    private static final String MAVEN_DOLLAR_ESCAPE = "$$";
    private static final String MAVEN_DOLLAR = "$";

    private static final String TIMEOUT_DEFAULT_KEY = "junit.jupiter.execution.timeout.default";
    private static final String TIMEOUT_THREAD_MODE_KEY = "junit.jupiter.execution.timeout.thread.mode.default";
    private static final String SAME_THREAD = "SAME_THREAD";

    @Override
    public void afterProjectsRead(MavenSession session) {
        long timeoutSeconds = NumberUtils.toLong(System.getProperty(SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS), 0L);
        if (timeoutSeconds > 0L) {
            for (MavenProject project : session.getAllProjects()) {
                inject(session, project, timeoutSeconds);
            }
        }
    }
    private static void inject(MavenSession session, MavenProject project, long timeoutSeconds) {
        if (POM_PACKAGING.equals(project.getPackaging())) {
            return;
        }

        String timeoutArgs = timeoutArgs(timeoutSeconds);

        /**
         * the value surefire's ${argLine} fallback reads, which a created argLine replaces: Maven's parameter evaluator
         * reads a system property (-DargLine) and then a user one (.mvn/maven.config) ahead of the project's
         */
        String argLineProperty = Optional.ofNullable(session.getSystemProperties().getProperty(ARG_LINE))
                .or(() -> Optional.ofNullable(session.getUserProperties().getProperty(ARG_LINE)))
                .or(() -> Optional.ofNullable(project.getProperties().getProperty(ARG_LINE)))
                .map(String::trim)
                .orElse(StringUtils.EMPTY);

        injectArgLine(resolveSurefire(project), timeoutArgs, argLineProperty, project);
        SurefirePlugins.findDeclared(project, SurefirePlugins.FAILSAFE_ARTIFACT_ID)
                .ifPresent(failsafe -> injectArgLine(failsafe, timeoutArgs, argLineProperty, project));

        log.info("[codiqo] injected JUnit per-test timeout into {} ({}s, SAME_THREAD)", project.getArtifactId(), timeoutSeconds);
    }
    private static void injectArgLine(Plugin plugin, String timeoutArgs, String argLineProperty, MavenProject project) {
        /**
         * append to the plugin-level argLine (applies to executions that do not declare their own argLine) and to every
         * execution that sets its own argLine — an execution-level value overrides the plugin-level one, so a shared
         * parent's default-test execution would otherwise drop the timeout. mirrors the JaCoCo agent injector.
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
        appendArgs(config, timeoutArgs, argLineProperty, project, bound);

        for (PluginExecution execution : plugin.getExecutions()) {
            Xpp3Dom executionConfig = (Xpp3Dom) execution.getConfiguration();
            if (Objects.nonNull(executionConfig) && Objects.nonNull(executionConfig.getChild(ARG_LINE))) {
                appendArgs(executionConfig, timeoutArgs, argLineProperty, project, bound);
            }
        }
    }
    private static void appendArgs(Xpp3Dom config, String timeoutArgs, String argLineProperty, MavenProject project, boolean bound) {
        Xpp3Dom argLine = config.getChild(ARG_LINE);
        if (Objects.isNull(argLine)) {
            argLine = new Xpp3Dom(ARG_LINE);
            config.addChild(argLine);
        }

        if (BooleanUtils.and(new boolean[] { StringUtils.isBlank(argLine.getValue()), ObjectUtils.notEqual(Xpp3Dom.SELF_COMBINATION_OVERRIDE, argLine.getAttribute(Xpp3Dom.SELF_COMBINATION_MODE_ATTRIBUTE)) })) {
            /**
             * with no explicit argLine surefire falls back to ${argLine}, read as inject reads it, and so it does with a
             * blank one ({@code <argLine/>}), which Maven fills with the parameter's default as it fills a missing one,
             * unless {@code combine.self="override"} keeps it empty; the created value replaces that fallback, so a
             * static argLine property (JVM opts, and the coverage injector's carry-over) must be preserved ahead of the
             * timeout flags. The fallback passes the text ahead of the value's first ${ on raw, all of it where it
             * holds none, while Maven reads every {@code $$} of configuration text that holds no expression as
             * {@code $}, a ${ never closed being none, so every {@code $} of that text is doubled where no expression
             * follows it: a {@code -Dpattern=a$$b} would reach the test JVM as {@code a$b} otherwise, and the
             * {@code $} ahead of a ${ never closed would join it. A value with an expression is read alike either way,
             * its text ahead of the first expression raw and every {@code $$} after its last one as {@code $}, so it
             * is carried as it is, except where a {@code $} stands right before its first ${: the fallback keeps that
             * {@code $} and fills the expression in, while configuration text reads the two as the escape
             * {@code $${x}}, which no text can tell it apart from.
             */
            defineLonePropertyReference(argLineProperty, project, bound);

            String raw = StringUtils.substringBefore(argLineProperty, StringSubstitutor.DEFAULT_VAR_START);
            String asText = MAVEN_EXPRESSION.matcher(argLineProperty).find() ? argLineProperty : Strings.CS.replace(raw, MAVEN_DOLLAR, MAVEN_DOLLAR_ESCAPE) + argLineProperty.substring(raw.length());
            argLine.setValue(StringUtils.isBlank(asText) ? timeoutArgs : asText + StringUtils.SPACE + timeoutArgs);
            return;
        }

        String base = StringUtils.defaultString(argLine.getValue());
        defineLonePropertyReference(base, project, bound);
        argLine.setValue(StringUtils.isBlank(base) ? timeoutArgs : base + StringUtils.SPACE + timeoutArgs);
    }
    /**
     * Defines, as empty, the property named by the value the timeout flags are appended to (an argLine, or the
     * ${argLine} value an argLine is created from) when that value is one ${name} reference and nothing else, and the
     * project does not define the property. Maven drops such an argLine (its parameter evaluator returns null for an
     * unresolvable expression that is the whole value), but once the flags are appended the value is a composite, in
     * which Maven leaves the unresolved expression as literal text, and the test JVM refuses to start on it: spring-ai's
     * {@code <argLine>${surefireArgLine}</argLine>}, with the property defined nowhere, failed every module's tests that
     * way. The value is read exactly as Maven's {@code stripTokens} reads one. A system or user property of that name,
     * or a plugin that sets it unconditionally during the build, still wins; one that sets it only while it is undefined
     * now finds it defined and leaves it empty. The definition is a project property, so every other ${name} of the
     * module resolves to empty as well where it stayed literal text or left a parameter unset, in another plugin's
     * configuration or in a filtered resource; that is why each one is logged, and why a plugin the module only manages
     * ({@code bound} false) defines nothing. With coverage on, the coverage injector has already run
     * ({@link #PARTICIPANT_PRIORITY}) and defined what it found; this covers a run without coverage.
     */
    private static void defineLonePropertyReference(String value, MavenProject project, boolean bound) {
        if (BooleanUtils.and(new boolean[] { bound, value.startsWith(StringSubstitutor.DEFAULT_VAR_START), value.indexOf(StringSubstitutor.DEFAULT_VAR_END) == value.length() - StringSubstitutor.DEFAULT_VAR_END.length() })) {
            String name = value.substring(StringSubstitutor.DEFAULT_VAR_START.length(), value.length() - StringSubstitutor.DEFAULT_VAR_END.length());
            if (BooleanUtils.and(new boolean[] { StringUtils.isNotEmpty(name), Objects.isNull(project.getProperties().getProperty(name)) })) {
                project.getProperties().setProperty(name, StringUtils.EMPTY);
                log.info("[codiqo] defined {} as empty in {}: the test argLine is that one undefined reference, which Maven drops and the appended timeout would leave as text", name, project.getArtifactId());
            }
        }
    }
    private static String timeoutArgs(long timeoutSeconds) {
        return "-D" + TIMEOUT_DEFAULT_KEY + "=" + timeoutSeconds + " -D" + TIMEOUT_THREAD_MODE_KEY + "=" + SAME_THREAD;
    }
    private static Plugin resolveSurefire(MavenProject project) {
        Optional<Plugin> declared = SurefirePlugins.findDeclared(project, SurefirePlugins.SUREFIRE_ARTIFACT_ID);
        if (declared.isPresent()) {
            return declared.get();
        }

        Plugin created = new Plugin();
        created.setGroupId(SurefirePlugins.MAVEN_PLUGINS_GROUP_ID);
        created.setArtifactId(SurefirePlugins.SUREFIRE_ARTIFACT_ID);
        project.getBuild().addPlugin(created);
        return created;
    }
}
