package io.codiqo.maven.surefire;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Objects;
import java.util.Properties;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class JUnitTimeoutInjectorTest {
    private static final String SUREFIRE = "maven-surefire-plugin";
    private static final String FAILSAFE = "maven-failsafe-plugin";
    private static final String MAVEN_PLUGINS = "org.apache.maven.plugins";

    private static final long TIMEOUT_SECONDS = 900L;
    private static final String DEFAULT_ARG = "-Djunit.jupiter.execution.timeout.default=900";
    private static final String THREAD_MODE_ARG = "-Djunit.jupiter.execution.timeout.thread.mode.default=SAME_THREAD";
    private static final String TESTABLE_METHOD_KEY_ARG = "-Djunit.jupiter.execution.timeout.testable.method.default=";

    @AfterEach
    void clearTimeoutProperty() {
        System.clearProperty(SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS);
    }

    @Test
    void injectsTimeoutArgsIntoSurefire() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, TIMEOUT_SECONDS);

        String argLine = argLine(surefire);
        assertTrue(argLine.contains(DEFAULT_ARG), "surefire argLine must carry the per-test timeout for test and lifecycle methods");
        assertTrue(argLine.contains(THREAD_MODE_ARG), "surefire argLine must keep tests on their own thread, where Spring's test transactions live");
        assertFalse(argLine.contains(TESTABLE_METHOD_KEY_ARG),
                "codiqo sets only the general key, so a project's own test-method timeout, which is more specific, still wins");
    }

    @Test
    void injectsIntoDeclaredFailsafe() {
        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        Plugin failsafe = plugin(MAVEN_PLUGINS, FAILSAFE);
        build.addPlugin(failsafe);

        runInjector(build, TIMEOUT_SECONDS);

        assertTrue(argLine(failsafe).contains(DEFAULT_ARG), "declared failsafe must also receive the timeout args");
        assertFalse(argLine(failsafe).contains(TESTABLE_METHOD_KEY_ARG), "failsafe must leave a project's own test-method timeout alone, as surefire does");
    }

    @Test
    void doesNotFabricateFailsafeWhenAbsent() {
        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));

        runInjector(build, TIMEOUT_SECONDS);

        assertFalse(
                build.getPlugins().stream().anyMatch(p -> FAILSAFE.equals(p.getArtifactId())),
                "failsafe must never be fabricated where the module does not use it");
    }

    @Test
    void preservesExistingArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Xmx1g"));
        build.addPlugin(surefire);

        runInjector(build, TIMEOUT_SECONDS);

        String argLine = argLine(surefire);
        assertTrue(argLine.startsWith("-Xmx1g "), "the project's existing argLine must be preserved");
        assertTrue(argLine.contains(DEFAULT_ARG), "the timeout args must be appended after the existing argLine");
    }

    @Test
    void definesAnUndefinedLonePropertyReferenceAsEmpty() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("${surefireArgLine}"));
        build.addPlugin(surefire);
        Plugin failsafe = plugin(MAVEN_PLUGINS, FAILSAFE);
        failsafe.addExecution(executionWithArgLine("integration-test", "${failsafeArgLine}"));
        build.addPlugin(failsafe);

        MavenProject project = runInjector(build, "jar", TIMEOUT_SECONDS, "${defaultArgLine}");

        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("surefireArgLine"), "Maven drops a lone reference nothing defines, so it must evaluate to nothing beside the timeout");
        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("failsafeArgLine"), "an execution's lone reference must be defined too");
        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("defaultArgLine"), "an argLine project property that is one lone reference is dropped by Maven as well");
        assertTrue(argLine(surefire).startsWith("${surefireArgLine} "), "the reference stays, so a plugin that sets it during the build still reaches the test JVM");
    }

    @Test
    void definesNothingForAPluginTheModuleOnlyManages() {
        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        Plugin failsafe = plugin(MAVEN_PLUGINS, FAILSAFE);
        failsafe.setConfiguration(configurationWithArgLine("${failsafeArgLine}"));
        PluginManagement management = new PluginManagement();
        management.addPlugin(failsafe);
        build.setPluginManagement(management);

        MavenProject project = runInjector(build, "jar", TIMEOUT_SECONDS, null);

        assertNull(project.getProperties().getProperty("failsafeArgLine"), "a managed failsafe the module never binds runs no test JVM, so its argLine must not define a module-wide property");
    }

    @Test
    void leavesEmbeddedPropertyReferencesAlone() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Xmx1g ${undefinedOptions}"));
        build.addPlugin(surefire);

        MavenProject project = runInjector(build, "jar", TIMEOUT_SECONDS, null);

        assertNull(project.getProperties().getProperty("undefinedOptions"), "an embedded reference was literal text before the timeout was appended too, so it is not the injector's to define");
    }

    @Test
    void seedsCreatedArgLineWithStaticArgLineProperty() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "jar", TIMEOUT_SECONDS, "-Duser.timezone=UTC");

        String argLine = argLine(surefire);
        assertTrue(argLine.startsWith("-Duser.timezone=UTC "), "a static argLine POM property must be carried into the created argLine");
        assertTrue(argLine.contains(THREAD_MODE_ARG), "the timeout args must follow the carried-over property");
    }

    @Test
    void carriesTheArgLinePropertyIntoABlankArgLine() {
        Build build = build();
        Plugin surefire = new Plugin();
        surefire.setGroupId(MAVEN_PLUGINS);
        surefire.setArtifactId(SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine(null));
        build.addPlugin(surefire);

        runInjector(build, "jar", TIMEOUT_SECONDS, "-Duser.timezone=UTC");

        assertTrue(argLine(surefire).startsWith("-Duser.timezone=UTC "), "Maven fills a blank argLine with the ${argLine} default, as it fills a missing one");
    }
    @Test
    void doublesTheDollarsOfAnArgLinePropertyWithoutExpressions() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "jar", TIMEOUT_SECONDS, "-Dpattern=a$$b");

        assertTrue(argLine(surefire).startsWith("-Dpattern=a$$$$b "), "Maven reads every $$ of configuration text without an expression as $, while its ${argLine} fallback passes the property on whole");
    }
    @Test
    void readsAnExpressionNeverClosedAsText() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "jar", TIMEOUT_SECONDS, "-Dp=a$$b -Dq=${");

        assertTrue(argLine(surefire).startsWith("-Dp=a$$$$b -Dq=${ "), "Maven's ${argLine} fallback passes the text ahead of a ${ never closed on raw, while it reads configuration text with no closed expression as text");
    }
    @Test
    void keepsADollarAheadOfAnExpressionNeverClosed() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "jar", TIMEOUT_SECONDS, "-Dp=$${");

        assertTrue(argLine(surefire).startsWith("-Dp=$$${ "), "Maven's ${argLine} fallback passes -Dp=$${ on whole, and its parameter evaluator reads the $$ pairs of configuration text with no closed expression as $, from the left");
    }
    @Test
    void carriesAnArgLineGivenToMavenIntoACreatedArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        Properties systemProperties = new Properties();
        systemProperties.setProperty("argLine", "-Xmx2g");

        runInjector(build, "jar", TIMEOUT_SECONDS, "-Xmx1g", systemProperties);

        assertTrue(argLine(surefire).startsWith("-Xmx2g "), "Maven's parameter evaluator reads an argLine given to Maven ahead of the project's");
    }
    @Test
    void keepsAnArgLineEmptiedWithCombineSelfOverride() {
        Build build = build();
        Plugin surefire = new Plugin();
        surefire.setGroupId(MAVEN_PLUGINS);
        surefire.setArtifactId(SUREFIRE);
        Xpp3Dom config = configurationWithArgLine(null);
        config.getChild("argLine").setAttribute("combine.self", "override");
        surefire.setConfiguration(config);
        build.addPlugin(surefire);

        runInjector(build, "jar", TIMEOUT_SECONDS, "-Duser.timezone=UTC");

        assertTrue(argLine(surefire).startsWith("-Djunit."), "Maven fills no default into an argLine combine.self=\"override\" empties, so the property is not carried");
    }
    @Test
    void appendsToExecutionLevelArgLineOverride() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.addExecution(executionWithArgLine("default-test", "-Dfoo=bar"));
        build.addPlugin(surefire);

        runInjector(build, TIMEOUT_SECONDS);

        assertTrue(argLine(surefire).contains(DEFAULT_ARG), "plugin-level argLine must receive the timeout args");

        Xpp3Dom executionConfig = (Xpp3Dom) surefire.getExecutions().get(0).getConfiguration();
        String executionArgLine = executionConfig.getChild("argLine").getValue();
        assertTrue(executionArgLine.contains(DEFAULT_ARG), "an execution that overrides argLine must also receive the timeout args");
        assertFalse(executionArgLine.contains(TESTABLE_METHOD_KEY_ARG), "an execution that overrides argLine must leave a project's own test-method timeout alone");
        assertTrue(executionArgLine.contains("-Dfoo=bar"), "the original execution argLine must be preserved");
    }

    @Test
    void fabricatesSurefireWhenNoTestPluginDeclared() {
        Build build = build();

        runInjector(build, TIMEOUT_SECONDS);

        Plugin surefire = build.getPlugins().stream()
                .filter(p -> SUREFIRE.equals(p.getArtifactId()))
                .findFirst()
                .orElseThrow();
        assertTrue(argLine(surefire).contains(DEFAULT_ARG), "a module with no test plugin must get a fabricated surefire carrying the timeout args");
        assertFalse(build.getPlugins().stream().anyMatch(p -> FAILSAFE.equals(p.getArtifactId())), "failsafe must not be fabricated");
    }

    @Test
    void skipsPomPackagingAggregator() {
        Build build = build();

        runInjector(build, "pom", TIMEOUT_SECONDS, null);

        assertTrue(build.getPlugins().isEmpty(), "pom aggregator must not get a fabricated surefire plugin");
    }

    @Test
    void noOpWhenTimeoutPropertyAbsent() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjectorWithoutTimeout(build);

        assertNull(surefire.getConfiguration(), "no timeout must be injected when the property is absent");
    }

    @Test
    void noOpWhenTimeoutIsZero() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, 0L);

        assertNull(surefire.getConfiguration(), "an explicit zero timeout disables injection");
    }

    private static void runInjector(Build build, long seconds) {
        runInjector(build, "jar", seconds, null);
    }

    private static MavenProject runInjector(Build build, String packaging, long seconds, String argLineProperty) {
        return runInjector(build, packaging, seconds, argLineProperty, new Properties());
    }
    private static MavenProject runInjector(Build build, String packaging, long seconds, String argLineProperty, Properties systemProperties) {
        System.setProperty(SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS, String.valueOf(seconds));
        return afterProjectsRead(build, packaging, argLineProperty, systemProperties);
    }

    private static void runInjectorWithoutTimeout(Build build) {
        System.clearProperty(SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS);
        afterProjectsRead(build, "jar", null, new Properties());
    }

    private static MavenProject afterProjectsRead(Build build, String packaging, String argLineProperty, Properties systemProperties) {
        Model model = new Model();
        model.setArtifactId("module-under-test");
        model.setPackaging(packaging);
        model.setBuild(build);
        if (Objects.nonNull(argLineProperty)) {
            model.addProperty("argLine", argLineProperty);
        }
        MavenProject toReturn = new MavenProject(model);

        MavenSession session = mock(MavenSession.class);
        when(session.getAllProjects()).thenReturn(List.of(toReturn));
        when(session.getSystemProperties()).thenReturn(systemProperties);
        when(session.getUserProperties()).thenReturn(new Properties());

        new JUnitTimeoutInjector().afterProjectsRead(session);
        return toReturn;
    }

    private static Xpp3Dom configurationWithArgLine(String value) {
        Xpp3Dom argLine = new Xpp3Dom("argLine");
        argLine.setValue(value);

        Xpp3Dom config = new Xpp3Dom("configuration");
        config.addChild(argLine);
        return config;
    }

    private static Build build() {
        Build build = new Build();
        build.setDirectory("/tmp/module/target");
        return build;
    }

    private static Plugin plugin(String groupId, String artifactId) {
        Plugin plugin = new Plugin();
        plugin.setGroupId(groupId);
        plugin.setArtifactId(artifactId);
        return plugin;
    }

    private static PluginExecution executionWithArgLine(String id, String value) {
        PluginExecution execution = new PluginExecution();
        execution.setId(id);
        execution.setConfiguration(configurationWithArgLine(value));
        return execution;
    }

    private static String argLine(Plugin plugin) {
        Xpp3Dom config = (Xpp3Dom) plugin.getConfiguration();
        assertNotNull(config, "expected an injected configuration on " + plugin.getArtifactId());
        Xpp3Dom argLine = config.getChild("argLine");
        assertNotNull(argLine, "expected an injected argLine on " + plugin.getArtifactId());
        return argLine.getValue();
    }
}
