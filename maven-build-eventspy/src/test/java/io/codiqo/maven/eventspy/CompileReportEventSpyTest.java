package io.codiqo.maven.eventspy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.model.Activation;
import org.apache.maven.model.ActivationFile;
import org.apache.maven.model.Build;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.Profile;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.compiler.CompilationFailureException;
import org.apache.maven.project.MavenProject;
import org.apache.maven.toolchain.Toolchain;
import org.apache.maven.toolchain.ToolchainManager;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.codehaus.plexus.util.xml.Xpp3DomBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompileReportEventSpyTest {
    private static final String ERRORS = """
            /w/api/src/main/java/demo/Api.java:[5,16] cannot find symbol
              symbol:   variable identity
              location: class demo.Api
            /w/api/src/main/java/demo/Api.java:[8,17] incompatible types: java.lang.String cannot be converted to int
            """;

    @TempDir
    Path tempDir;

    @TempDir
    Path repository;

    @AfterEach
    void tearDown() {
        System.clearProperty(CompileReport.PROP_REPORT_FILE);
    }
    @Test
    void recordsEachModulesResultWhatCanSeeItAndTheCompilersList() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject core = project("core");
        MavenProject api = project("api");
        MavenProject web = project("web");
        MavenProject tool = project("tool");
        web.getBuild().addPlugin(plugin("org.apache.maven.plugins", "maven-dependency-plugin", configuration("""
                <configuration><artifactItems><artifactItem><groupId>demo</groupId><artifactId>tool</artifactId></artifactItem></artifactItems></configuration>""")));

        ProjectDependencyGraph graph = mock(ProjectDependencyGraph.class);
        when(graph.getDownstreamProjects(core, false)).thenReturn(List.of(api));
        when(graph.getDownstreamProjects(api, false)).thenReturn(List.of(web));
        MavenSession session = session(graph, core, api, web, tool);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.ProjectSucceeded, session, core, null, null));
        CompilationFailureException failure = new CompilationFailureException(ERRORS);
        spy.onEvent(event(ExecutionEvent.Type.MojoFailed, session, api, compiler("<fork default-value=\"false\">${maven.compiler.fork}</fork>"), failure));
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, api, null, new LifecycleExecutionException("Failed to execute goal on project api", failure)));
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, tool, null, new LifecycleExecutionException("enforcer rule failed")));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(List.of(
                module("core", List.of("demo:api:1", "demo:web:1"), CompileReport.Result.SUCCEEDED, StringUtils.EMPTY),
                module("api", List.of("demo:web:1"), CompileReport.Result.FAILED, ERRORS),
                module("web", List.of(), CompileReport.Result.NOT_BUILT, StringUtils.EMPTY),
                module("tool", List.of("demo:web:1"), CompileReport.Result.FAILED, StringUtils.EMPTY)),
                read(report));
    }
    /** a rebuild may add a fourth part to the version, which Maven's own version parser reads as major version 0 */
    @Test
    void keepsTheListOfACompilerRebuiltWithAFourPartVersion() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject api = project("api");
        MavenSession session = session(mock(ProjectDependencyGraph.class), api);
        CompilationFailureException failure = new CompilationFailureException(ERRORS);
        MojoExecution rebuilt = compiler(StringUtils.EMPTY);
        when(rebuilt.getVersion()).thenReturn("3.13.0.2");

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.MojoFailed, session, api, rebuilt, failure));
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, api, null, failure));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(ERRORS, read(report).iterator().next().getCompilerMessages());
    }
    /** a forked javac whose output the plugin could not read, or failOnWarning, throws the same failure with the warnings */
    @Test
    void keepsNoListFromAFailureThatCanHoldWarnings() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject api = project("api");
        MavenSession session = session(mock(ProjectDependencyGraph.class), api);
        CompilationFailureException failure = new CompilationFailureException(ERRORS);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        for (String configuration : List.of("<fork>true</fork>", "<failOnWarning>true</failOnWarning>", "<compilerId>eclipse</compilerId>",
                "<forceLegacyJavacApi>true</forceLegacyJavacApi>", "<forceJavacCompilerUse>true</forceJavacCompilerUse>",
                "<jdkToolchain><version>17</version></jdkToolchain>")) {
            spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
            spy.onEvent(event(ExecutionEvent.Type.MojoFailed, session, api, compiler(configuration), failure));
            spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, api, null, failure));
            spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

            assertEquals(StringUtils.EMPTY, read(report).iterator().next().getCompilerMessages(), configuration);
        }

        MojoExecution legacy = compiler(StringUtils.EMPTY);
        when(legacy.getVersion()).thenReturn("2.5.1");
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.MojoFailed, session, api, legacy, failure));
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, api, null, failure));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(StringUtils.EMPTY, read(report).iterator().next().getCompilerMessages(), "maven-compiler-plugin 2 always parsed javac's text");

        MojoExecution next = compiler(StringUtils.EMPTY);
        when(next.getVersion()).thenReturn("4.0.0-beta-5");
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.MojoFailed, session, api, next, failure));
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, api, null, failure));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(StringUtils.EMPTY, read(report).iterator().next().getCompilerMessages(), "maven-compiler-plugin 4 throws another failure");
    }
    /** any plugin may put a JDK toolchain into the build context, and maven-compiler-plugin then forks javac */
    @Test
    void keepsNoListWhenAJdkToolchainIsInTheBuildContext() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject api = project("api");
        MavenSession session = session(mock(ProjectDependencyGraph.class), api);
        ToolchainManager toolchains = mock(ToolchainManager.class);
        when(toolchains.getToolchainFromBuildContext("jdk", session)).thenReturn(mock(Toolchain.class));
        CompilationFailureException failure = new CompilationFailureException(ERRORS);

        CompileReportEventSpy spy = new CompileReportEventSpy(toolchains);
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.MojoFailed, session, api, compiler(StringUtils.EMPTY), failure));
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, api, null, failure));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(StringUtils.EMPTY, read(report).iterator().next().getCompilerMessages());
    }
    /** the reactor graph links web to core only at the version the reactor builds, and the commit moved core on */
    @Test
    void aModuleNamingAnotherAtAnyVersionCanSeeIt() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject core = project("core");
        MavenProject web = project("web");
        Dependency previous = new Dependency();
        previous.setGroupId("demo");
        previous.setArtifactId("core");
        previous.setVersion("0.9");
        web.getModel().addDependency(previous);
        MavenSession session = session(mock(ProjectDependencyGraph.class), core, web);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(List.of("demo:web:1"), read(report).iterator().next().getDownstream());
    }
    /** maven-dependency-plugin names what it unpacks as one {@code groupId:artifactId:version:type:classifier} value */
    @Test
    void aModuleNamingAnotherInOneValueCanSeeIt() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject shared = project("shared");
        MavenProject client = project("client");
        client.getBuild().addPlugin(plugin("org.apache.maven.plugins", "maven-dependency-plugin", configuration(
                "<configuration><artifact>demo:shared:1:jar:sources</artifact></configuration>")));
        MavenSession session = session(mock(ProjectDependencyGraph.class), shared, client);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(List.of("demo:client:1"), read(report).iterator().next().getDownstream());
    }
    @Test
    void aModuleWhoseCompilerCannotFailIsUnchecked() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject legacy = project("legacy");
        MavenSession session = session(mock(ProjectDependencyGraph.class), legacy);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        for (String configuration : List.of("<failOnError>false</failOnError>", "<skipMain>true</skipMain>", "<skip>true</skip>")) {
            spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
            spy.onEvent(event(ExecutionEvent.Type.MojoSucceeded, session, legacy, compiler(configuration), null));
            spy.onEvent(event(ExecutionEvent.Type.ProjectSucceeded, session, legacy, null, null));
            spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

            assertEquals(CompileReport.Result.UNCHECKED, read(report).iterator().next().getResult(), configuration);
        }

        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.MojoSucceeded, session, legacy, compiler("<failOnError default-value=\"true\">${maven.compiler.failOnError}</failOnError>"), null));
        spy.onEvent(event(ExecutionEvent.Type.ProjectSucceeded, session, legacy, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(CompileReport.Result.SUCCEEDED, read(report).iterator().next().getResult());
    }
    /** the module-info pattern of maven-compiler-plugin's documentation adds an execution bound to no phase */
    @Test
    void aCompilerExecutionWithoutAPhaseLeavesTheResult() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject api = project("api");
        Plugin compiler = plugin("org.apache.maven.plugins", "maven-compiler-plugin", null);
        PluginExecution baseCompile = new PluginExecution();
        baseCompile.setId("base-compile");
        baseCompile.addGoal("compile");
        compiler.addExecution(baseCompile);
        api.getBuild().addPlugin(compiler);
        MavenSession session = session(mock(ProjectDependencyGraph.class), api);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, api, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(CompileReport.Result.FAILED, read(report).iterator().next().getResult());
    }
    /** an integration-test source set compiled at {@code pre-integration-test} never compiles in {@code clean package} */
    @Test
    void aModuleCompilingAfterPackageIsUnchecked() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject service = project("service");
        Plugin compiler = plugin("org.apache.maven.plugins", "maven-compiler-plugin", null);
        PluginExecution integrationTests = new PluginExecution();
        integrationTests.setId("compile-it");
        integrationTests.setPhase("pre-integration-test");
        compiler.addExecution(integrationTests);
        service.getBuild().addPlugin(compiler);
        MavenSession session = session(mock(ProjectDependencyGraph.class), service);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.ProjectSucceeded, session, service, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(CompileReport.Result.UNCHECKED, read(report).iterator().next().getResult());
    }
    /**
     * An antrun fileset names a sibling's sources in an attribute, a generator reads a sibling's build output before that
     * sibling wrote it, the expressions known when the session starts are filled in, and any other expression left for
     * the mojo to evaluate can name any path when a path follows it, and none when it stands alone or a path in a later
     * word holds the separator.
     */
    @Test
    void recordsPathsInAttributesNotYetWrittenAndLeftToTheMojo() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject legacy = project("legacy");
        legacy.getBuild().addPlugin(plugin("org.apache.maven.plugins", "maven-antrun-plugin", configuration(
                "<configuration><target><copy todir=\"target/shared\"><fileset dir=\"../shared/src/main/java\"/></copy></target></configuration>")));
        MavenProject client = project("client");
        client.getBuild().addPlugin(plugin("org.codehaus.mojo", "build-helper-maven-plugin", configuration(
                "<configuration><sources><source>../api/target/generated-sources/openapi</source></sources></configuration>")));
        MavenProject twin = project("twin");
        twin.getBuild().addPlugin(plugin("org.codehaus.mojo", "build-helper-maven-plugin", configuration(
                "<configuration><sources><source>${session.executionRootDirectory}/other/src/main/java</source></sources></configuration>")));
        MavenProject tests = project("tests");
        tests.getBuild().addPlugin(plugin("org.apache.maven.plugins", "maven-surefire-plugin", configuration(
                "<configuration><argLine>${argLine} -Xmx1g</argLine><reportsDirectory>../reports/${surefire.forkNumber}</reportsDirectory></configuration>")));
        MavenProject nested = project("nested");
        nested.getBuild().addPlugin(plugin("org.codehaus.mojo", "build-helper-maven-plugin", configuration(
                "<configuration><sources><source>${env.SPEC_HOME}/api.yaml</source></sources></configuration>")));
        MavenProject agent = project("agent");
        agent.getBuild().addPlugin(plugin("org.apache.maven.plugins", "maven-surefire-plugin", configuration(
                "<configuration><argLine>-javaagent:\"${settings.localRepository}/org/mockito/mockito-core.jar\"</argLine>"
                        + "<forkArgs>${argLine} --add-opens java.base/java.lang=ALL-UNNAMED</forkArgs></configuration>")));
        MavenProject child = project("child");
        child.setParent(project("parent"));
        child.getBuild().addPlugin(plugin("org.apache.maven.plugins", "maven-checkstyle-plugin", configuration(
                "<configuration><configLocation>${project.parent.basedir}/checkstyle.xml</configLocation></configuration>")));
        MavenProject runner = project("runner");
        runner.getBuild().addPlugin(plugin("org.codehaus.mojo", "exec-maven-plugin", configuration(
                "<configuration><workingDirectory>${session.executionRootDirectory}</workingDirectory><basedir>..</basedir></configuration>")));
        MavenSession session = session(mock(ProjectDependencyGraph.class), legacy, client, twin, tests, nested, agent, child, runner);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        Iterator<CompileReport.ModuleBuild> modules = read(report).iterator();
        assertEquals(List.of(sourceRoot("legacy"), tempDir.resolve("shared/src/main/java").toString()), modules.next().getInputs());
        assertEquals(List.of(sourceRoot("client"), tempDir.resolve("api/target/generated-sources/openapi").toString()), modules.next().getInputs());
        assertEquals(List.of(sourceRoot("twin"), tempDir.resolve("other/src/main/java").toString()), modules.next().getInputs());
        assertEquals(List.of(sourceRoot("tests"), tempDir.resolve("reports").toString()), modules.next().getInputs());
        assertEquals(List.of(sourceRoot("nested"), tempDir.toString()), modules.next().getInputs());
        assertEquals(List.of(sourceRoot("agent"), repository.resolve("org/mockito/mockito-core.jar").toString()), modules.next().getInputs());
        assertEquals(List.of(sourceRoot("child"), tempDir.resolve("parent/checkstyle.xml").toString()), modules.next().getInputs());
        assertEquals(List.of(sourceRoot("runner")), modules.next().getInputs(), "a directory the module lies in is a working directory");
    }
    /**
     * A quoted or bracketed argument, javac's {@code @} argument file, a path a plugin opens relative to the top of the
     * build, a system-scoped jar, a build filter and a profile's activation file all name paths a module reads.
     */
    @Test
    void recordsThePathsAPomNamesOutsidePluginElements() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        Path spec = Files.writeString(Files.createDirectories(tempDir.resolve("api/src/main/resources")).resolve("spec.yaml"), "openapi: 3.1.0");
        MavenProject client = project("client");
        client.getBuild().addPlugin(plugin("org.codehaus.mojo", "exec-maven-plugin", configuration(
                "<configuration><commandlineArgs>--spec \"../spec/api.yaml\" [../list] @../shared/javac.args</commandlineArgs>"
                        + "<arguments><argument>api/src/main/resources/spec.yaml</argument><argument>.</argument></arguments></configuration>")));
        Dependency vendor = new Dependency();
        vendor.setGroupId("local");
        vendor.setArtifactId("vendor");
        vendor.setScope("system");
        vendor.setSystemPath(tempDir.resolve("core/lib/vendor.jar").toString());
        client.getModel().addDependency(vendor);
        client.getBuild().addFilter("../filters/client.properties");
        Profile generated = new Profile();
        ActivationFile marker = new ActivationFile();
        marker.setExists("../core/target/marker");
        Activation activation = new Activation();
        activation.setFile(marker);
        generated.setActivation(activation);
        client.getModel().addProfile(generated);
        MavenSession session = session(mock(ProjectDependencyGraph.class), client);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(List.of(sourceRoot("client"), tempDir.resolve("core/lib/vendor.jar").toString(), tempDir.resolve("filters/client.properties").toString(),
                tempDir.resolve("core/target/marker").toString(), tempDir.resolve("spec/api.yaml").toString(), tempDir.resolve("list").toString(),
                tempDir.resolve("shared/javac.args").toString(), spec.toString()), read(report).iterator().next().getInputs());
    }
    /** a plugin swapping a configured root for a copy of its own while the module builds leaves both read */
    @Test
    void keepsTheInputsReadWhenTheSessionStarted() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        MavenProject legacy = project("legacy");
        legacy.addCompileSourceRoot(tempDir.resolve("shared/src").toString());
        MavenSession session = session(mock(ProjectDependencyGraph.class), legacy);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        legacy.getCompileSourceRoots().remove(tempDir.resolve("shared/src").toString());
        legacy.addCompileSourceRoot(tempDir.resolve("legacy/target/delombok").toString());
        spy.onEvent(event(ExecutionEvent.Type.ProjectFailed, session, legacy, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(List.of(sourceRoot("legacy"), tempDir.resolve("shared/src").toString(), tempDir.resolve("legacy/target/delombok").toString()),
                read(report).iterator().next().getInputs());
    }
    /** build-helper adds {@code ../other/src/main/java} only while twin builds, and the build never reached twin */
    @Test
    void recordsThePathsOutsideItsDirectoryAModuleTheBuildNeverReachedReads() throws IOException {
        Path report = tempDir.resolve("compile-report.properties");
        System.setProperty(CompileReport.PROP_REPORT_FILE, report.toString());
        Path shared = Files.createDirectories(tempDir.resolve("other").resolve("src").resolve("main").resolve("java"));
        MavenProject twin = project("twin");
        Plugin buildHelper = plugin("org.codehaus.mojo", "build-helper-maven-plugin", null);
        PluginExecution addSource = new PluginExecution();
        addSource.setConfiguration(configuration("<configuration><sources><source>../other/src/main/java</source></sources><encoding>UTF-8</encoding></configuration>"));
        buildHelper.addExecution(addSource);
        twin.getBuild().addPlugin(buildHelper);
        Path spec = Files.writeString(Files.createDirectories(tempDir.resolve("spec")).resolve("api.yaml"), "openapi: 3.1.0");
        twin.getBuild().addPlugin(plugin("org.apache.maven.plugins", "maven-compiler-plugin",
                configuration("<configuration><compilerArgs><arg>-Aspec=../spec/api.yaml -Xlint:all</arg></compilerArgs></configuration>")));
        MavenSession session = session(mock(ProjectDependencyGraph.class), twin);

        CompileReportEventSpy spy = new CompileReportEventSpy(mock(ToolchainManager.class));
        spy.onEvent(event(ExecutionEvent.Type.SessionStarted, session, null, null, null));
        spy.onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertEquals(List.of(sourceRoot("twin"), shared.toString(), spec.toString()), read(report).iterator().next().getInputs());
    }
    @Test
    void writesNothingWithoutTheProperty() {
        Path report = tempDir.resolve("compile-report.properties");
        MavenSession session = mock(MavenSession.class);

        new CompileReportEventSpy(mock(ToolchainManager.class)).onEvent(event(ExecutionEvent.Type.SessionEnded, session, null, null, null));

        assertFalse(Files.exists(report));
    }
    private MavenProject project(String artifactId) {
        MavenProject toReturn = new MavenProject();
        toReturn.setGroupId("demo");
        toReturn.setArtifactId(artifactId);
        toReturn.setVersion("1");
        toReturn.setFile(new File(basedir(artifactId), "pom.xml"));
        toReturn.setBuild(new Build());
        toReturn.addCompileSourceRoot(sourceRoot(artifactId));
        return toReturn;
    }
    private CompileReport.ModuleBuild module(String artifactId, List<String> downstream, CompileReport.Result result, String messages) {
        return new CompileReport.ModuleBuild("demo:" + artifactId + ":1", basedir(artifactId), new File(basedir(artifactId), "pom.xml").getAbsolutePath(), "jar", List.of(sourceRoot(artifactId)), downstream, result, messages);
    }
    private String basedir(String module) {
        return tempDir.resolve(module).toAbsolutePath().toString();
    }
    private String sourceRoot(String module) {
        return tempDir.resolve(module).resolve("src").resolve("main").resolve("java").toAbsolutePath().toString();
    }
    /** the report as the plugin's own reader reads it, which this module cannot see */
    private static List<CompileReport.ModuleBuild> read(Path file) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }

        List<CompileReport.ModuleBuild> toReturn = new ArrayList<>();
        for (int index = 0; index < Integer.parseInt(properties.getProperty(CompileReport.MODULES)); index++) {
            String prefix = CompileReport.MODULE_PREFIX + index + CompileReport.FIELD_SEPARATOR;
            toReturn.add(new CompileReport.ModuleBuild(
                    properties.getProperty(prefix + CompileReport.ID),
                    properties.getProperty(prefix + CompileReport.BASEDIR),
                    properties.getProperty(prefix + CompileReport.POM),
                    properties.getProperty(prefix + CompileReport.PACKAGING),
                    Arrays.asList(StringUtils.split(properties.getProperty(prefix + CompileReport.INPUTS), CompileReport.LIST_SEPARATOR)),
                    Arrays.asList(StringUtils.split(properties.getProperty(prefix + CompileReport.DOWNSTREAM), CompileReport.LIST_SEPARATOR)),
                    CompileReport.Result.valueOf(properties.getProperty(prefix + CompileReport.RESULT)),
                    properties.getProperty(prefix + CompileReport.COMPILER_MESSAGES)));
        }
        return toReturn;
    }
    private MavenSession session(ProjectDependencyGraph graph, MavenProject... projects) {
        MavenSession toReturn = mock(MavenSession.class);
        when(toReturn.getExecutionRootDirectory()).thenReturn(tempDir.toString());
        when(toReturn.getRequest()).thenReturn(new DefaultMavenExecutionRequest().setLocalRepositoryPath(repository.toFile()));
        when(toReturn.getProjects()).thenReturn(List.of(projects));
        when(toReturn.getProjectDependencyGraph()).thenReturn(graph);
        when(toReturn.getSystemProperties()).thenReturn(new Properties());
        when(toReturn.getUserProperties()).thenReturn(new Properties());
        return toReturn;
    }
    private static MojoExecution compiler(String parameters) {
        MojoExecution toReturn = mock(MojoExecution.class);
        when(toReturn.getGroupId()).thenReturn("org.apache.maven.plugins");
        when(toReturn.getArtifactId()).thenReturn("maven-compiler-plugin");
        when(toReturn.getVersion()).thenReturn("3.16.0");
        when(toReturn.getConfiguration()).thenReturn(configuration("<configuration>" + parameters + "</configuration>"));
        return toReturn;
    }
    private static Plugin plugin(String groupId, String artifactId, Xpp3Dom configuration) {
        Plugin toReturn = new Plugin();
        toReturn.setGroupId(groupId);
        toReturn.setArtifactId(artifactId);
        toReturn.setConfiguration(configuration);
        return toReturn;
    }
    private static Xpp3Dom configuration(String xml) {
        for (;;) {
            try {
                return Xpp3DomBuilder.build(new StringReader(xml));
            } catch (Exception err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }
    private static ExecutionEvent event(ExecutionEvent.Type type, MavenSession session, MavenProject project, MojoExecution mojo, Exception error) {
        ExecutionEvent toReturn = mock(ExecutionEvent.class);
        when(toReturn.getType()).thenReturn(type);
        when(toReturn.getSession()).thenReturn(session);
        when(toReturn.getProject()).thenReturn(project);
        when(toReturn.getMojoExecution()).thenReturn(mojo);
        when(toReturn.getException()).thenReturn(error);
        return toReturn;
    }
}
