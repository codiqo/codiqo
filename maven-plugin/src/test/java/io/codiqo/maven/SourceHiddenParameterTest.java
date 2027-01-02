package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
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
        Xpp3Dom written = new Xpp3Dom("configuration");
        Xpp3Dom parameter = new Xpp3Dom("sourceHidden");
        parameter.setValue(configuration);
        written.addChild(parameter);
        execution.setConfiguration(written);

        MavenSession session = new MavenSession(null, (RepositorySystemSession) null, request, null);
        session.setCurrentProject(project);
        DefaultPlexusConfiguration injected = new DefaultPlexusConfiguration("configuration");
        injected.addChild("sourceHidden", configuration);
        HaltProjectMojo mojo = new HaltProjectMojo();
        new BasicComponentConfigurator().configureComponent(mojo, injected, new PluginParameterExpressionEvaluator(session, execution), null);

        String value = (String) FieldUtils.readField(mojo, "sourceHidden", true);
        assertEquals(Optional.ofNullable(expected), MojoSettings.sourceHidden(value, execution, project));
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
}
