package io.codiqo.maven;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.LocalRepositoryManager;

import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;

import io.codiqo.api.ModuleSet;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.core.ClassGraphWrapper;
import lombok.experimental.UtilityClass;

/** What both analysing goals read of the reactor Maven built for them: its modules' class graph and their source JARs. */
@UtilityClass
public class MavenProjects {
    private static final Set<String> NON_CODE_PACKAGINGS = Set.of("pom", "bom");
    private static final String JAR_EXTENSION = "jar";
    private static final String SOURCES_CLASSIFIER = "sources";
    private static final String JACOCO_EXEC_FILE = "jacoco.exec";

    public ModuleSet scan(Log log, RunArgs args, Collection<MavenProject> projects) {
        Set<URI> jars = Sets.newLinkedHashSet();
        List<ProjectSpec> modules = Lists.newArrayList();
        List<File> excludedDirectories = Lists.newArrayList();
        projects.stream()
                .filter(reactor -> BooleanUtils.negate(NON_CODE_PACKAGINGS.contains(reactor.getPackaging())))
                .filter(reactor -> {
                    if (isExcluded(log, args, reactor.getGroupId(), reactor.getArtifactId())) {
                        excludedDirectories.add(reactor.getBasedir());
                        return false;
                    }
                    return true;
                })
                .filter(reactor -> CollectionUtils.isEmpty(reactor.getModules())).filter(reactor -> {
                    for (;;) {
                        try {
                            return BooleanUtils.or(new boolean[] {
                                    CollectionUtils.isNotEmpty(reactor.getCompileClasspathElements()),
                                    CollectionUtils.isNotEmpty(reactor.getTestClasspathElements()),
                            });
                        } catch (Exception err) {
                            ExceptionUtils.wrapAndThrow(err);
                        }
                    }
                }).forEach(prj -> {
                    MavenProjectWrapper toReturn = new MavenProjectWrapper();
                    toReturn.setId(prj.getId());
                    toReturn.setCode(prj.getGroupId() + ":" + prj.getArtifactId());
                    toReturn.setGroupId(prj.getGroupId());
                    toReturn.setArtifactId(prj.getArtifactId());
                    toReturn.setName(prj.getName());
                    toReturn.setPackaging(prj.getPackaging());
                    toReturn.setDescription(prj.getDescription());
                    toReturn.setVersion(prj.getVersion());
                    toReturn.setBaseDirectory(prj.getBasedir());
                    toReturn.setOutputDirectory(new File(prj.getBuild().getOutputDirectory()));
                    for (Entry<Object, Object> entry : prj.getProperties().entrySet()) {
                        toReturn.getProperties().put(entry.getKey().toString(), entry.getValue().toString());
                    }
                    if (Objects.nonNull(prj.getParent())) {
                        toReturn.setParent(Optional.of(prj.getParent().getId()));
                    }
                    File jacocoDestFile = new File(prj.getBuild().getDirectory(), JACOCO_EXEC_FILE);
                    if (jacocoDestFile.exists()) {
                        toReturn.setCoverage(Optional.of(jacocoDestFile));
                    }

                    toReturn.getTestReportDirectories().addAll(TestReportDirectories.resolve(prj));
                    try {
                        prj.getCompileSourceRoots().forEach(root -> {
                            File file = new File(root);
                            toReturn.getDeclaredSourceRoots().add(file);
                            if (file.exists()) {
                                toReturn.getCompileSourceRoots().add(file);
                            }
                        });
                        prj.getCompileClasspathElements().forEach(element -> {
                            File file = new File(element);
                            if (file.exists()) {
                                toReturn.getCompileClasspathElements().add(file);
                                jars.add(file.toURI());
                            }
                        });
                    } catch (DependencyResolutionRequiredException err) {
                        ExceptionUtils.wrapAndThrow(err);
                    }
                    try {
                        prj.getTestCompileSourceRoots().forEach(root -> {
                            File file = new File(root);
                            toReturn.getDeclaredTestSourceRoots().add(file);
                            if (file.exists()) {
                                toReturn.getTestCompileSourceRoots().add(file);
                            }
                        });
                        prj.getTestClasspathElements().forEach(element -> {
                            File file = new File(element);
                            if (file.exists()) {
                                toReturn.getTestClasspathElements().add(file);
                                jars.add(file.toURI());
                            }
                        });
                    } catch (DependencyResolutionRequiredException err) {
                        ExceptionUtils.wrapAndThrow(err);
                    }
                    prj.getArtifacts().forEach(artifact -> {
                        File file = artifact.getFile();
                        if (Objects.nonNull(file) && file.exists()) {
                            toReturn.getArtifacts().forcePut(artifact, file);
                        }
                    });
                    modules.add(toReturn);
                });

        StopWatch stopWatch = StopWatch.createStarted();
        ClassGraphWrapper graphSpec = ClassGraphWrapper.scan(jars);
        modules.forEach(spec -> {
            if (spec instanceof MavenProjectWrapper wrapper) {
                wrapper.setScan(graphSpec);
            }
        });

        stopWatch.stop();
        log.info(String.format(Locale.ROOT, "configured maven projects in %s, classgraph classes: %d", stopWatch, graphSpec.classCount()));
        return new ModuleSet(modules, excludedDirectories, graphSpec);
    }
    /**
     * The directories of the modules {@code codiqo.excludeProjects} names among those the fork's compile run reported,
     * for the source-only index of a commit whose build failed. Only the modules the full analysis collects are matched,
     * since it is their directories {@link #scan} leaves out: the report also lists aggregators and BOMs, and a pattern
     * naming one would leave out every module below it; and a module named by a POM file of its own that shares its
     * directory with another ({@link #sharesItsDirectory}) would leave out the other module's code. Either would happen
     * on a failed build only. The POMs' directories are compared by their real paths, as the reactor walk compares
     * them, so a module reached through a symbolic link shares the directory it links to.
     */
    public List<File> excludedDirectories(Log log, RunArgs args, List<ReactorBuild.Module> modules) throws IOException {
        List<ReactorBuild.Module> code = modules.stream().filter(module -> BooleanUtils.negate(NON_CODE_PACKAGINGS.contains(module.getPackaging()))).toList();
        Map<ReactorBuild.Module, Path> poms = Maps.newHashMap();
        SetMultimap<Path, Path> codePomsByDirectory = MultimapBuilder.hashKeys().hashSetValues().build();
        for (ReactorBuild.Module module : code) {
            if (Objects.nonNull(module.getPom())) {
                Path pom = Maven.inRealDirectory(new File(module.getPom()));
                poms.put(module, pom);
                codePomsByDirectory.put(pom.getParent(), pom);
            }
        }

        /**
         * The report is written by the injected event spy, which is resolved apart from this plugin, so on a snapshot the
         * two can come from different builds (one resolved while a publish was half-way through), and an older event spy
         * writes no POM file. Such a module is matched without the shared-directory rule, which only a variant POM beside
         * another module needs, rather than leaving every module in or failing the commit's source-only index.
         */
        if (poms.size() < code.size()) {
            log.warn("the compile report names no POM file for some modules, written by an event spy of another codiqo build: they are matched without telling a module that shares its directory apart");
        }

        List<File> toReturn = Lists.newArrayList();
        for (ReactorBuild.Module module : code) {
            Path pom = poms.get(module);
            if (Objects.isNull(pom) || BooleanUtils.negate(sharesItsDirectory(pom, codePomsByDirectory))) {
                Iterator<String> coordinates = Splitter.on(':').split(module.getId()).iterator();
                if (isExcluded(log, args, coordinates.next(), coordinates.next())) {
                    toReturn.add(new File(module.getBasedir()));
                }
            }
        }
        return toReturn;
    }
    /**
     * Whether a code module is left out of the analysis because it is named by a POM file of its own
     * ({@code tools/pom-java21.xml}) and shares its directory with another code module: codiqo tells modules apart by
     * their directories, so both would own the same files. The reactor walk applies it to the modules it collects and a
     * failed build to the modules its compile report lists, so the failed build's source-only index leaves out a
     * directory exactly when the full analysis does.
     */
    public boolean sharesItsDirectory(Path pom, SetMultimap<Path, Path> codePomsByDirectory) {
        return BooleanUtils.and(new boolean[] {
                BooleanUtils.negate(Maven.POM_FILE.equals(pom.getFileName().toString())),
                codePomsByDirectory.get(pom.getParent()).stream().anyMatch(not(pom::equals)) });
    }
    /**
     * Deletes the source jars of the excluded groups and tells whether there were any. The caller then drops the shared
     * index with {@link #invalidateSharedIndex}, unless a language server is already running on it.
     */
    @SuppressWarnings("deprecation")
    public boolean purgeNonJavaSourceJars(Log log, MavenSession mavenSession, File localRepository, String jdtSourceExclusions, Collection<MavenProject> projects) {
        AtomicInteger purged = new AtomicInteger();
        List<String> exclusions = Splitter.on(',').trimResults().omitEmptyStrings().splitToList(StringUtils.defaultString(jdtSourceExclusions));
        if (CollectionUtils.isNotEmpty(exclusions)) {
            LocalRepositoryManager localRepoManager = mavenSession.getRepositorySession().getLocalRepositoryManager();

            for (MavenProject prj : projects) {
                prj.getArtifacts().forEach(artifact -> {
                    boolean matches = exclusions.stream().anyMatch(prefix -> artifact.getGroupId().startsWith(prefix));
                    if (matches) {
                        for (;;) {
                            try {
                                DefaultArtifact sources = new DefaultArtifact(
                                        artifact.getGroupId(),
                                        artifact.getArtifactId(),
                                        SOURCES_CLASSIFIER,
                                        JAR_EXTENSION,
                                        artifact.getVersion());
                                File sourceJar = new File(localRepository, localRepoManager.getPathForLocalArtifact(sources));
                                if (sourceJar.exists()) {
                                    log.info("purging source JAR: " + sourceJar.getAbsolutePath());
                                    if (sourceJar.delete()) {
                                        purged.incrementAndGet();
                                    } else {
                                        log.warn("could not delete source JAR " + sourceJar.getAbsolutePath()
                                                + " — the language server may hang resolving it");
                                    }
                                }
                                return;
                            } catch (Exception err) {
                                ExceptionUtils.wrapAndThrow(err);
                            }
                        }
                    }
                });
            }

            if (purged.get() > 0) {
                log.info("purged " + purged.get() + " non-Java source JARs from local repository");
            }
        }
        return purged.get() > 0;
    }
    /**
     * Only for a run whose language server has not started: a running one searches this index, and with it gone it finds
     * no library class by its simple name any more, so it told the reviewers that classes on the classpath do not exist.
     */
    public void invalidateSharedIndex(Log log, RunArgs args) throws IOException {
        File sharedIndex = RunArgs.JDT_SHARED_INDEX.resolve(args.effectiveJdtlsVersion()).toFile();
        if (sharedIndex.exists()) {
            FileUtils.deleteDirectory(sharedIndex);
            log.info("invalidated JDT shared index cache: " + sharedIndex.getAbsolutePath());
        }
    }
    public boolean isCode(MavenProject project) {
        return BooleanUtils.negate(NON_CODE_PACKAGINGS.contains(project.getPackaging()));
    }
    private boolean isExcluded(Log log, RunArgs args, String groupId, String artifactId) {
        boolean toReturn = args.isExcludedProject(groupId, artifactId);
        if (toReturn) {
            log.info("excluding module " + groupId + ":" + artifactId + " (codiqo.excludeProjects)");
        }
        return toReturn;
    }
}
