package io.codiqo.maven;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingRequest;
import org.apache.maven.project.ProjectBuildingResult;
import org.eclipse.aether.RepositorySystem;

import com.google.common.base.Joiner;
import com.google.common.collect.Lists;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.submit.outcome.BuildVerdict;
import lombok.RequiredArgsConstructor;

/**
 * The host's own models of the commit's reactor, built in this JVM next to the {@link MavenFork}: the pre-flight of the
 * root model before the fork and, once the compile run passed, the root model and the walk over every module, which the
 * language server imports and the analysis reads.
 */
@RequiredArgsConstructor
public final class MavenReactorWalk {
    private final ProjectBuilder projectBuilder;
    private final RepositorySystem repositorySystem;
    private final MavenSession mavenSession;
    private final Log log;

    /**
     * The root model before the fork, at the offset the compile run starts at (empty when the time machine is off). It
     * runs before any fork pinned a snapshot, so it resolves through an isolated session of the host's own repository.
     */
    public Optional<BuildVerdict.Failed> preFlight(RunArgs args, Optional<Duration> offset) throws Exception {
        File rootPom = new File(args.getGit().getWorkTree(), "pom.xml");

        ProjectBuildingRequest request = Maven.buildingRequest(mavenSession);
        Properties systemProperties = new Properties();
        if (Objects.nonNull(request.getSystemProperties())) {
            systemProperties.putAll(request.getSystemProperties());
        }
        systemProperties.putAll(Maven.detectOsProperties());
        request.setSystemProperties(systemProperties);
        Maven.pinMultiModuleProjectDirectory(request, args.getGit().getWorkTree());
        if (Objects.nonNull(args.getJavaHome())) {
            Maven.pinJdk(request, args.getJavaHome());
        }

        if (StringUtils.isNotBlank(args.getCommitId())) {
            request.setResolveDependencies(false);
        }
        if (offset.isPresent()) {
            Maven.isolateRepositorySession(request);
        }

        try {
            TimeMachineSupport.withHostPinning(args, offset, log, () -> projectBuilder.build(rootPom, request));
            return Optional.empty();
        } catch (ProjectBuildingException pbe) {
            return Optional.of(classifyProjectBuildingException(pbe));
        }
    }
    /**
     * the root model after a compile run that passed, built at the offset that compiled with the request the module walk
     * then builds on
     */
    public MavenProject rootModel(RunArgs args, Optional<Duration> offset, ProjectBuildingRequest request) throws Exception {
        File rootPom = new File(args.getGit().getWorkTree(), "pom.xml");
        return TimeMachineSupport.withHostPinning(args, offset, log, () -> projectBuilder.build(rootPom, request)).getProject();
    }
    /**
     * Every module's model, at the offset that compiled and from the private local repository the compile run pinned its
     * snapshots in, so the models the language server imports and the analysis reads name the versions the build used.
     */
    public Optional<BuildVerdict.Failed> buildAndCollectModules(
            MavenProject parent,
            File baseDir,
            ProjectBuildingRequest buildingRequest,
            RunArgs args,
            Optional<Duration> offset,
            Optional<File> localRepository,
            Collection<MavenProject> collected) throws Exception {
        ReactorWorkspaceReader reactor = ReactorWorkspaceReader.fromPoms(parent.getFile(), log::warn);

        ProjectBuildingRequest reactorRequest = new DefaultProjectBuildingRequest(buildingRequest);
        reactorRequest.setResolveDependencies(false);
        Maven.isolateRepositorySession(reactorRequest);
        localRepository.ifPresent(repository -> Maven.pinLocalRepository(repositorySystem, reactorRequest, repository));
        Maven.attachReactor(reactorRequest, reactor);
        reactor.add(parent);
        readReactor(parent, baseDir, reactorRequest, args, offset, reactor, visitedFrom(parent.getFile()));

        /**
         * One isolated session for the whole walk, each module building on a fresh cache of its own (below). The
         * session's data records the remote checks the session made (a repository's prefix file, a snapshot's
         * metadata, the verification of an artifact cached from a repository the module does not name) and holds the
         * dependency collector's thread pool. Isolated per module, every module made those checks again, and retried
         * every one that had failed, since the isolated session caches no failure: on spring-ai's 184 modules the host
         * loaded a prefix file 394 times between the test run and the language server, which took 5.5 to 6.7 minutes
         * instead of 33 to 47 seconds, and left 183 collector pools (915 threads) behind; on a GitHub runner it fetched
         * 125 snapshot metadata files 1,672 times, each answered "429 Too Many Requests" by Central's snapshot
         * repository. Shared, each check is made once per walk, as the fork's own build makes it. The walk works on a
         * copy of the caller's request, so the caller's session is left as it was.
         */
        ProjectBuildingRequest walkRequest = new DefaultProjectBuildingRequest(buildingRequest);
        Maven.isolateRepositorySession(walkRequest);
        localRepository.ifPresent(repository -> Maven.pinLocalRepository(repositorySystem, walkRequest, repository));
        Maven.attachReactor(walkRequest, reactor);

        List<MavenProject> leaves = Lists.newArrayList();
        Optional<BuildVerdict.Failed> toReturn = buildAndCollectModules(parent, baseDir, walkRequest, args, offset, reactor, visitedFrom(parent.getFile()), leaves);
        if (toReturn.isEmpty()) {
            collectLeaves(leaves, collected);
        }
        return toReturn;
    }
    /**
     * Walks each module POM once. The host builds these models with the host session's profiles and properties, and the
     * fork's build with its own, so a profile the fork left inactive can be active here. A {@code <module>} entry in such
     * a profile can name a POM already walked (a POM file that lists itself, as pom-shade.xml copies of an aggregator
     * do), which the fork's Maven never had to reject as an aggregation cycle, and following it would recurse until the
     * stack overflowed.
     */
    private Optional<BuildVerdict.Failed> buildAndCollectModules(
            MavenProject parent,
            File baseDir,
            ProjectBuildingRequest walkRequest,
            RunArgs args,
            Optional<Duration> offset,
            ReactorWorkspaceReader reactor,
            Set<Path> walked,
            Collection<MavenProject> leaves) throws Exception {
        if (CollectionUtils.isEmpty(parent.getModules())) {
            leaves.add(parent);
            return Optional.empty();
        }
        for (String moduleName : parent.getModules()) {
            File modulePom = Maven.modulePom(baseDir, moduleName);
            if (modulePom.isFile() && walked.contains(Maven.inRealDirectory(modulePom))) {
                log.warn(String.format("module %s, listed again by %s, was already walked and is walked once", modulePom, parent.getFile()));
            } else if (modulePom.isFile()) {
                walked.add(Maven.inRealDirectory(modulePom));
                ProjectBuildingResult moduleResult;
                try {
                    moduleResult = TimeMachineSupport.withHostPinning(args, offset, log, () -> buildModule(modulePom, walkRequest));
                } catch (ProjectBuildingException pbe) {
                    return Optional.of(classifyProjectBuildingException(pbe));
                }

                MavenProject moduleProject = moduleResult.getProject();
                if (CollectionUtils.isEmpty(moduleProject.getModules())) {
                    leaves.add(moduleProject);
                } else {
                    Optional<BuildVerdict.Failed> nested = buildAndCollectModules(
                            moduleProject,
                            modulePom.getParentFile(),
                            walkRequest,
                            args,
                            offset,
                            reactor,
                            walked,
                            leaves);
                    if (nested.isPresent()) {
                        return nested;
                    }
                }
            }
        }
        return Optional.empty();
    }
    /**
     * Collects the leaves the module walk built, leaving out each one named by its POM file that shares its directory
     * with another leaf: the directory's own pom.xml or another variant ({@code <module>tools/pom-java21.xml</module>}
     * beside {@code <module>tools</module>}). Codiqo tells the collected modules apart by their directories:
     * codiqo.excludeProjects drops every file below an excluded module's directory, and a file no module declares belongs
     * to the deepest module directory holding it, so two leaves in one directory would claim each other's files. An
     * aggregator is never collected and owns no files, so a leaf beside the aggregator that lists it
     * ({@code <module>pom-service.xml</module>}) is analysed, and an aggregator variant's own modules are walked. Only
     * leaves of a code packaging count, the ones scanProjects keeps: a pom or bom leaf owns no files either.
     * <p>
     * The decision is made once the walk has built every module, from the walk's own models, so it depends neither on the
     * order of the entries nor on which modules the reactor pre-read could build. Directories are compared as real paths,
     * so a symlinked directory or another case spelling of one is the same directory, as PathContainment sees it when it
     * assigns files to modules. A module named by its directory is never left out.
     */
    private void collectLeaves(List<MavenProject> leaves, Collection<MavenProject> collected) throws IOException {
        SetMultimap<Path, Path> codeByDirectory = MultimapBuilder.hashKeys().hashSetValues().build();
        for (MavenProject leaf : leaves) {
            if (MavenProjects.isCode(leaf)) {
                Path pom = Maven.inRealDirectory(leaf.getFile());
                codeByDirectory.put(pom.getParent(), pom);
            }
        }

        for (MavenProject leaf : leaves) {
            Path pom = Maven.inRealDirectory(leaf.getFile());
            boolean namedByFile = BooleanUtils.negate(Maven.POM_FILE.equals(leaf.getFile().getName()));
            if (BooleanUtils.and(new boolean[] { namedByFile, MavenProjects.isCode(leaf), codeByDirectory.get(pom.getParent()).stream().anyMatch(not(pom::equals)) })) {
                log.warn(String.format("module %s shares its directory with another module the analysis collects and is left out of it: codiqo tells modules apart by their directories", leaf.getFile()));
            } else {
                collected.add(leaf);
            }
        }
    }
    /**
     * One module's build, on a fresh cache over the walk's session: resolveDependencies=true on an earlier module reads
     * REMOTE sibling POMs (latest snapshot deploys) whose lineage shares GAVs with the local checkout — those raw models
     * would enter a shared model cache and a later module's parent/import chain then assembles against the anachronistic
     * remote lineage, dropping managed versions ('dependencies.dependency.version is missing' broken-POM failures). An
     * unpinned retry after a pinned attempt failed builds on a fresh cache too, so it reads none of the pinned attempt's
     * models. The module's session is derived from the walk's session itself, never from the previous module's, so the
     * sessions do not chain.
     *
     * <p>A built module's cache still stays reachable for as long as the walk's session data: Resolver 2.0's remote
     * repository filter manager keeps, in the session data, the filters of every session asking for one (keyed by the
     * session's identity), each holding its session, and with it the cache it had when Maven copied it. On spring-ai,
     * 187 caches were live when the language server started, whether or not the module's own session let go of its
     * cache. Renewing the session data per module would release them, at the cost this walk shares the data to avoid.
     */
    private ProjectBuildingResult buildModule(File modulePom, ProjectBuildingRequest walkRequest) throws ProjectBuildingException {
        return projectBuilder.build(modulePom, new DefaultProjectBuildingRequest(walkRequest).setRepositorySession(Maven.withFreshCache(walkRequest.getRepositorySession())));
    }
    /**
     * Registers the effective model of every module, so the jar lookups of the real per-module builds know each sibling's
     * interpolated output directories before that sibling is built. The walk is the one {@link #buildAndCollectModules}
     * makes, so both see the same modules, and the reader is already attached: a reactor POM in a parent or imported-BOM
     * chain resolves from the clone, never from a remote snapshot. Dependencies are not resolved here.
     *
     * <p>
     * A module whose model cannot be built here is reported and left unregistered, together with its sub-modules: they
     * resolve from the repository as they did before the reader existed. The real per-module build still decides whether
     * the commit can be analyzed, so this pass can never fail an analysis that would otherwise succeed.
     *
     * <p>
     * A module named by its POM file is registered as soon as it is read, so a reactor BOM or parent named that way
     * resolves from the clone for the modules read after it, but only for coordinates no effective module registered
     * yet: such a file is often a variant of the directory's own module (one per JDK profile) with the same coordinates,
     * and the host can activate a profile the fork's build did not. Registered like any module, the variant would replace
     * the module the fork built, and its siblings would resolve that module from the variant's output directory, which
     * the fork never wrote. A module named by its directory and read later still replaces it, as add() always does.
     */
    private void readReactor(MavenProject parent, File baseDir, ProjectBuildingRequest request, RunArgs args, Optional<Duration> offset, ReactorWorkspaceReader reactor, Set<Path> read) throws Exception {
        for (String moduleName : parent.getModules()) {
            File modulePom = Maven.modulePom(baseDir, moduleName);
            /**
             * Each module POM is read once, for the reason the module walk walks each once: a profile active on the host
             * and not in the fork can list a POM already read, the listing POM itself included.
             */
            if (modulePom.isFile() && read.add(Maven.inRealDirectory(modulePom))) {
                try {
                    MavenProject module = TimeMachineSupport.withHostPinning(args, offset, log, () -> projectBuilder.build(modulePom, request)).getProject();
                    if (Maven.POM_FILE.equals(modulePom.getName())) {
                        reactor.add(module);
                    } else {
                        reactor.addIfAbsent(module);
                    }
                    readReactor(module, modulePom.getParentFile(), request, args, offset, reactor, read);
                } catch (ProjectBuildingException err) {
                    log.warn(String.format("reactor module %s not readable, it resolves from the repository: %s", modulePom, err.getMessage()));
                }
            }
        }
    }
    private static BuildVerdict.Failed classifyProjectBuildingException(ProjectBuildingException pbe) throws MojoExecutionException {
        List<String> unresolved = Maven.unresolvedDependencyCoords(pbe);
        if (CollectionUtils.isNotEmpty(unresolved)) {
            return BuildVerdict.Failed.builder()
                    .reason("host model building: unresolved dependencies: " + Joiner.on(", ").join(unresolved))
                    .category(AnalysisExcludeCategory.DEPENDENCY_RESOLUTION_FAILURE)
                    .build();
        }

        Optional<String> structural = Maven.severeProblem(Maven.modelProblems(pbe));
        if (structural.isPresent()) {
            return BuildVerdict.Failed.builder()
                    .reason("host model building: " + structural.get())
                    .category(AnalysisExcludeCategory.BUILD_FAILURE)
                    .build();
        }

        throw new MojoExecutionException("project build failed: " + Objects.toString(pbe.getMessage(), pbe.getClass().getSimpleName()), pbe);
    }
    /**
     * The visit-once set of a walk over the reactor, holding its root. The root is added on its own:
     * Sets.newHashSet(path) would take Guava's Iterable overload, since a Path iterates over its name elements, and fill
     * the set with those instead of the root, so an entry naming the root POM (../pom.xml from a module) would build and
     * walk the whole reactor again.
     */
    private static Set<Path> visitedFrom(File rootPom) throws IOException {
        Set<Path> toReturn = Sets.newHashSet();
        toReturn.add(Maven.inRealDirectory(rootPom));
        return toReturn;
    }
}
