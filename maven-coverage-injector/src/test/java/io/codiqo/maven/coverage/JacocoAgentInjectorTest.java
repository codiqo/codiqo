package io.codiqo.maven.coverage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Objects;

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

class JacocoAgentInjectorTest {
    private static final String SUREFIRE = "maven-surefire-plugin";
    private static final String FAILSAFE = "maven-failsafe-plugin";
    private static final String JACOCO_GROUP_ID = "org.jacoco";
    private static final String JACOCO_PLUGIN = "jacoco-maven-plugin";
    private static final String MAVEN_PLUGINS = "org.apache.maven.plugins";

    @AfterEach
    void clearAgentProperty() {
        System.clearProperty(CoverageInjectorConfig.PROP_AGENT_JAR);
    }

    @Test
    void quotesAgentArgumentWhenPathContainsSpace() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "/opt/build agent/org.jacoco.agent-runtime.jar");

        String argLine = argLine(surefire);
        assertTrue(argLine.startsWith("\"-javaagent:"), "spaced agent path must be quoted as one token");
        assertTrue(argLine.endsWith("\""), "quoted argument must be closed");
    }

    @Test
    void injectsWhenJacocoIsOnlyPluginManaged() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        PluginManagement management = new PluginManagement();
        management.addPlugin(plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN));
        build.setPluginManagement(management);

        runInjector(build, "/opt/agent/jacoco.jar");

        assertTrue(argLine(surefire).contains("-javaagent:"), "pluginManagement-only jacoco must not suppress injection");
    }

    @Test
    void injectsEvenWhenModuleDeclaresJacoco() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        build.addPlugin(plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN));

        runInjector(build, "/opt/agent/jacoco.jar");

        assertTrue(argLine(surefire).contains("-javaagent:"), "the fork disables project jacoco, so codiqo's agent must be injected regardless");
    }
    @Test
    void stripsDanglingDefaultArgLineToken() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} ${jvm.unsafe.options}"));
        build.addPlugin(surefire);
        build.addPlugin(plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN));

        runInjector(build, "/opt/agent/jacoco.jar");

        String result = argLine(surefire);
        assertFalse(result.contains("@{argLine}"), "a dangling @{argLine} token would abort the test JVM once jacoco is skipped");
        assertTrue(result.contains("${jvm.unsafe.options}"), "unrelated argLine content must be preserved");
        assertTrue(result.contains("-javaagent:"), "the agent must replace the stripped token");
    }
    @Test
    void stripsDanglingCustomPropertyNameToken() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        Xpp3Dom jacocoConfig = new Xpp3Dom("configuration");
        Xpp3Dom propertyName = new Xpp3Dom("propertyName");
        propertyName.setValue("jacoco.agent.argLine");
        jacocoConfig.addChild(propertyName);
        jacoco.setConfiguration(jacocoConfig);

        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("${jacoco.agent.argLine} ${jvm.unsafe.options}"));
        build.addPlugin(surefire);
        build.addPlugin(jacoco);

        runInjector(build, "/opt/agent/jacoco.jar");

        String result = argLine(surefire);
        assertFalse(result.contains("${jacoco.agent.argLine}"), "a dangling custom propertyName token must be stripped");
        assertTrue(result.contains("${jvm.unsafe.options}"), "unrelated argLine content must be preserved");
        assertTrue(result.contains("-javaagent:"), "the agent must replace the stripped token");
    }
    @Test
    void seedsCreatedArgLineWithStaticArgLineProperty() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "jar", "/opt/agent/jacoco.jar", "-Xmx1g -Dfoo=bar");

        String result = argLine(surefire);
        assertTrue(result.startsWith("-Xmx1g -Dfoo=bar "), "a static argLine POM property must be carried into the created argLine");
        assertTrue(result.contains("-javaagent:"), "the agent must be appended after the property value");
    }

    @Test
    void injectsIntoDeclaredFailsafe() {
        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        Plugin failsafe = plugin(MAVEN_PLUGINS, FAILSAFE);
        build.addPlugin(failsafe);

        runInjector(build, "/opt/agent/jacoco.jar");

        assertTrue(argLine(failsafe).contains("-javaagent:"), "declared failsafe must also receive the agent");
    }

    @Test
    void injectsIntoDeclaredExecutionsWithoutTheirOwnArgLine() {
        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        Plugin failsafe = plugin(MAVEN_PLUGINS, FAILSAFE);
        PluginExecution integrationTest = new PluginExecution();
        integrationTest.setId("integration-test");
        integrationTest.addGoal("integration-test");
        failsafe.addExecution(integrationTest);
        build.addPlugin(failsafe);

        runInjector(build, "/opt/agent/jacoco.jar");

        // the shape Jetty's HTTP2 webapp module declares: the execution's merged config never sees the plugin level
        Xpp3Dom executionConfig = (Xpp3Dom) integrationTest.getConfiguration();
        assertTrue(executionConfig.getChild("argLine").getValue().contains("-javaagent:"),
                "a declared execution with no argLine of its own must still receive the agent");
    }

    @Test
    void doesNotFabricateFailsafeWhenAbsent() {
        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));

        runInjector(build, "/opt/agent/jacoco.jar");

        assertFalse(
                build.getPlugins().stream().anyMatch(p -> FAILSAFE.equals(p.getArtifactId())),
                "failsafe must never be fabricated where the module does not use it");
    }

    @Test
    void skipsPomPackagingAggregator() {
        Build build = build();

        runInjector(build, "pom", "/opt/agent/jacoco.jar");

        assertTrue(build.getPlugins().isEmpty(), "pom aggregator must not get a fabricated surefire plugin");
    }

    @Test
    void fabricatesSurefireWhenNoTestPluginDeclared() {
        Build build = build();

        runInjector(build, "/opt/agent/jacoco.jar");

        Plugin surefire = build.getPlugins().stream()
                .filter(p -> SUREFIRE.equals(p.getArtifactId()))
                .findFirst()
                .orElseThrow();
        assertTrue(argLine(surefire).contains("-javaagent:"), "a module with no test plugin must get a fabricated surefire carrying the agent");
        assertFalse(build.getPlugins().stream().anyMatch(p -> FAILSAFE.equals(p.getArtifactId())), "failsafe must not be fabricated");
    }

    @Test
    void appendsToExecutionLevelArgLineOverride() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.addExecution(executionWithArgLine("default-test", "${jvm.unsafe.options}"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/jacoco.jar");

        assertTrue(argLine(surefire).contains("-javaagent:"), "plugin-level argLine must receive the agent");

        Xpp3Dom executionConfig = (Xpp3Dom) surefire.getExecutions().get(0).getConfiguration();
        String executionArgLine = executionConfig.getChild("argLine").getValue();
        assertTrue(executionArgLine.contains("-javaagent:"), "an execution that overrides argLine must also receive the agent");
        assertTrue(executionArgLine.contains("${jvm.unsafe.options}"), "the original execution argLine must be preserved");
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
        MavenProject project = new MavenProject(model(build, "jar"));

        runInjector(project, "/opt/agent/jacoco.jar");

        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("surefireArgLine"), "Maven drops a lone reference nothing defines, so it must evaluate to nothing beside the agent");
        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("failsafeArgLine"), "an execution's lone reference must be defined too");
        assertTrue(argLine(surefire).startsWith("${surefireArgLine} "), "the reference stays, so a plugin that sets it during the build still reaches the test JVM");
    }

    @Test
    void definesAnUndefinedLoneArgLinePropertyReferenceAsEmpty() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "${a{b}");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("a{b"), "an argLine property that is one lone reference, as Maven's stripTokens reads one, is dropped by Maven as well");
        assertTrue(argLine(surefire).startsWith("${a{b} "), "the created argLine still starts from the property's value");
    }

    @Test
    void doesNotDefineTheAgentPropertyItStrips() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("${argLine}"));
        build.addPlugin(surefire);
        MavenProject project = new MavenProject(model(build, "jar"));

        runInjector(project, "/opt/agent/jacoco.jar");

        assertNull(project.getProperties().getProperty("argLine"), "the agent's own property is stripped from the argLine, so nothing is left to define");
        assertTrue(argLine(surefire).startsWith("-javaagent:"), "the agent replaces the stripped token");
    }

    @Test
    void stripsAgentTokensFromTheCarriedArgLinePropertyBeforeTheLoneCheck() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        Xpp3Dom jacocoConfig = new Xpp3Dom("configuration");
        Xpp3Dom propertyName = new Xpp3Dom("propertyName");
        propertyName.setValue("jacocoArgs");
        jacocoConfig.addChild(propertyName);
        jacoco.setConfiguration(jacocoConfig);

        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        build.addPlugin(jacoco);
        Model model = model(build, "jar");
        model.addProperty("argLine", "${jacocoArgs} ${extraArgs}");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        String result = argLine(surefire);
        assertFalse(result.contains("${jacocoArgs}"), "the skipped agent's property must not be carried from the argLine property either");
        assertTrue(result.startsWith("${extraArgs} "), "the rest of the property is carried");
        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("extraArgs"), "once the agent token is stripped the property is one lone reference");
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
        MavenProject project = new MavenProject(model(build, "jar"));

        runInjector(project, "/opt/agent/jacoco.jar");

        assertNull(project.getProperties().getProperty("failsafeArgLine"), "a managed failsafe the module never binds runs no test JVM, so its argLine must not define a module-wide property");
    }

    @Test
    void leavesDefinedAndEmbeddedPropertyReferencesAlone() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("${surefireArgLine}"));
        build.addPlugin(surefire);
        Plugin failsafe = plugin(MAVEN_PLUGINS, FAILSAFE);
        failsafe.setConfiguration(configurationWithArgLine("-Xmx1g ${undefinedOptions}"));
        build.addPlugin(failsafe);
        Model model = model(build, "jar");
        model.addProperty("surefireArgLine", "-Xmx2g");
        model.addProperty("argLine", "${unusedArgLine}");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertEquals("-Xmx2g", project.getProperties().getProperty("surefireArgLine"), "a property the project defines must keep its value");
        assertNull(project.getProperties().getProperty("unusedArgLine"), "an argLine property that no created argLine starts from never reaches a test JVM");
        assertNull(project.getProperties().getProperty("undefinedOptions"), "an embedded reference was literal text before the agent was appended too, so it is not the injector's to define");
    }

    @Test
    void preservesExistingArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        Xpp3Dom config = new Xpp3Dom("configuration");
        Xpp3Dom argLine = new Xpp3Dom("argLine");
        argLine.setValue("-Xmx1g");
        config.addChild(argLine);
        surefire.setConfiguration(config);
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/jacoco.jar");

        String result = argLine(surefire);
        assertTrue(result.startsWith("-Xmx1g "), "existing argLine must be preserved");
        assertTrue(result.contains("-javaagent:"), "agent must be appended to the existing argLine");
    }

    private static void runInjector(Build build, String agentJar) {
        runInjector(build, "jar", agentJar, null);
    }

    private static void runInjector(Build build, String packaging, String agentJar) {
        runInjector(build, packaging, agentJar, null);
    }

    private static void runInjector(Build build, String packaging, String agentJar, String argLineProperty) {
        Model model = model(build, packaging);
        if (Objects.nonNull(argLineProperty)) {
            model.addProperty("argLine", argLineProperty);
        }
        runInjector(new MavenProject(model), agentJar);
    }

    private static void runInjector(MavenProject project, String agentJar) {
        MavenSession session = mock(MavenSession.class);
        when(session.getAllProjects()).thenReturn(List.of(project));

        System.setProperty(CoverageInjectorConfig.PROP_AGENT_JAR, agentJar);
        assertDoesNotThrow(() -> new JacocoAgentInjector().afterProjectsRead(session));
    }

    private static Model model(Build build, String packaging) {
        Model toReturn = new Model();
        toReturn.setArtifactId("module-under-test");
        toReturn.setPackaging(packaging);
        toReturn.setBuild(build);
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
        Xpp3Dom config = new Xpp3Dom("configuration");
        Xpp3Dom argLine = new Xpp3Dom("argLine");
        argLine.setValue(value);
        config.addChild(argLine);

        PluginExecution execution = new PluginExecution();
        execution.setId(id);
        execution.setConfiguration(config);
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
