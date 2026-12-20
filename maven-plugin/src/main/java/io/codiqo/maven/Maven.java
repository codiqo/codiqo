package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.artifact.resolver.ArtifactNotFoundException;
import org.apache.maven.artifact.resolver.ArtifactResolutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.building.ModelBuildingException;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.apache.maven.plugin.PluginResolutionException;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingRequest;
import org.apache.maven.project.ProjectBuildingResult;
import org.eclipse.aether.DefaultRepositoryCache;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.DefaultSessionData;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.util.repository.SimpleResolutionErrorPolicy;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.submit.outcome.BuildFailureClassifier;
import io.codiqo.util.Jdks;
import kr.motd.maven.os.Detector;
import lombok.experimental.UtilityClass;

@UtilityClass
public class Maven {

    private static final Pattern HELP_URL_PATTERN = Pattern.compile("cwiki\\.apache\\.org/confluence/display/MAVEN/([A-Za-z]+Exception)");

    /**
     * Common exceptions that indicate dependency resolution failure, which is a common cause of fork failure, a plugin
     * or one of its own dependencies that could not be downloaded among them (PluginResolutionException).
     * See: https://cwiki.apache.org/confluence/display/MAVEN/Errors+and+Solutions
     */
    private static final Set<String> DEPENDENCY_RESOLUTION_EXCEPTIONS = Set.of(
            UnresolvableModelException.class.getSimpleName(),
            ArtifactResolutionException.class.getSimpleName(),
            DependencyResolutionException.class.getSimpleName(),
            DependencyResolutionRequiredException.class.getSimpleName(),
            ArtifactNotFoundException.class.getSimpleName(),
            PluginResolutionException.class.getSimpleName());
    private static final EnumSet<ModelProblem.Severity> SEVERE_MODEL_PROBLEM_SEVERITIES = EnumSet.of(ModelProblem.Severity.FATAL, ModelProblem.Severity.ERROR);
    private static final String JAVA_HOME_SETTING = "codiqo.javaHome";
    private static final CharMatcher QUOTES = CharMatcher.anyOf("\"'");
    private static final String ENV_JAVA_HOME_PROPERTY = "env.JAVA_HOME";

    /**
     * The oldest Java the fork builds a commit on: codiqo's Maven extensions and test agent run inside that build and
     * are compiled for it. MavenBuildingRequestTest pins this to the class file version of each of them, so a new
     * release of one cannot leave the check accepting a JDK it no longer loads on.
     */
    @VisibleForTesting
    public static final int FORK_MIN_JAVA = 21;
    public static final String POM_FILE = "pom.xml";

