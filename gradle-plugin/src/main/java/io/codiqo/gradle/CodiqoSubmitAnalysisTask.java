package io.codiqo.gradle;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import javax.inject.Inject;

import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Task;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;

import com.google.common.collect.Lists;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import io.codiqo.gradle.model.AnalysisRequest;
import io.codiqo.submit.auth.CodiqoCredentials;
import io.codiqo.submit.auth.CredentialStore;

/**
 * Forks the shared analysis engine into its own JVM against the model collected off the execution path (see
 * {@link GradleModelCollector}, wired at taskGraph.whenReady), so the task resolves nothing during execution and works
 * under Gradle's parallel execution.
 *
 * <p>The engine deliberately does NOT run inside the daemon: its heap would then be the analysed project's own
 * {@code org.gradle.jvmargs} — micrometer pins {@code -Xmx1g}, which OOMs the ClassGraph scan. Maven is immune because
 * its fork takes heap from {@code MAVEN_OPTS}, which codiqo controls; this fork is the equivalent seam.
 */
public abstract class CodiqoSubmitAnalysisTask extends DefaultTask {
    private static final String SLF4J_SIMPLE_PREFIX = "org.slf4j.simpleLogger.";

    private AnalysisRequest request;
    private List<Task> scheduledTasks = List.of();
    private Map<String, Throwable> unresolvedClasspaths = Map.of();
    private Optional<ModuleBuilds> moduleBuilds = Optional.empty();

    @Inject
    protected abstract ExecOperations getExecOperations();

    @Inject
    protected abstract ObjectFactory getObjectFactory();

    public void setRequest(AnalysisRequest request) {
        this.request = request;
    }
    public void setScheduledTasks(List<Task> scheduledTasks) {
        this.scheduledTasks = scheduledTasks;
    }
    public void setUnresolvedClasspaths(Map<String, Throwable> unresolvedClasspaths) {
        this.unresolvedClasspaths = unresolvedClasspaths;
    }
    public void setModuleBuilds(ModuleBuilds moduleBuilds) {
        this.moduleBuilds = Optional.of(moduleBuilds);
    }
    @TaskAction
    public void analyze() throws URISyntaxException, IOException {
        if (Objects.isNull(request)) {
            throw new IllegalStateException(
                    "Codiqo model was not collected — apply the plugin to the root project (via the codiqo init script) so it can snapshot the build.");
        }

        /** Checked before the build, so a missing login does not surface only after a full analysis. */
        if (StringUtils.isBlank(request.getApiKey()) && hasNoStoredLogin()) {
            throw new GradleException("codiqoSubmitAnalysis needs a credential: run 'gradle codiqoLogin' once on this machine, "
                    + "or set codiqo.apiKey in the codiqo { } block (-Pcodiqo.apiKey=env:CODIQO_API_KEY on CI)");
        }

        ObjectMapper mapper = new ObjectMapper();
        ObjectNode payload = mapper.valueToTree(request);

        /**
         * read here, not in the worker: task state lives in the daemon that ran the build, and by this point every
         * task the analysis is ordered after has finished
         */
        BuildFailures.of(scheduledTasks, unresolvedClasspaths).ifPresent(failure -> {
            getLogger().warn("codiqo: the build failed ({}{}), so the commit cannot be scored in full", failure.getCategory(), failure.getCompilerCrash().map(line -> ", the compiler crashed").orElse(StringUtils.EMPTY));
            payload.put("buildFailureDetail", failure.getDetail());
            payload.put("buildFailureCategory", failure.getCategory().getValue());
            failure.getCompilerCrash().ifPresent(line -> payload.put("compilerCrash", line));
            if (MapUtils.isEmpty(unresolvedClasspaths)) {
                moduleBuilds.flatMap(ModuleBuilds::outcome).ifPresent(builds -> payload.set("moduleBuilds", mapper.valueToTree(builds)));
            }
        });
        byte[] bytes = mapper.writeValueAsBytes(payload);
        List<File> classpath = workerClasspath();
        getLogger().lifecycle("running codiqo analysis in a forked JVM (heap {}, {} classpath entries)",
                request.getAnalysisMaxHeap(), classpath.size());

        getExecOperations().javaexec(spec -> {
            spec.setExecutable(javaExecutable(new File(request.getSettings().get(GradleSettings.JAVA_HOME))));
            spec.setClasspath(getObjectFactory().fileCollection().from(classpath));
            spec.getMainClass().set(CodiqoAnalysisWorkerMain.class.getName());
            spec.setMaxHeapSize(request.getAnalysisMaxHeap());
            spec.setStandardInput(new ByteArrayInputStream(bytes));

            /**
             * the worker's only console is the inherited stdout javaexec forwards into the build output, and the
             * binding it uses (slf4j-simple) is configured entirely by these properties — no logback.xml ships in the
             * plugin jar. INFO keeps the engine's progress visible without Gradle's --info raising every library too.
             */
            spec.systemProperty(SLF4J_SIMPLE_PREFIX + "defaultLogLevel", "info");
            spec.systemProperty(SLF4J_SIMPLE_PREFIX + "showThreadName", "false");
            spec.systemProperty(SLF4J_SIMPLE_PREFIX + "showLogName", "false");
            spec.systemProperty(SLF4J_SIMPLE_PREFIX + "showShortLogName", "true");

            /**
             * The login was checked above in this JVM, where {@code -Dcodiqo.home} may have moved the store; the worker
             * reads it again at submit time and must look in the same place. Without the property it fell back to
             * ~/.codiqo and failed with no credential after the whole analysis had run.
             */
            Optional.ofNullable(System.getProperty(CredentialStore.HOME_PROPERTY)).ifPresent(home -> spec.systemProperty(CredentialStore.HOME_PROPERTY, home));
        });
    }
    /**
     * the jars Gradle already resolved for the plugin itself, reused verbatim as the worker's classpath. The plugin
     * classloader is a URLClassLoader whose URLs point at Gradle's uninstrumented transform variant, so they are safe
     * on a bare {@code java -cp}; resolving the same coordinates again would need repository access and could pick a
     * different version than the daemon is running.
     */
    private static List<File> workerClasspath() throws URISyntaxException {
        ClassLoader loader = CodiqoSubmitAnalysisTask.class.getClassLoader();
        if (loader instanceof URLClassLoader urlLoader) {
            List<File> toReturn = Lists.newArrayList();
            for (URL url : urlLoader.getURLs()) {
                toReturn.add(Paths.get(url.toURI()).toFile());
            }
            return toReturn;
        }
        throw new GradleException(String.format(
                "cannot fork the codiqo analysis: the plugin classloader is %s, not a URLClassLoader, so its classpath cannot be read. "
                        + "Apply the plugin through the codiqo init script rather than the plugins {} block.",
                loader.getClass().getName()));
    }
    private static String javaExecutable(File javaHome) {
        String java = SystemUtils.IS_OS_WINDOWS ? "java.exe" : "java";
        return javaHome.toPath().normalize().resolve("bin").resolve(java).toFile().getAbsolutePath();
    }
    private boolean hasNoStoredLogin() throws IOException {
        return CodiqoCredentials.resolve(null, request.getAuthUrl(), request.getResourceUrl(), false, new GradleLifecycleLog(getLogger())).isEmpty();
    }
}
