package io.codiqo.maven.coverage;

import static java.util.function.Predicate.not;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.project.MavenProject;
import org.apache.maven.surefire.shared.utils.cli.CommandLineException;
import org.apache.maven.surefire.shared.utils.cli.CommandLineUtils;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import com.google.common.collect.Sets;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class JacocoAgentInjectorTest {
    private static final String SUREFIRE = "maven-surefire-plugin";
    private static final String FAILSAFE = "maven-failsafe-plugin";
    private static final String JACOCO_GROUP_ID = "org.jacoco";
    private static final String JACOCO_PLUGIN = "jacoco-maven-plugin";
    private static final String MAVEN_PLUGINS = "org.apache.maven.plugins";
    private static final String AGENT_JAR = "/opt/agent/org.jacoco.agent-runtime.jar";
    private static final String CODIQO_AGENT = "-javaagent:" + AGENT_JAR + "=destfile=" + new File("/tmp/module/target", "jacoco.exec").getAbsolutePath() + ",append=true";
    private static final String STAND_IN = "-Dcodiqo.removedJacocoAgent=true";
    private static final long SEED = 42L;
    private static final int GENERATED_ARG_LINES = 5_000;
    private static final int MAX_PIECES = 12;
    private static final int AGENT_ODDS = 4;
    /**
     * what the generated argLines are made of besides agents: separators, both quotes, a backslash, which escapes a quote
     * after it even across spaces, an argument with a space, Maven's {@code $} and {@code $$}, an expression Maven's
     * parameter evaluator fills in, which a {@code $} before it escapes, and a closing brace no ${ opened
     */
    private static final List<String> ARG_LINE_PIECES = List.of(StringUtils.SPACE, StringUtils.SPACE, "\t", "\"", "'", "\\", "a", "-Dp=b c", "$", "$$", "${project.artifactId}", "}");
    /**
     * what may follow a ${ never closed, which ends some generated argLines: the pieces without a brace, so that the ${
     * stays unclosed and the evaluator reads everything after the last expression, it included, as text. A closing
     * brace after it would make an expression of everything in between, which the evaluator fills in with the word
     * null where it ends the text right after another expression, and leaves as text where codiqo's agent follows it
     */
    private static final List<String> UNCLOSED_TAIL_PIECES = List.of(StringUtils.SPACE, "\t", "\"", "'", "\\", "a", "-Dp=b c", "$", "$$");
    private static final String UNCLOSED_EXPRESSION = "${";
    private static final int UNCLOSED_ODDS = 3;
    /**
     * agents as projects write them, each between spaces, so that an argument opens with -javaagent: only where an
     * agent was written and is then that agent whole (a quote opened before it takes it into an argument that opens
     * otherwise): JaCoCo's, told by jar name, by an option only JaCoCo reads, and one passing an escape on; and other
     * agents, which stay, among them two whose options name a JaCoCo option JaCoCo would not read, one without its
     * {@code =} and one after a space
     */
    private static final List<String> WRITTEN_AGENTS = List.of(
            "-javaagent:/r/org.jacoco.agent-0.8.13-runtime.jar=destfile=target/jacoco.exec",
            "\"-javaagent:/r/my tools/agent.jar=destfile=target/it.exec\"",
            "-javaagent:/r/jacocoagent.jar=output=file,destfile=C:\\t\\",
            "-javaagent:/r/other-agent.jar=verbose",
            "-javaagent:/r/profiler.jar=verbose,dumponexit",
            "\"-javaagent:/r/profiler.jar=mode=a, destfile=b\"");
    /**
     * those agents and a JaCoCo agent whose jar Maven's parameter evaluator fills in: cut out, it takes an expression
     * with it, which moves where the evaluator starts reading {@code $$} as {@code $}. It never follows a ${ never
     * closed, whose brace it would close.
     */
    private static final List<String> WRITTEN_AGENTS_AND_ONE_WITH_AN_EXPRESSION = Stream.concat(WRITTEN_AGENTS.stream(), Stream.of("-javaagent:${project.build.directory}/jacocoagent.jar=destfile=t.exec")).toList();
    /** the arguments the JaCoCo ones are once Maven has filled them in and surefire has split them */
    private static final Set<String> JACOCO_AGENT_ARGUMENTS = Set.of(
            "-javaagent:/r/org.jacoco.agent-0.8.13-runtime.jar=destfile=target/jacoco.exec",
            "-javaagent:/r/my tools/agent.jar=destfile=target/it.exec",
            "-javaagent:/r/jacocoagent.jar=output=file,destfile=C:\\t\\",
            "-javaagent:/tmp/module/target/jacocoagent.jar=destfile=t.exec");

    /**
     * surefire copies the outer build's user properties into this JVM, so a run of codiqo over this repository hands the
     * test the fork's own injector settings; those would change what the injector does here
     */
    private static final List<String> INJECTOR_PROPERTIES = List.of(
            CoverageInjectorConfig.PROP_AGENT_JAR,
            CoverageInjectorConfig.PROP_TEST_AGENT,
            CoverageInjectorConfig.PROP_UNINSTRUMENTED_REPORT);

    private final Map<String, String> inherited = new HashMap<>();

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
    void quotesAgentArgumentWhenPathContainsSpace() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "/opt/build agent/org.jacoco.agent-runtime.jar");

        String argLine = argLine(surefire);
        assertTrue(argLine.startsWith("-javaagent:\""), "a spaced agent path is quoted as one token, after the dash, so no escape a backslash before it carries can reach the quote");
        assertTrue(argLine.endsWith("\""), "quoted argument must be closed");
    }
    @Test
    void quotesAnAgentPathWithAnApostrophe() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "/Users/o'brien/org.jacoco.agent-runtime.jar");

        assertTrue(argLine(surefire).startsWith("-javaagent:\"/Users/o'brien/"), "surefire takes an unquoted ' out of the argLine, so the path is quoted");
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
    void skipsEveryGoalOfTheProjectsOwnJacocoWhateverItsSkipSays() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        Xpp3Dom pluginSkip = new Xpp3Dom("skip");
        pluginSkip.setValue("${skipTests}");
        Xpp3Dom pluginConfig = new Xpp3Dom("configuration");
        pluginConfig.addChild(pluginSkip);
        jacoco.setConfiguration(pluginConfig);
        jacoco.addExecution(execution("prepare", "prepare-agent", "${skipTests}"));
        jacoco.addExecution(execution("check", "check", "${skipTests}"));
        jacoco.addExecution(execution("instrument", "instrument", null));
        PluginExecution reportAndCheck = execution("report-and-check", "report", "false");
        reportAndCheck.addGoal("check");
        jacoco.addExecution(reportAndCheck);

        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        build.addPlugin(jacoco);

        runInjector(build, "/opt/agent/jacoco.jar");

        assertEquals("true", ((Xpp3Dom) jacoco.getConfiguration()).getChild("skip").getValue(), "a goal invoked by name reads the plugin's configuration");
        assertEquals("true", skip(jacoco, "prepare"));
        assertEquals("true", skip(jacoco, "check"), "a check that runs anyway would hold codiqo's coverage to the project's thresholds");
        assertEquals("true", skip(jacoco, "instrument"), "an execution with no configuration of its own gets one");
        assertEquals("true", skip(jacoco, "report-and-check"), "a skip the execution itself turns off is pinned too");
    }
    @Test
    void keepsTheRestOfAJacocoExecutionsConfiguration() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        PluginExecution check = execution("check", "check", null);
        Xpp3Dom haltOnFailure = new Xpp3Dom("haltOnFailure");
        haltOnFailure.setValue("true");
        Xpp3Dom config = new Xpp3Dom("configuration");
        config.addChild(haltOnFailure);
        check.setConfiguration(config);
        jacoco.addExecution(check);

        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        build.addPlugin(jacoco);

        runInjector(build, "/opt/agent/jacoco.jar");

        assertEquals("true", skip(jacoco, "check"));
        assertEquals("true", ((Xpp3Dom) jacoco.getExecutionsAsMap().get("check").getConfiguration()).getChild("haltOnFailure").getValue(), "the skip is added beside what the execution configures");
    }
    @Test
    void leavesTheProjectsJacocoAloneWithoutAnAgent() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        jacoco.addExecution(execution("check", "check", "${skipTests}"));

        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        build.addPlugin(jacoco);

        runInjector(build, StringUtils.EMPTY);

        assertEquals("${skipTests}", skip(jacoco, "check"), "with no agent of codiqo's the project's jacoco records the coverage");
        assertNull(jacoco.getConfiguration());
    }
    @Test
    void skipsTheJacocoOfAnAggregator() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        PluginExecution mergeAndCheck = execution("merge-and-check", "merge", "${skipTests}");
        mergeAndCheck.addGoal("check");
        jacoco.addExecution(mergeAndCheck);

        Build build = build();
        build.addPlugin(jacoco);

        runInjector(build, "pom", "/opt/agent/jacoco.jar");

        assertEquals("true", skip(jacoco, "merge-and-check"), "a root POM's check of the merged modules' data would check codiqo's coverage");
    }
    @Test
    void leavesAJacocoTheModuleOnlyManagesAlone() {
        Plugin managed = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        managed.addExecution(execution("check", "check", "${skipTests}"));
        PluginManagement management = new PluginManagement();
        management.addPlugin(managed);

        Build build = build();
        build.addPlugin(plugin(MAVEN_PLUGINS, SUREFIRE));
        build.setPluginManagement(management);

        runInjector(build, "/opt/agent/jacoco.jar");

        assertEquals("${skipTests}", skip(managed, "check"), "a plugin the module never declares runs nowhere");
        assertNull(managed.getConfiguration(), "nor is its configuration created");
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
    void refersTheArgLineTokenToTheArgLinePropertyThePomDefines() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} -Dfile.encoding=UTF-8"));
        build.addPlugin(surefire);
        build.addPlugin(plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN));
        Model model = model(build, "jar");
        model.addProperty("argLine", "--add-opens java.base/java.lang=ALL-UNNAMED -Xmx1g");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertTrue(argLine(surefire).startsWith("@{codiqo.frozen.argLine} -Dfile.encoding=UTF-8 "), "the token must refer to a property no plugin of the build writes, so no agent the build puts into argLine reaches the test JVM");
        assertEquals("--add-opens java.base/java.lang=ALL-UNNAMED -Xmx1g", project.getProperties().getProperty("codiqo.frozen.argLine"), "the static options the project's own build passes must reach the test JVM");
    }
    @Test
    void resolvesTheAgentReferencesAPropertyValueHolds() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        Xpp3Dom jacocoConfig = new Xpp3Dom("configuration");
        Xpp3Dom propertyName = new Xpp3Dom("propertyName");
        propertyName.setValue("jacocoArgs");
        jacocoConfig.addChild(propertyName);
        jacoco.setConfiguration(jacocoConfig);

        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} -Dx=1"));
        build.addPlugin(surefire);
        build.addPlugin(jacoco);
        Model model = model(build, "jar");
        model.addProperty("jacocoArgs", "--add-opens java.base/java.lang=ALL-UNNAMED @{argLine}");
        model.addProperty("argLine", "@{jacocoArgs} -Dfoo @{argLine}");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertEquals("--add-opens java.base/java.lang=ALL-UNNAMED  -Dfoo", project.getProperties().getProperty("codiqo.frozen.argLine"), "another agent property's value replaces its reference, without the references it holds in turn, and a reference to itself is removed");
        assertTrue(argLine(surefire).startsWith("@{codiqo.frozen.argLine} -Dx=1 "), "the argLine refers to the resolved value");
    }
    @Test
    void keepsTheValueAsThePomWroteIt() {
        Plugin jacoco = plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN);
        Xpp3Dom jacocoConfig = new Xpp3Dom("configuration");
        Xpp3Dom propertyName = new Xpp3Dom("propertyName");
        propertyName.setValue("jacocoArgs");
        jacocoConfig.addChild(propertyName);
        jacoco.setConfiguration(jacocoConfig);

        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine}${jacocoArgs} $${argLine} -Dlate=$@{argLine}"));
        build.addPlugin(surefire);
        build.addPlugin(jacoco);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-Dpattern=a$$b -Dfoo=$");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertEquals("-Dpattern=a$$b -Dfoo=$", project.getProperties().getProperty("codiqo.frozen.argLine"), "surefire fills the reference in raw, as it fills @{argLine} in the project's own build");
        assertTrue(evaluated(project, argLine(surefire)).startsWith("@{codiqo.frozen.argLine} ${argLine} -Dlate=$@{codiqo.frozen.argLine} "), "Maven reads its escaped ${argLine} as the project's own build reads it, and a late reference has no escape");
    }
    @Test
    void definesALoneReferenceBehindAnEmptyArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} ${extraArgs}"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", StringUtils.EMPTY);
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertEquals(StringUtils.EMPTY, project.getProperties().getProperty("extraArgs"), "an empty argLine's reference is removed, which leaves the lone reference Maven would drop");
        assertTrue(argLine(surefire).startsWith("${extraArgs} "), "the reference stays ahead of the agent");
    }
    @Test
    void removesAJacocoAgentTheProjectWroteIntoItsArgLineProperty() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} -Dfile.encoding=UTF-8"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-javaagent:\"/Users/John Doe/.m2/org.jacoco.agent-0.8.12-runtime.jar\"=destfile=target/ut.exec --add-opens java.base/java.lang=ALL-UNNAMED");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertEquals("--add-opens java.base/java.lang=ALL-UNNAMED", project.getProperties().getProperty("codiqo.frozen.argLine"), "the project's JaCoCo agent would abort the test JVM beside codiqo's, while its other options stay");
    }
    @Test
    void removesAJacocoAgentFromACreatedArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        runInjector(build, "jar", "/opt/agent/codiqo.jar", "'-javaagent:/a b/jacoco-agent.jar=destfile=target/it.exec' -Xmx1g");

        String result = argLine(surefire);
        assertTrue(result.startsWith("-Xmx1g "), "a created argLine carries the property's options without its JaCoCo agent");
        assertFalse(result.contains("jacoco-agent.jar"), "the project's JaCoCo agent must not reach the test JVM");
    }
    @Test
    void removesAJacocoAgentWrittenIntoTheArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-javaagent:/opt/jacocoagent.jar=destfile=x.exec -Xmx1g"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("-Xmx1g "), "a JaCoCo agent written straight into the argLine must not reach the test JVM either");
    }
    @Test
    void keepsOtherAgentsAndOptionsThatMentionJacoco() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        String written = "-javaagent:/home/runner/work/jacoco-tools/target/aspectjweaver.jar -Dit.agent=-javaagent:/x/jacocoagent.jar -javaagent:/x/profiler.jar=output=file,port=6300";
        surefire.setConfiguration(configurationWithArgLine(written));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith(written + StringUtils.SPACE), "only an argument whose agent jar is JaCoCo's is removed, and the argLine is otherwise left as written");
    }
    @Test
    void removesAJacocoAgentFromATabIndentedArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-javaagent:/r/org.jacoco.agent-0.8.12-runtime.jar=destfile=x\n\t\t--add-opens java.base/java.lang=ALL-UNNAMED\n\t\t-Xmx1g"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        String result = argLine(surefire);
        assertTrue(result.startsWith("--add-opens java.base/java.lang=ALL-UNNAMED"), "surefire turns every whitespace character into a space before it splits, so the agent ends at the line break");
        assertTrue(result.contains(" -Xmx1g "), "the options on the following lines stay");
        assertFalse(result.contains("org.jacoco.agent-0.8.12"), "the project's JaCoCo agent must not reach the test JVM");
    }
    @Test
    void keepsTheQuotesOfTheArgumentsLeft() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("\"-javaagent:${org.jacoco:org.jacoco.agent:jar:runtime}=destfile=x\" \"-javaagent:${org.mockito:mockito-core:jar}\" '-Dmsg=\"hi\"'"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("\"-javaagent:${org.mockito:mockito-core:jar}\" '-Dmsg=\"hi\"' "), "the quotes keep a path Maven fills in later in one piece, so each argument left keeps them as written");
    }
    @Test
    void leavesAnArgLineWithAnUnclosedQuoteAsItIs() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-javaagent:/x/jacocoagent.jar \"-Xmx1g"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("-javaagent:/x/jacocoagent.jar \"-Xmx1g "), "an argLine whose quote never closes is left for surefire to meet as in the project's own build");
    }
    @Test
    void removesAJacocoAgentWhoseOptionsHoldEscapedQuotes() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("\"-javaagent:/x/jacocoagent.jar=destfile=\\\"t a\\\"\" -Xmx1g"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        String result = argLine(surefire);
        assertTrue(result.startsWith("-Xmx1g "), "a backslash before a quote does not close the quote, so the agent is one argument and nothing of it is left behind");
        assertFalse(result.contains("jacocoagent.jar"), "the project's JaCoCo agent must not reach the test JVM");
    }
    @Test
    void readsABackslashBeforeAQuoteAsSurefireDoes() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Dmsg=\\\"hi -Dq=\\' -javaagent:/x/jacocoagent.jar -Dr=\\'"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        String result = argLine(surefire);
        assertTrue(result.startsWith("-Dmsg=\\\"hi -Dq=\\'  -Dr=\\' "), "each escaped quote is part of its own argument, so the agent between them is an argument of its own");
        assertFalse(result.contains("jacocoagent.jar"), "the project's JaCoCo agent must not reach the test JVM");
    }
    @Test
    void endsTheEscapeOfABackslashBeforeARemovedAgent() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Djava.io.tmpdir=C:\\temp\\ -javaagent:/x/jacocoagent.jar \"-Dfoo=a b\""));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        String result = argLine(surefire);
        assertTrue(result.startsWith("-Djava.io.tmpdir=C:\\temp\\ -Dcodiqo.removedJacocoAgent=true \"-Dfoo=a b\" "), "the agent's place ends the backslash's escape, so the quote after it still opens an argument");
        assertFalse(result.contains("jacocoagent.jar"), "the project's JaCoCo agent must not reach the test JVM");
    }
    @Test
    void appendsTheAgentAfterAnArgumentEndingInABackslash() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Djava.io.tmpdir=C:\\temp\\"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/build agent/org.jacoco.agent-runtime.jar");

        assertTrue(argLine(surefire).startsWith("-Djava.io.tmpdir=C:\\temp\\ -javaagent:\"/opt/build agent/"), "the quote of a spaced agent path comes after the dash, which ends the escape of the backslash before it");
    }
    @Test
    void namesTheAgentPropertyAJacocoPropertyNamePropertyGives() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{jacocoArgs} -Xmx1g"));
        build.addPlugin(surefire);
        build.addPlugin(plugin(JACOCO_GROUP_ID, JACOCO_PLUGIN));
        Model model = model(build, "jar");
        model.addProperty("jacoco.propertyName", "jacocoArgs");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("-Xmx1g "), "prepare-agent reads its propertyName from jacoco.propertyName, so a reference to that property is the agent's, and with nothing defined it is removed");
    }
    @Test
    void leavesTheStandInForAnEmptyReferenceAfterABackslash() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Djava.io.tmpdir=C:\\temp\\ @{argLine} \"-Dfoo=a b\""));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("-Djava.io.tmpdir=C:\\temp\\ -Dcodiqo.removedJacocoAgent=true \"-Dfoo=a b\" "), "the project's own build fills the reference with prepare-agent's agent, whose dash ends the backslash's escape, so the stand-in ends it here");
    }
    @Test
    void leavesTheStandInForAnAgentAfterALateReference() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} -javaagent:/x/jacocoagent.jar \"-Dfoo=a b\""));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-Djava.io.tmpdir=C:\\temp\\");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("@{codiqo.frozen.argLine} -Dcodiqo.removedJacocoAgent=true \"-Dfoo=a b\" "), "surefire fills the late reference in raw, and its value may end in a backslash whose escape the agent ended");
    }
    @Test
    void keepsAnEarlyReferenceEarly() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("${argLine} -Xmx1g"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "--add-opens java.base/java.lang=ALL-UNNAMED");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("${codiqo.frozen.argLine} -Xmx1g "), "Maven evaluates an early reference as it evaluates the original, and a surefire older than 2.17 fills no late one");
    }
    @Test
    void pointsALateReferenceToAPropertyHoldingAJacocoAgentAtItsCleanedCopy() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{coverageAgent} -Dx=1"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("coverageAgent", "-javaagent:/r/org.jacoco.agent-0.8.12-runtime.jar=destfile=target/ut.exec -Xmx1g");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("@{codiqo.frozen.coverageAgent} -Dx=1 "), "a property holding a JaCoCo agent is an agent property, whatever its name");
        assertEquals("-Xmx1g", project.getProperties().getProperty("codiqo.frozen.coverageAgent"), "its other options stay");
    }
    @Test
    void carriesTheArgLinePropertyIntoABlankArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine(null));
        build.addPlugin(surefire);

        runInjector(build, "jar", "/opt/agent/jacoco.jar", "-Xmx1g -Dfoo=bar");

        assertTrue(argLine(surefire).startsWith("-Xmx1g -Dfoo=bar "), "Maven fills a blank argLine with the ${argLine} default, as it fills a missing one");
    }
    @Test
    void leavesTheStandInAheadOfAReferenceAfterABackslash() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Djava.io.tmpdir=C:\\temp\\ @{argLine}"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "\"-Dfoo=a b\" -Xmx1g");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("-Djava.io.tmpdir=C:\\temp\\ -Dcodiqo.removedJacocoAgent=true @{codiqo.frozen.argLine} "), "the POM's value opens with a quote where prepare-agent's agent opened the value the project's own build fills in");
    }
    @Test
    void leavesNoStandInInsideQuotes() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("\"-Dchild.args=@{extra} @{argLine} -Xmx1g\" \"-Dchild.dir=C:\\temp\\ @{argLine}\""));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-Xmx2g");
        model.addProperty("extra", "-Dq=1");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("\"-Dchild.args=@{extra} @{codiqo.frozen.argLine} -Xmx1g\" \"-Dchild.dir=C:\\temp\\ @{codiqo.frozen.argLine}\" "), "a reference inside quotes is part of the quoted value, which the stand-in would change");
    }
    @Test
    void leavesTheStandInWhereAValueFilledInLaterClosesAQuote() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine}  @{argLine} '"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "\"x y\"\\");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("@{codiqo.frozen.argLine}  -Dcodiqo.removedJacocoAgent=true @{codiqo.frozen.argLine} ' "), "the first value's backslash escapes the second value's opening quote unless the stand-in ends that escape, and the lone ' would then leave surefire a quote never closed");
    }
    @Test
    void keepsAnArgLineEmptiedWithCombineSelfOverride() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        Xpp3Dom config = configurationWithArgLine(null);
        config.getChild("argLine").setAttribute("combine.self", "override");
        surefire.setConfiguration(config);
        build.addPlugin(surefire);

        runInjector(build, "jar", "/opt/agent/jacoco.jar", "-Xmx1g -Dfoo=bar");

        assertTrue(argLine(surefire).startsWith("-javaagent:"), "Maven fills no default into an argLine combine.self=\"override\" empties, so the project's own build passes none");
    }
    @Test
    void removesAnAgentWhoseJarNamesJacocosPremainClass(@TempDir Path directory) throws IOException {
        File jar = agentJar(directory.resolve("cov.jar"), "org.jacoco.agent.rt.internal_0d33b58.PreMain");
        File other = agentJar(directory.resolve("agent.jar"), "net.bytebuddy.agent.Installer");

        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-javaagent:" + jar + "=append=true -javaagent:" + other + " -Xmx1g"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        assertTrue(argLine(surefire).startsWith("-javaagent:" + other + " -Xmx1g "), "a jar whose Premain-Class is JaCoCo's agent is JaCoCo's, whatever its name and options, and any other agent stays");
    }
    @Test
    void carriesAnArgLineGivenToMavenIntoACreatedArgLine() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-Xmx1g");
        MavenProject project = new MavenProject(model);
        Properties systemProperties = new Properties();
        systemProperties.setProperty("argLine", "--add-opens java.base/java.lang=ALL-UNNAMED");

        runInjector(project, "/opt/agent/jacoco.jar", systemProperties);

        assertTrue(argLine(surefire).startsWith("--add-opens java.base/java.lang=ALL-UNNAMED "), "Maven's ${argLine} fallback reads a property given to Maven ahead of the project's");
    }
    @Test
    void namesTheAgentPropertyAJacocoPropertyNameGivenToMavenGives() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{jacocoArgs} -Xmx1g"));
        build.addPlugin(surefire);
        MavenProject project = new MavenProject(model(build, "jar"));
        Properties systemProperties = new Properties();
        systemProperties.setProperty("jacoco.propertyName", "jacocoArgs");

        runInjector(project, "/opt/agent/codiqo.jar", systemProperties);

        assertTrue(argLine(surefire).startsWith("-Xmx1g "), "prepare-agent's propertyName reads jacoco.propertyName as Maven's parameter evaluator does, a property given to Maven first");
    }
    @Test
    void removesAJacocoAgentCopiedUnderAnotherName() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-javaagent:/repo/target/agents/coverage.jar=append=true,destfile=/repo/target/ut.exec -Xmx1g"));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/codiqo.jar");

        String result = argLine(surefire);
        assertTrue(result.startsWith("-Xmx1g "), "an agent given an option only JaCoCo reads is JaCoCo's, whatever its jar is called");
        assertFalse(result.contains("coverage.jar"), "the project's JaCoCo agent must not reach the test JVM");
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
    void carriesAnArgLinePropertyWithoutExpressionsAsWritten() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);

        Model model = model(build, "jar");
        model.addProperty("argLine", "-Dpattern=a$$b -Dfoo=$");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertTrue(evaluated(project, argLine(surefire)).startsWith("-Dpattern=a$$b -Dfoo=$ "), "Maven reads every $$ of text with no expression as $, while surefire's own fallback passes the property on as written");
    }
    @Test
    void pointsALateReferenceInAnArgLineGivenToMavenAtTheCleanedCopy() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-Xmx1g -javaagent:/x/jacocoagent.jar=destfile=/x/ut.exec");
        MavenProject project = new MavenProject(model);
        Properties systemProperties = new Properties();
        systemProperties.setProperty("argLine", "@{argLine} -Xmx2g");

        runInjector(project, "/opt/agent/jacoco.jar", systemProperties);

        assertTrue(argLine(surefire).startsWith("@{codiqo.frozen.argLine} -Xmx2g -javaagent:"), "surefire fills a late reference of an argLine given to Maven from the project's argLine, where a prepare-agent that runs anyway puts its own agent beside codiqo's");
        assertEquals("-Xmx1g", project.getProperties().getProperty("codiqo.frozen.argLine"));
    }
    @Test
    void removesARenamedAgentAtAPathRelativeToTheModule(@TempDir Path module) throws IOException {
        Files.createDirectories(module.resolve("tools"));
        agentJar(module.resolve("tools/cov-agent.jar"), "org.jacoco.agent.rt.internal_0d33b58.PreMain");

        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} -Dx=1"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-javaagent:tools/cov-agent.jar=append=true,output=file -Xmx1g");
        MavenProject project = new MavenProject(model);
        project.setFile(module.resolve("pom.xml").toFile());

        runInjector(project, "/opt/agent/jacoco.jar");

        assertEquals("-Xmx1g", project.getProperties().getProperty("codiqo.frozen.argLine"), "the test JVM finds a relative agent jar from the module's directory, surefire's default working directory");
    }
    @Test
    void looksForARelativeAgentJarInTheConfiguredWorkingDirectory(@TempDir Path module) throws IOException {
        Files.createDirectories(module.resolve("work/agents"));
        agentJar(module.resolve("work/agents/cov.jar"), "org.jacoco.agent.rt.internal_0d33b58.PreMain");

        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        Xpp3Dom config = configurationWithArgLine("-javaagent:agents/cov.jar=append=true -Xmx1g");
        Xpp3Dom workingDirectory = new Xpp3Dom("workingDirectory");
        workingDirectory.setValue("work");
        config.addChild(workingDirectory);
        surefire.setConfiguration(config);
        build.addPlugin(surefire);
        MavenProject project = new MavenProject(model(build, "jar"));
        project.setFile(module.resolve("pom.xml").toFile());

        runInjector(project, "/opt/agent/jacoco.jar");

        assertTrue(argLine(surefire).startsWith("-Xmx1g "), "the test JVM starts in surefire's workingDirectory, a relative one read from the module's directory, and finds a relative agent jar there");
    }
    @Test
    void leavesTheStandInForAnAgentAfterAnEarlyReference() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("${build.tmp} -javaagent:/x/jacocoagent.jar=destfile=/y \"-Dfoo=a b\""));
        build.addPlugin(surefire);

        runInjector(build, "/opt/agent/jacoco.jar");

        assertTrue(argLine(surefire).startsWith("${build.tmp} -Dcodiqo.removedJacocoAgent=true \"-Dfoo=a b\" "), "Maven fills an early reference in when the test mojo runs, with a value that may end in a backslash whose escape the agent's dash ended");
    }
    @Test
    void keepsTheDollarsOfTextAheadOfARemovedAgentsExpression() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Dp=a$$b -javaagent:${settings.localRepository}/org/jacoco/org.jacoco.agent/0.8.12/org.jacoco.agent-0.8.12-runtime.jar=destfile=x"));
        build.addPlugin(surefire);
        MavenProject project = new MavenProject(model(build, "jar"));

        runInjector(project, "/opt/agent/jacoco.jar");

        assertTrue(evaluated(project, argLine(surefire)).startsWith("-Dp=a$$b -javaagent:"), "Maven passes the text ahead of the agent's expression on raw in the project's own build, and the cut leaves text with no expression");
    }
    @Test
    void readsTheDollarsAfterARemovedAgentsExpressionAsMavenDoes() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-javaagent:${settings.localRepository}/org/jacoco/org.jacoco.agent/0.8.12/org.jacoco.agent-0.8.12-runtime.jar=destfile=x -Dp=a$$b"));
        build.addPlugin(surefire);
        MavenProject project = new MavenProject(model(build, "jar"));

        runInjector(project, "/opt/agent/jacoco.jar");

        assertTrue(evaluated(project, argLine(surefire)).startsWith("-Dp=a$b -javaagent:"), "Maven reads every $$ after the argLine's last expression as $ in the project's own build");
    }
    @Test
    void readsTheArgLinePropertyAsMavensFallbackDoes() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-javaagent:${settings.localRepository}/org/jacoco/org.jacoco.agent/0.8.12/org.jacoco.agent-0.8.12-runtime.jar=destfile=x -Dp=a$$b");
        MavenProject project = new MavenProject(model);

        runInjector(project, "/opt/agent/jacoco.jar");

        assertTrue(evaluated(project, argLine(surefire)).startsWith("-Dp=a$b -javaagent:"), "Maven's ${argLine} fallback reads every $$ after the property's last expression as $ in the project's own build");
        assertNull(project.getProperties().getProperty("codiqo.frozen.argLine"), "no reference uses codiqo's copy of the property, so none is made");
    }
    @Test
    void logsNoRemovalFromAPropertyNoArgLineReads() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("-Xmx1g"));
        build.addPlugin(surefire);
        Model model = model(build, "jar");
        model.addProperty("argLine", "-javaagent:/x/jacocoagent.jar=destfile=/y -javaagent:/x/other-agent.jar -Xmx2g");
        MavenProject project = new MavenProject(model);

        Logger logger = (Logger) LoggerFactory.getLogger(JacocoAgentInjector.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        try {
            runInjector(project, "/opt/agent/jacoco.jar");
        } finally {
            logger.detachAppender(logged);
        }

        assertTrue(logged.list.stream().map(ILoggingEvent::getFormattedMessage).noneMatch(message -> message.contains("argLine property")), "no test argLine reads the property, so nothing removed from it or kept in it reaches a test JVM");
        assertNull(project.getProperties().getProperty("codiqo.frozen.argLine"), "and codiqo keeps no copy of it");
    }
    @Test
    void readsAnArgLineGivenToMavenOnlyWhereAnArgLineIsCreated() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        surefire.setConfiguration(configurationWithArgLine("@{argLine} -Dx=1"));
        build.addPlugin(surefire);
        MavenProject project = new MavenProject(model(build, "jar"));
        Properties systemProperties = new Properties();
        systemProperties.setProperty("argLine", "-javaagent:/x/jacocoagent.jar=destfile=/y -Xmx1g");

        Logger logger = (Logger) LoggerFactory.getLogger(JacocoAgentInjector.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        try {
            runInjector(project, "/opt/agent/jacoco.jar", systemProperties);
        } finally {
            logger.detachAppender(logged);
        }

        assertTrue(logged.list.stream().map(ILoggingEvent::getFormattedMessage).noneMatch(message -> message.contains("given to Maven")), "an explicit argLine never reads the ${argLine} fallback, so codiqo removed nothing from it that a test JVM would have got");
    }
    @Test
    void readsAnArgLineGivenToMavenAsMavensFallbackDoes() {
        Build build = build();
        Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
        build.addPlugin(surefire);
        MavenProject project = new MavenProject(model(build, "jar"));
        Properties systemProperties = new Properties();
        systemProperties.setProperty("argLine", "-javaagent:${settings.localRepository}/org/jacoco/org.jacoco.agent/0.8.12/org.jacoco.agent-0.8.12-runtime.jar=destfile=x -Dp=a$$b");

        runInjector(project, "/opt/agent/jacoco.jar", systemProperties);

        assertTrue(evaluated(project, argLine(surefire)).startsWith("-Dp=a$b -javaagent:"), "Maven's ${argLine} fallback reads every $$ after the last expression of an argLine given to Maven as $ in the project's own build");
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
    /**
     * Whatever an argLine that refers to no agent property holds, the test JVM gets the project's own arguments less its
     * JaCoCo agents, then codiqo's: the argLine as the POM writes it and as the injector leaves it are each read the way
     * the test JVM gets them, by
     * Maven's parameter evaluator and then by surefire's own split ({@link #testJvmArguments}). The injector splits the
     * argLine itself, since its arguments' spans are what it cuts, and reads Maven's {@code $$} itself, since the
     * evaluator offers no reading that leaves an expression in place; this holds both, and the stand-ins it leaves
     * where a backslash's escape would run on, to the libraries that decide what the test JVM gets. An argLine surefire
     * refuses, a quote in it never closed, stays refused. References to the agent properties are left to the tests
     * above: what the project's own build fills in for them is a plugin's doing, which no library reads. Each argLine
     * is a module of its own, so the injector's
     * once-per-module log lines, the warning about a quote never closed included, would repeat for thousands of them;
     * the run logs errors alone.
     */
    @Test
    void leavesTheTestJvmTheProjectsOwnArgumentsLessItsJacocoAgents() {
        Logger logger = (Logger) LoggerFactory.getLogger(JacocoAgentInjector.class);
        Level level = logger.getLevel();
        logger.setLevel(Level.ERROR);
        try {
            assertTheTestJvmGetsTheProjectsOwnArgumentsLessItsJacocoAgents();
        } finally {
            logger.setLevel(level);
        }
    }
    private static void assertTheTestJvmGetsTheProjectsOwnArgumentsLessItsJacocoAgents() {
        Random random = new Random(SEED);
        for (int n = 0; n < GENERATED_ARG_LINES; n++) {
            StringBuilder written = new StringBuilder();
            appendPieces(random, written, ARG_LINE_PIECES, WRITTEN_AGENTS_AND_ONE_WITH_AN_EXPRESSION);
            if (random.nextInt(UNCLOSED_ODDS) == 0) {
                written.append(UNCLOSED_EXPRESSION);
                appendPieces(random, written, UNCLOSED_TAIL_PIECES, WRITTEN_AGENTS);
            }

            Build build = build();
            Plugin surefire = plugin(MAVEN_PLUGINS, SUREFIRE);
            surefire.setConfiguration(configurationWithArgLine(written.toString()));
            build.addPlugin(surefire);
            MavenProject project = new MavenProject(model(build, "jar"));

            Set<String> definedBefore = project.getProperties().stringPropertyNames();
            runInjector(project, AGENT_JAR);
            String cleaned = argLine(surefire);

            /**
             * the one property the injector may define: a reference the argLine is alone once the JaCoCo agents are
             * cut out, which Maven would drop as an argLine of its own and codiqo's agent would leave as text, so it is
             * defined as empty (definesAnUndefinedLonePropertyReferenceAsEmpty), and the project's own argLine is read
             * with it
             */
            for (String name : Sets.difference(project.getProperties().stringPropertyNames(), definedBefore)) {
                assertEquals("${" + name + "} " + CODIQO_AGENT, cleaned, "written [" + written + "]: only a lone reference is defined");
                assertEquals(StringUtils.EMPTY, project.getProperties().getProperty(name), "written [" + written + "]: and as empty");
            }

            Optional<List<String>> expected = testJvmArguments(project, written.toString()).map(arguments -> Stream.concat(arguments.stream().filter(not(JACOCO_AGENT_ARGUMENTS::contains)), Stream.of(CODIQO_AGENT)).toList());
            assertEquals(expected, testJvmArguments(project, cleaned).map(arguments -> arguments.stream().filter(argument -> !argument.startsWith(STAND_IN)).toList()), "written [" + written + "] cleaned [" + cleaned + "]");
        }
    }
    /** a random run of pieces, each one of the agents between spaces at {@link #AGENT_ODDS}, appended to a generated argLine */
    private static void appendPieces(Random random, StringBuilder argLine, List<String> pieces, List<String> agents) {
        for (int piece = random.nextInt(MAX_PIECES); piece >= 0; piece--) {
            if (random.nextInt(AGENT_ODDS) == 0) {
                argLine.append(StringUtils.SPACE).append(agents.get(random.nextInt(agents.size()))).append(StringUtils.SPACE);
            } else {
                argLine.append(pieces.get(random.nextInt(pieces.size())));
            }
        }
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
        runInjector(project, agentJar, new Properties());
    }
    private static void runInjector(MavenProject project, String agentJar, Properties systemProperties) {
        MavenSession session = mock(MavenSession.class);
        when(session.getAllProjects()).thenReturn(List.of(project));
        when(session.getSystemProperties()).thenReturn(systemProperties);
        when(session.getUserProperties()).thenReturn(new Properties());

        System.setProperty(CoverageInjectorConfig.PROP_AGENT_JAR, agentJar);
        assertDoesNotThrow(() -> new JacocoAgentInjector().afterProjectsRead(session));
    }
    /** what Maven's parameter evaluator hands the test mojo for an argLine's text */
    private static String evaluated(MavenProject project, String text) {
        MavenSession session = mock(MavenSession.class);
        when(session.getCurrentProject()).thenReturn(project);
        when(session.getSystemProperties()).thenReturn(new Properties());
        when(session.getUserProperties()).thenReturn(new Properties());

        MojoDescriptor mojo = new MojoDescriptor();
        mojo.setPluginDescriptor(new PluginDescriptor());
        PluginParameterExpressionEvaluator evaluator = new PluginParameterExpressionEvaluator(session, new MojoExecution(mojo));
        return (String) assertDoesNotThrow(() -> evaluator.evaluate(text));
    }
    /**
     * the arguments a test JVM gets for an argLine's text: Maven's parameter evaluator reads the text when the test mojo
     * runs, and surefire 3 makes each whitespace character of the result a space (its stripWhitespace) and splits it
     * with the translateCommandline of the maven-shared-utils it shades, the copy this calls; empty where surefire
     * refuses it with a quote never closed
     */
    private static Optional<List<String>> testJvmArguments(MavenProject project, String argLine) {
        String evaluated = StringUtils.defaultString(evaluated(project, argLine)).replaceAll("\\s", StringUtils.SPACE);
        try {
            return Optional.of(List.of(CommandLineUtils.translateCommandline(evaluated)));
        } catch (CommandLineException err) {
            return Optional.empty();
        }
    }
    private static File agentJar(Path path, String premainClass) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", premainClass);
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            jar.flush();
        }
        return path.toFile();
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
    private static PluginExecution execution(String id, String goal, String skip) {
        PluginExecution toReturn = new PluginExecution();
        toReturn.setId(id);
        toReturn.addGoal(goal);
        Optional.ofNullable(skip).ifPresent(value -> {
            Xpp3Dom skipChild = new Xpp3Dom("skip");
            skipChild.setValue(value);
            Xpp3Dom config = new Xpp3Dom("configuration");
            config.addChild(skipChild);
            toReturn.setConfiguration(config);
        });
        return toReturn;
    }
    private static String skip(Plugin plugin, String id) {
        Xpp3Dom config = (Xpp3Dom) plugin.getExecutionsAsMap().get(id).getConfiguration();
        assertNotNull(config, "expected a configuration on the execution " + id);
        return config.getChild("skip").getValue();
    }

    private static String argLine(Plugin plugin) {
        Xpp3Dom config = (Xpp3Dom) plugin.getConfiguration();
        assertNotNull(config, "expected an injected configuration on " + plugin.getArtifactId());
        Xpp3Dom argLine = config.getChild("argLine");
        assertNotNull(argLine, "expected an injected argLine on " + plugin.getArtifactId());
        return argLine.getValue();
    }
}
