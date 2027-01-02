package io.codiqo.maven;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginContainer;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.Parameter;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;

import io.codiqo.api.RunArgs;
import io.codiqo.api.Setting;
import io.codiqo.api.Settings;
import io.codiqo.submit.CodiqoAccess;
import lombok.experimental.UtilityClass;

/**
 * Copies the values a mojo's parameters were given onto {@link RunArgs}, by the property each parameter reads. A mojo
 * declares a setting's parameter only for Maven (its documentation, IDE completion and {@code <configuration>}), with no
 * default and no copy of its own: every parameter whose property is a {@link Setting}'s name reaches its field here, and
 * one left unset keeps the RunArgs default. The parameters are read from the descriptor Maven runs the goal with, since
 * {@code @Parameter} is not kept at run time.
 */
@UtilityClass
public class MojoSettings {
    private static final String EXPRESSION_START = "${";
    private static final String EXPRESSION_END = "}";
    private static final String SOURCE_HIDDEN = "codiqo.sourceHidden";
    private static final String SOURCE_HIDDEN_EXPRESSION = EXPRESSION_START + SOURCE_HIDDEN + EXPRESSION_END;

    public RunArgs runArgs(Object mojo, MojoExecution execution) throws MojoExecutionException {
        return runArgs(mojo, execution, _ -> {
        });
    }
    /**
     * The run's settings as the goal was given them, over {@code defaults}, validated: the defaults are what only the
     * goal or the build knows, such as where its output goes, so a value the user gave still wins. A value its setting
     * cannot read fails the goal naming the setting, as Maven reports a misconfiguration, not as the plugin's crash.
     */
    public RunArgs runArgs(Object mojo, MojoExecution execution, Consumer<RunArgs> defaults) throws MojoExecutionException {
        RunArgs toReturn = new RunArgs();
        defaults.accept(toReturn);
        try {
            Settings.bind(toReturn, of(mojo, execution.getMojoDescriptor()));
            toReturn.validate();
        } catch (IllegalArgumentException err) {
            throw new MojoExecutionException(err.getMessage(), err);
        }
        return toReturn;
    }
    /**
     * {@code codiqo.sourceHidden} as it was written, for {@link CodiqoAccess} to read. Maven injects null both for a switch
     * nobody gave and for one whose text names nothing, and taken for not given, the second would send the source of a
     * project that means to hide it: a {@code ${env.HIDE_SOURCE}} the CI did not set, in the plugin's
     * {@code <configuration>}, in {@code .mvn/maven.config} or in the POM's own property, and an element left empty, as a
     * POM property the CI passes blank leaves it. Maven replaces an empty element with the parameter's own expression
     * before the goal sees it, so that one is read from the POM's plugin. What is returned for them is neither true nor false.
     * An element that names {@code ${codiqo.sourceHidden}} itself is the same as none.
     *
     * @param project the goal's own: under {@code -T} a session that was injected names another as its current one
     */
    public Optional<String> sourceHidden(String injected, MojoExecution execution, MavenSession session, MavenProject project) {
        if (Objects.nonNull(injected)) {
            return Optional.of(injected);
        }
        return switchOf(execution.getConfiguration())
                .filter(written -> BooleanUtils.negate(SOURCE_HIDDEN_EXPRESSION.equals(written)))
                .or(() -> Stream.of(session.getUserProperties(), session.getSystemProperties(), project.getProperties())
                        .map(properties -> properties.getProperty(SOURCE_HIDDEN))
                        .filter(Objects::nonNull)
                        .findFirst())
                .or(() -> writtenInPom(execution, project).filter(StringUtils::isBlank));
    }
    /** the switch of the execution that runs, else of the plugin, as the effective POM has it */
    private Optional<String> writtenInPom(MojoExecution execution, MavenProject project) {
        PluginContainer managed = Optional.<PluginContainer> ofNullable(project.getPluginManagement()).orElseGet(PluginContainer::new);
        return Stream.concat(project.getBuildPlugins().stream(), managed.getPlugins().stream())
                .filter(plugin -> plugin.getKey().equals(Plugin.constructKey(execution.getGroupId(), execution.getArtifactId())))
                .findFirst()
                .flatMap(plugin -> plugin.getExecutions().stream()
                        .filter(configured -> configured.getId().equals(execution.getExecutionId()))
                        .findFirst()
                        .flatMap(configured -> switchOf(configured.getConfiguration()))
                        .or(() -> switchOf(plugin.getConfiguration())));
    }
    private Optional<String> switchOf(Object configuration) {
        return Optional.ofNullable((Xpp3Dom) configuration)
                .map(written -> written.getChild("sourceHidden"))
                .map(written -> StringUtils.defaultString(written.getValue()));
    }
    /** each setting a parameter of the goal was given, as text under the setting's name */
    @VisibleForTesting
    public Map<String, String> of(Object mojo, MojoDescriptor descriptor) {
        Map<String, String> toReturn = Maps.newTreeMap();
        for (Parameter parameter : descriptor.getParameters()) {
            String property = StringUtils.substringBetween(parameter.getExpression(), EXPRESSION_START, EXPRESSION_END);
            if (Objects.nonNull(property) && Settings.names().contains(property)) {
                read(mojo, parameter.getName()).ifPresent(value -> toReturn.put(property, String.valueOf(value)));
            }
        }
        return toReturn;
    }
    /** empty for a parameter the goal was not given, which Maven leaves null */
    private Optional<Object> read(Object mojo, String field) {
        try {
            return Optional.ofNullable(FieldUtils.readField(mojo, field, true));
        } catch (IllegalAccessException err) {
            return ExceptionUtils.wrapAndThrow(err);
        }
    }
}
