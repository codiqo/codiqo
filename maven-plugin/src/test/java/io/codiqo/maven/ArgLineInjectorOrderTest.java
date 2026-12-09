package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.DefaultContainerConfiguration;
import org.codehaus.plexus.DefaultPlexusContainer;
import org.codehaus.plexus.PlexusConstants;
import org.codehaus.plexus.PlexusContainerException;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.Maps;

import io.codiqo.maven.coverage.CoverageInjectorConfig;
import io.codiqo.maven.coverage.JacocoAgentInjector;
import io.codiqo.maven.surefire.JUnitTimeoutInjector;
import io.codiqo.maven.surefire.SurefireInjectorConfig;

/**
 * The coverage and per-test timeout injectors both append to a module's test argLine in the same fork, and only the
 * coverage injector resolves the project's JaCoCo agent tokens, so it has to see each argLine first. The order is the one
 * a Plexus container, set up as Maven sets up its own, gives the two participants.
 */
class ArgLineInjectorOrderTest {
    private static final String TIMEOUT_SECONDS = "900";
    private static final Set<Class<?>> INJECTORS = Set.of(JacocoAgentInjector.class, JUnitTimeoutInjector.class);

    /**
     * surefire copies the outer build's user properties into this JVM, so a run of codiqo over this repository hands the
     * test the fork's own injector settings; those would change what the injectors do here
     */
    private static final List<String> INJECTOR_PROPERTIES = List.of(
            CoverageInjectorConfig.PROP_AGENT_JAR,
            CoverageInjectorConfig.PROP_TEST_AGENT,
            CoverageInjectorConfig.PROP_UNINSTRUMENTED_REPORT,
            SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS);

    private final Map<String, String> inherited = Maps.newHashMap();

    @BeforeEach
    void clearInheritedInjectorProperties() {
        for (String name : INJECTOR_PROPERTIES) {
            Optional.ofNullable(System.clearProperty(name)).ifPresent(value -> inherited.put(name, value));
        }
    }
    @AfterEach
    void restoreInheritedInjectorProperties() {
        INJECTOR_PROPERTIES.forEach(System::clearProperty);
        inherited.forEach(System::setProperty);
    }
    @Test
    void coverageInjectorRunsBeforeTheTimeoutInjector() throws PlexusContainerException, ComponentLookupException {
        assertEquals(List.of(JacocoAgentInjector.class, JUnitTimeoutInjector.class),
                participantsInContainerOrder().stream().map(Object::getClass).toList(),
                "Sisu must rank the coverage injector above the timeout injector");
    }
    @Test
    void definesALoneReferenceBehindAnAgentToken() throws MavenExecutionException, PlexusContainerException, ComponentLookupException {
        Plugin surefire = surefire("@{argLine} ${extraArgs}");
        MavenProject project = project(surefire);

        runInContainerOrder(project);

        String result = ((Xpp3Dom) surefire.getConfiguration()).getChild("argLine").getValue();
        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("extraArgs"), "with the undefined agent token resolved to nothing the argLine is one lone reference, which Maven would drop");
        assertFalse(result.contains("@{argLine}"), "the agent's token must be resolved");
        assertTrue(result.contains("-javaagent:"), "the coverage agent must be on the argLine");
        assertTrue(result.contains("-Djunit.jupiter.execution.timeout.default=" + TIMEOUT_SECONDS), "the per-test timeout must be on the argLine");
    }
    @Test
    void definesALoneReference() throws MavenExecutionException, PlexusContainerException, ComponentLookupException {
        MavenProject project = project(surefire("${surefireArgLine}"));

        runInContainerOrder(project);

        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("surefireArgLine"), "Maven drops a lone reference nothing defines, so it must evaluate to nothing beside the appended flags");
    }
    private static void runInContainerOrder(MavenProject project) throws MavenExecutionException, PlexusContainerException, ComponentLookupException {
        MavenSession session = mock(MavenSession.class);
        when(session.getAllProjects()).thenReturn(List.of(project));
        when(session.getSystemProperties()).thenReturn(new Properties());
        when(session.getUserProperties()).thenReturn(new Properties());

        System.setProperty(CoverageInjectorConfig.PROP_AGENT_JAR, "/opt/agent/jacoco.jar");
        System.setProperty(SurefireInjectorConfig.PROP_PER_TEST_TIMEOUT_SECONDS, TIMEOUT_SECONDS);
        for (AbstractMavenLifecycleParticipant participant : participantsInContainerOrder()) {
            participant.afterProjectsRead(session);
        }
    }
    /** the two injectors in the order Maven's container hands out lifecycle participants, which is the order it runs them */
    private static List<AbstractMavenLifecycleParticipant> participantsInContainerOrder() throws PlexusContainerException, ComponentLookupException {
        DefaultPlexusContainer container = new DefaultPlexusContainer(new DefaultContainerConfiguration()
                .setClassPathScanning(PlexusConstants.SCANNING_INDEX)
                .setAutoWiring(true));
        try {
            return container.lookupList(AbstractMavenLifecycleParticipant.class).stream()
                    .filter(participant -> INJECTORS.contains(participant.getClass()))
                    .toList();
        } finally {
            container.dispose();
        }
    }
    private static Plugin surefire(String argLineValue) {
        Xpp3Dom argLine = new Xpp3Dom("argLine");
        argLine.setValue(argLineValue);
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        configuration.addChild(argLine);

        Plugin toReturn = new Plugin();
        toReturn.setGroupId("org.apache.maven.plugins");
        toReturn.setArtifactId("maven-surefire-plugin");
        toReturn.setConfiguration(configuration);
        return toReturn;
    }
    private static MavenProject project(Plugin surefire) {
        Build build = new Build();
        build.setDirectory("/tmp/module/target");
        build.addPlugin(surefire);

        Model model = new Model();
        model.setArtifactId("module-under-test");
        model.setPackaging("jar");
        model.setBuild(build);
        return new MavenProject(model);
    }
}