    public static ProjectBuildingRequest buildingRequest(MavenSession session) {
        ProjectBuildingRequest toReturn = new DefaultProjectBuildingRequest(session.getProjectBuildingRequest());
        toReturn.setResolveDependencies(true);
        toReturn.setProcessPlugins(true);
        return toReturn;
    }
    /**
     * The POM a {@code <module>} entry names, as Maven reads the entry: a path relative to the aggregator's directory
     * that names either a directory, whose pom.xml is the module, or the module's POM file itself
     * ({@code <module>tools/pom-java21.xml</module>}). Read only as a directory, a module named by its file was looked
     * up as tools/pom-java21.xml/pom.xml, which never exists, and the module was left out of the analysis without a
     * message. The module's directory is the returned file's parent, never the entry itself.
     * <p>
     * Maven's DefaultProjectBuilder first turns both separators into the platform's, so {@code tools\core} names the
     * directory tools/core on Unix as well, and then normalizes the path (lexically on Unix), so {@code x/../tools}
     * becomes tools and the module's basedir is tools. Without either, a backslash entry named no file and the module
     * was left out, and the host built a module with another basedir than the fork's build, which changes every value
     * its model interpolates from {@code ${project.basedir}}.
     */
    public static File modulePom(File aggregatorDirectory, String module) {
        File toReturn = new File(aggregatorDirectory, FilenameUtils.separatorsToSystem(module));
        if (toReturn.isDirectory()) {
            toReturn = new File(toReturn, POM_FILE);
        }
        return toReturn.toPath().normalize().toFile();
    }
    /**
     * The POM in its directory's real path, the file name kept as written. Only the directory is resolved: Maven takes a
     * module's directory from the path of its POM, never from where a symlinked POM file points, and so does the module
     * walk.
     */
    public static Path inRealDirectory(File pom) throws IOException {
        File absolute = pom.getAbsoluteFile();
        return absolute.getParentFile().toPath().toRealPath().resolve(absolute.getName());
    }
    /**
     * host-side model building under time-machine pinning must not share resolution/model caches with the host
     * session — the host may already have resolved the same snapshot coordinates to their latest deploys.
     * resolution-error caching is disabled on the derived session so on-disk .lastUpdated markers recorded by
     * other resolution contexts (fork builds, earlier analyses) neither block host retries nor get written by them
     */
    public static void isolateRepositorySession(ProjectBuildingRequest request) {
        DefaultRepositorySystemSession derived = new DefaultRepositorySystemSession(request.getRepositorySession());
        derived.setCache(new DefaultRepositoryCache());
        derived.setData(new DefaultSessionData());
        derived.setResolutionErrorPolicy(new SimpleResolutionErrorPolicy(false, false));

        request.setRepositorySession(derived);
    }
    /**
     * A session over the given one with a fresh repository cache, keeping its data. The cache holds the models, artifact
     * descriptors and version answers one build read, which must not reach the next module's build. The data holds the
     * remote checks the session already made and the prefixes it loaded for each remote repository: renewed per module,
     * every module fetched each repository's prefix file and each snapshot's metadata again, and retried each one that
     * had failed, since the isolated session caches no failure.
     */
    public static DefaultRepositorySystemSession withFreshCache(RepositorySystemSession session) {
        DefaultRepositorySystemSession toReturn = new DefaultRepositorySystemSession(session);
        toReturn.setCache(new DefaultRepositoryCache());
        return toReturn;
    }
    /**
     * Makes host-side model building resolve the analyzed reactor's own modules from what the fork build compiled, not
     * from the repository. The reader replaces any workspace reader already on the session rather than chaining onto
     * it: the host session's reader is Maven's ReactorReader for the HOST working tree, whose modules share coordinates
     * with the analyzed clone whenever both sit on the same version, and would hand the analysis the working tree's
     * classes instead of the commit's.
     */
    public static void attachReactor(ProjectBuildingRequest request, WorkspaceReader reactor) {
        DefaultRepositorySystemSession derived = new DefaultRepositorySystemSession(request.getRepositorySession());
        derived.setWorkspaceReader(reactor);

        request.setRepositorySession(derived);
    }
    /**
     * point host-side model building at the private repository the fork just filled. Without this the fork writes its
     * time-machine pins to -Dmaven.repo.local while the host still resolves from ~/.m2, so the host re-resolves the
     * whole graph from remote — as LATEST snapshots wherever the host lacks the time-machine extension — and the
     * ClassGraph scan indexes jars other than the ones the fork compiled and tested against.
     */
    @SuppressWarnings("deprecation")
    public static void pinLocalRepository(RepositorySystem repositorySystem, ProjectBuildingRequest request, File localRepository) {
        DefaultRepositorySystemSession derived = new DefaultRepositorySystemSession(request.getRepositorySession());
        derived.setLocalRepositoryManager(repositorySystem.newLocalRepositoryManager(derived, new LocalRepository(localRepository)));

        request.setRepositorySession(derived);
    }
    /**
     * host-side model building interpolates ${maven.multiModuleProjectDirectory} from the request's system properties,
     * which carry the HOST session root — clone-POM values rooted at the reactor directory would otherwise interpolate
     * into the host tree instead of the analyzed clone the fork actually built
     */
    public static void pinMultiModuleProjectDirectory(ProjectBuildingRequest request, File analyzedRoot) {
        Properties systemProperties = new Properties();
        if (Objects.nonNull(request.getSystemProperties())) {
            systemProperties.putAll(request.getSystemProperties());
        }
        systemProperties.setProperty("maven.multiModuleProjectDirectory", analyzedRoot.getAbsolutePath());

        request.setSystemProperties(systemProperties);
    }
    @SuppressWarnings("deprecation")
    public static Collection<File> resolveWithPluginRepositories(RepositorySystem repositorySystem, RepositorySystemSession session, List<RemoteRepository> projectRepositories,
            List<RemoteRepository> pluginRepositories, Artifact artifact) {
        for (;;) {
            try {
                /**
                 * codiqo extension artifacts (time-machine, coverage-injector, eventspy) are hosted on the repository
                 * the plugin itself was resolved from (a pluginRepository, e.g. central-snapshots), which the analyzed
                 * project's <repositories> typically does not list — so plugin repositories are consulted as fallback
                 */
                Map<String, RemoteRepository> repositories = Maps.newLinkedHashMap();
                for (RemoteRepository repo : ListUtils.union(projectRepositories, pluginRepositories)) {
                    repositories.putIfAbsent(repo.getId(), repo);
                }

                CollectRequest collect = new CollectRequest();
                collect.setRoot(new Dependency(artifact, null));
                collect.setRepositories(List.copyOf(repositories.values()));
                DependencyRequest req = new DependencyRequest(collect, null);
                DependencyResult result = repositorySystem.resolveDependencies(session, req);
                return result
                        .getArtifactResults()
                        .stream()
                        .map(ArtifactResult::getArtifact)
                        .map(Artifact::getFile)
                        .toList();
            } catch (Exception err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }
    /**
     * The JDK the fork builds each commit on, codiqo.javaHome, refused when it is no JDK or older than FORK_MIN_JAVA. A
     * fork on an older JDK does not load codiqo's extensions, and its failure would be scored as the author's broken build.
     * Called before the commit's run (SubmitCommitAnalysisMojo.doExecute), where a refusal halts nothing: it is the
     * machine's to fix, as a JDK the language server cannot start on is. A Java runtime without a compiler is not refused
     * here: a project that compiles through maven-toolchains-plugin builds on one, and one that does not fails its compile
     * with plexus-compiler's "No compiler is provided in this environment", which BuildFailureClassifier reads as the
     * toolchain's failure.
     */
    public static void requireForkJdk(File javaHome) throws IOException {
        Jdks.Jdk jdk = Jdks.probe(JAVA_HOME_SETTING, javaHome);
        if (jdk.getFeature() < FORK_MIN_JAVA) {
            throw new IOException(String.format(Locale.ROOT,
                    "%s is Java %d (%s), but codiqo's Maven extensions and test agent run inside the build started on it and need Java %d or newer: point it at a Java %d+ JDK",
                    JAVA_HOME_SETTING, jdk.getFeature(), jdk.getHome(), FORK_MIN_JAVA, FORK_MIN_JAVA));
        }
    }
    /**
     * Whether the options a fork is started with (codiqo.forkMavenOpts, else MAVEN_OPTS) stop the fork's JDK on their own,
     * without the commit's .mvn/jvm.config, which Maven's launcher puts in front of them. Asked only once a fork's JVM
     * could not start, to tell whose failure that is: options of the machine the older Java of codiqo.javaHome does not
     * know (--sun-misc-unsafe-memory-access) stop every commit and halt the project, while a jvm.config the commit broke
     * is its author's build, and halting on it would hold back the commit that fixes it. The options are split at blanks
     * as Maven's Unix launchers split them; every word of a quoted value, from the one that opens the quote to the one
     * that closes it, is left out, since mvn.cmd keeps a quoted value whole and the launchers disagree on what it holds,
     * so an option inside one never counts as the machine's.
     */
    public static boolean refusesForkOptions(File javaHome, String forkJvmOptions) throws IOException {
        return Jdks.version(JAVA_HOME_SETTING, javaHome, unquoted(forkJvmOptions))
                .filter(ran -> ran.getLeft() != 0)
                .filter(ran -> ran.getRight().lines().anyMatch(BuildFailureClassifier::isJvmNotCreated))
                .isPresent();
    }
    /**
     * Host-side model building activates {@code <jdk>} profiles and interpolates ${java.home} from the request's system
     * properties, as it activates a {@code <property>} profile on any of them (java.vendor) and interpolates any of
     * them (${java.runtime.version}), and the dependencies it resolves build their own POMs from the repository
     * session's: both carry the HOST JVM's. With codiqo.javaHome naming another JDK, the fork compiles and tests the
     * commit on that one, so a profile activated on one Java and not on the other (a dependency added from some release
     * on, a module built only below it) gave the host a model, and so a classpath, other than the one the fork built.
     * codiqo-action runs Maven on Java 25 while each commit builds on the project's own, older JDK, so the two differ
     * by default there, in vendor too. The values are every property that identifies that JDK, as it reports them
     * (Jdks.IDENTITY), which requireForkJdk already accepted before the run; the ones that depend on how a JVM is
     * started (java.class.path, java.io.tmpdir) stay the host's, as the fork's own differ from the probe's anyway; one
     * it does not report is removed, not left as the host's; and ${env.JAVA_HOME} is the home the fork is started with.
     * The session gets a cache of its own: the host's holds the dependency descriptors and imported BOMs it already
     * resolved for the mojo under its own JDK, keyed by artifact alone, and a single-module walk without the time
     * machine reads them from there.
     */
    public static void pinJdk(ProjectBuildingRequest request, File javaHome) throws IOException {
        Map<String, String> pinned = Maps.newHashMap(Jdks.probe(JAVA_HOME_SETTING, javaHome).getIdentity());
        pinned.put(ENV_JAVA_HOME_PROPERTY, javaHome.getAbsolutePath());

        Properties systemProperties = new Properties();
        if (Objects.nonNull(request.getSystemProperties())) {
            systemProperties.putAll(request.getSystemProperties());
        }
        Jdks.IDENTITY.forEach(systemProperties::remove);
        systemProperties.putAll(pinned);
        request.setSystemProperties(systemProperties);

        DefaultRepositorySystemSession derived = new DefaultRepositorySystemSession(request.getRepositorySession());
        Map<String, String> repositorySystemProperties = Maps.newHashMap(derived.getSystemProperties());
        Jdks.IDENTITY.forEach(repositorySystemProperties::remove);
        repositorySystemProperties.putAll(pinned);
        derived.setSystemProperties(repositorySystemProperties);
        derived.setCache(new DefaultRepositoryCache());
        request.setRepositorySession(derived);
    }
    public static Optional<String> severeProblem(Stream<ModelProblem> problems) {
        return problems
                .filter(p -> SEVERE_MODEL_PROBLEM_SEVERITIES.contains(p.getSeverity()))
                .sorted(Comparator.comparing((ModelProblem p) -> p.getSeverity().ordinal()).thenComparingInt(ModelProblem::getLineNumber))
                .findFirst()
                .map(Maven::formatProblem);
    }
    public static String formatProblem(ModelProblem p) {
        String src = StringUtils.defaultIfBlank(p.getSource(), "unknown");
        String modelId = StringUtils.defaultIfBlank(p.getModelId(), "?");
        int line = p.getLineNumber();
        int col = p.getColumnNumber();
        return String.format("broken POM at %s%s%s [modelId=%s, severity=%s]: %s",
                src,
                line > 0 ? ":" + line : StringUtils.EMPTY,
                col > 0 ? ":" + col : StringUtils.EMPTY,
                modelId,
                p.getSeverity(),
                p.getMessage());
    }
    public static Properties detectOsProperties() {
        return new SilentDetector().capture();
    }
    /**
     * DEPENDENCY_RESOLUTION_FAILURE when the fork failed because something it needed could not be downloaded, either by
     * Maven (its help links name the exception) or by a plugin while it ran (failureText, the build's failure output,
     * read by the rules Gradle's failures are read by): the environment's failure, never the author's.
     */
    public static AnalysisExcludeCategory classifyForkFailure(List<String> capturedHelpLines, String failureText) {
        for (String line : capturedHelpLines) {
            Matcher m = HELP_URL_PATTERN.matcher(line);
            if (m.find() && DEPENDENCY_RESOLUTION_EXCEPTIONS.contains(m.group(1))) {
                return AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE;
            }
        }
        return BuildFailureClassifier.category(failureText);
    }
    /**
     * the multi-POM build reports its problems through getResults(), but the single-POM
     * ProjectBuilder.build(File, request) leaves results null and wraps the ModelBuildingException as the cause
     */
    public static Stream<ModelProblem> modelProblems(ProjectBuildingException pbe) {
        if (Objects.nonNull(pbe.getResults())) {
            return pbe.getResults().stream().flatMap(r -> r.getProblems().stream());
        }
        if (pbe.getCause() instanceof ModelBuildingException mbe) {
            return mbe.getProblems().stream();
        }
        return Stream.empty();
    }
    public static List<String> unresolvedDependencyCoords(ProjectBuildingException pbe) {
        if (CollectionUtils.isEmpty(pbe.getResults())) {
            return Collections.emptyList();
        }
        return pbe.getResults().stream()
                .map(ProjectBuildingResult::getDependencyResolutionResult)
                .filter(Objects::nonNull)
                .flatMap(r -> r.getUnresolvedDependencies().stream())
                .map(d -> d.getArtifact().toString())
                .distinct()
                .collect(Collectors.toList());
    }

    /** the words of options split at blanks, without the words of any quoted value, as refusesForkOptions reads them */
    private static List<String> unquoted(String options) {
        List<String> toReturn = Lists.newArrayList();
        Optional<Character> open = Optional.empty();
        for (String word : Splitter.on(CharMatcher.whitespace()).omitEmptyStrings().split(StringUtils.defaultString(options))) {
            if (open.isPresent()) {
                if (CharMatcher.is(open.get()).countIn(word) % 2 == 1) {
                    open = Optional.empty();
                }
            } else if (QUOTES.matchesAnyOf(word)) {
                char quote = word.charAt(QUOTES.indexIn(word));
                if (CharMatcher.is(quote).countIn(word) % 2 == 1) {
                    open = Optional.of(quote);
                }
            } else {
                toReturn.add(word);
            }
        }
        return toReturn;
    }
    private static final class SilentDetector extends Detector {
        private Properties capture() {
            Properties toReturn = new Properties();
            detect(toReturn, Collections.emptyList());
            return toReturn;
        }
        @Override
        protected void log(String message) {}
        @Override
        protected void logProperty(String name, String value) {}
    }
}
