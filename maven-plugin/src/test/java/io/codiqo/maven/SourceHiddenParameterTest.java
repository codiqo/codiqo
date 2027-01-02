package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.Parameter;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptorBuilder;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.component.configurator.BasicComponentConfigurator;
import org.codehaus.plexus.configuration.DefaultPlexusConfiguration;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.RepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * What a goal knows of {@code codiqo.sourceHidden} after Maven's own evaluator injected it. As a Boolean parameter it came
 * out false for "yes", for a misspelt word and for a blank, and the goal sent the source it was told to hide.
 */
class SourceHiddenParameterTest {
    private static final String EXPRESSION = "${codiqo.sourceHidden}";

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            EXPRESSION + ", none, none, none",
            EXPRESSION + ", yes, none, yes",
            EXPRESSION + ", ture, none, ture",
            EXPRESSION + ", '', none, ''",
            EXPRESSION + ", ${env.CODIQO_NOBODY_SETS}, none, ${env.CODIQO_NOBODY_SETS}",
            EXPRESSION + ", none, true, true",
            EXPRESSION + ", none, ${env.CODIQO_NOBODY_SETS}, ${env.CODIQO_NOBODY_SETS}",
            "true, none, none, true",
            "${env.CODIQO_NOBODY_SETS}, none, none, ${env.CODIQO_NOBODY_SETS}" })
    void theGoalIsToldWhatWasWritten(String configuration, String commandLine, String pomProperty, String expected) throws Exception {
        MavenProject project = new MavenProject();
        Optional.ofNullable(pomProperty).ifPresent(value -> project.getProperties().setProperty("codiqo.sourceHidden", value));
        DefaultMavenExecutionRequest request = new DefaultMavenExecutionRequest();
        Optional.ofNullable(commandLine).ifPresent(value -> request.getUserProperties().setProperty("codiqo.sourceHidden", value));

        MojoDescriptor goal = new MojoDescriptor();
        goal.setPluginDescriptor(new PluginDescriptor());
        MojoExecution execution = new MojoExecution(goal);
        execution.setConfiguration(configuration(configuration));

        MavenSession session = new MavenSession(null, (RepositorySystemSession) null, request, null);
        session.setCurrentProject(project);
        DefaultPlexusConfiguration injected = new DefaultPlexusConfiguration("configuration");
        injected.addChild("sourceHidden", configuration);
        HaltProjectMojo mojo = new HaltProjectMojo();
        new BasicComponentConfigurator().configureComponent(mojo, injected, new PluginParameterExpressionEvaluator(session, execution), null);

        String value = (String) FieldUtils.readField(mojo, "sourceHidden", true);
        assertEquals(Optional.ofNullable(expected), MojoSettings.sourceHidden(value, execution, session, project));
    }
    /** Maven hands the goal the parameter's own expression for an element left empty, so only the POM still tells */
    @Test
    void anElementLeftEmptyIsNoSwitchNobodyGave() {
        Plugin plugin = new Plugin();
        plugin.setGroupId("io.codiqo");
        plugin.setArtifactId("codiqo-maven-plugin");
        plugin.setConfiguration(configuration(StringUtils.EMPTY));
        MavenProject project = new MavenProject();
        project.getBuild().addPlugin(plugin);
        MojoExecution execution = new MojoExecution(plugin, "halt-project", "default-cli");
        execution.setConfiguration(configuration(EXPRESSION));
        MavenSession session = new MavenSession(null, (RepositorySystemSession) null, new DefaultMavenExecutionRequest(), null);
        /** as an injected session has it in a parallel build: the first project in build order, not the goal's */
        session.setCurrentProject(new MavenProject());

        assertEquals(Optional.of(StringUtils.EMPTY), MojoSettings.sourceHidden(null, execution, session, project));
        plugin.setConfiguration(null);
        assertEquals(Optional.empty(), MojoSettings.sourceHidden(null, execution, session, project));
    }
    /** every goal that sends something takes the switch as text, or Maven would decide what a misspelt one means */
    @Test
    void noGoalLetsMavenReadTheSwitch() throws Exception {
        try (Reader reader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream("/META-INF/maven/plugin.xml")), StandardCharsets.UTF_8)) {
            List<Parameter> switches = new PluginDescriptorBuilder().build(reader).getMojos().stream()
                    .flatMap(goal -> goal.getParameters().stream())
                    .filter(parameter -> EXPRESSION.equals(parameter.getExpression()))
                    .toList();

            assertFalse(switches.isEmpty());
            switches.forEach(parameter -> assertEquals(String.class.getName(), parameter.getType()));
        }
    }
    private static Xpp3Dom configuration(String sourceHidden) {
        Xpp3Dom toReturn = new Xpp3Dom("configuration");
        Xpp3Dom parameter = new Xpp3Dom("sourceHidden");
        parameter.setValue(sourceHidden);
        toReturn.addChild(parameter);
        return toReturn;
    }
}
