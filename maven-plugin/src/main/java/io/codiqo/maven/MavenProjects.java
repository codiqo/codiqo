package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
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
import com.google.common.collect.Sets;

import io.codiqo.api.ClassGraphSpec;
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
                    if (args.isExcludedProject(reactor.getGroupId(), reactor.getArtifactId())) {
                        log.info("excluding module " + reactor.getGroupId() + ":" + reactor.getArtifactId() + " (codiqo.excludeProjects)");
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
        ClassGraphSpec graphSpec = ClassGraphWrapper.scan(jars);
        modules.forEach(spec -> {
            if (spec instanceof MavenProjectWrapper wrapper) {
                wrapper.setScan(graphSpec);
            }
        });

        stopWatch.stop();
        log.info(String.format(Locale.ROOT, "configured maven projects in %s, classgraph classes: %d", stopWatch, graphSpec.getAllClasses().size()));
        return new ModuleSet(modules, excludedDirectories, graphSpec);
    }
    @SuppressWarnings("deprecation")
    public void purgeNonJavaSourceJars(Log log, MavenSession mavenSession, String jdtSourceExclusions, RunArgs args, Collection<MavenProject> projects) throws IOException {
        List<String> exclusions = Splitter.on(',').trimResults().omitEmptyStrings().splitToList(StringUtils.defaultString(jdtSourceExclusions));
        if (CollectionUtils.isNotEmpty(exclusions)) {
            LocalRepositoryManager localRepoManager = mavenSession.getRepositorySession().getLocalRepositoryManager();
            AtomicInteger purged = new AtomicInteger();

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
                                File sourceJar = new File(
                                        localRepoManager.getRepository().getBasedir(),
                                        localRepoManager.getPathForLocalArtifact(sources));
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

                File sharedIndex = RunArgs.JDT_SHARED_INDEX.resolve(args.effectiveJdtlsVersion()).toFile();
                if (sharedIndex.exists()) {
                    FileUtils.deleteDirectory(sharedIndex);
                    log.info("invalidated JDT shared index cache: " + sharedIndex.getAbsolutePath());
                }
            }
        }
    }
    public boolean isCode(MavenProject project) {
        return BooleanUtils.negate(NON_CODE_PACKAGINGS.contains(project.getPackaging()));
    }
}
