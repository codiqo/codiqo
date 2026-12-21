package io.codiqo.maven.populator;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.apache.maven.plugin.logging.Log;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;

import io.codiqo.api.MavenProjectSpec;
import io.codiqo.client.model.DependencyModel;
import io.codiqo.client.model.MavenDependencyModel;
import io.codiqo.client.model.MavenModuleModel;
import io.codiqo.client.model.ModuleDependencyUsageModel;
import io.codiqo.client.model.ModuleModel;
import io.codiqo.client.model.SnapshotMetadataModel;
import io.codiqo.maven.MavenProjectWrapper;
import io.codiqo.maven.timemachine.SnapshotMetadataStore;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.SubmissionPopulator;
import io.codiqo.util.RepositoryUrls;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class ProjectModelPopulator implements SubmissionPopulator {
    /** the module's own artifact, then the dependency it declares */
    private static final int DIRECT_TRAIL_LENGTH = 2;

    private final Log log;
    /**
     * Where the time-machine extension recorded which snapshot timestamp each dependency of the commit's build resolved
     * to, attached to the submitted dependencies; empty when the build pinned no snapshot.
     */
    private final Optional<File> snapshotMetadataDirectory;

    @Override
    public void accept(SubmissionContext ctx) {
        if (StringUtils.isNotEmpty(ctx.getArgs().getDefaultBranch())) {
            ctx.getProjectModel().setDefaultBranch(ctx.getArgs().getDefaultBranch());
        }
        populateRepositoryUrls(ctx);
        populateDependencies(ctx, snapshotMetadataDirectory.map(ProjectModelPopulator::loadSnapshotMetadata).orElseGet(Maps::newHashMap));
        populateModules(ctx);
        ctx.getSubmissionModel().setProject(ctx.getProjectModel());
    }
    private void populateRepositoryUrls(SubmissionContext ctx) {
        ctx.getArgs().getRemoteUrls().forEach(url -> {
            try {
                URI repositoryUri = RepositoryUrls.toUri(url);
                ctx.getProjectModel().getRepositoryUrls().add(repositoryUri);
            } catch (URISyntaxException err) {
                log.error("failed to parse repository URL: " + RepositoryUrls.withoutCredentials(url) + " (" + err.getReason() + ")");
            }
        });
    }
    private static void populateDependencies(SubmissionContext ctx, Map<Triple<String, String, String>, SnapshotMetadataModel> snapshotMetadataByCoordinate) {
        ctx.getModules().getProjects().stream()
                .filter(spec -> spec instanceof MavenProjectWrapper)
                .map(spec -> (MavenProjectWrapper) spec)
                .forEach(mavenSpec -> {
                    try {
                        for (org.apache.maven.artifact.Artifact artifact : mavenSpec.getArtifacts().keySet()) {
                            MavenDependencyModel mavenDependencyModel = new MavenDependencyModel();
                            mavenDependencyModel.setGroupId(artifact.getGroupId());
                            mavenDependencyModel.setArtifactId(artifact.getArtifactId());
                            mavenDependencyModel.setClassifier(artifact.getClassifier());
                            mavenDependencyModel.setType(artifact.getType());

                            DependencyModel dependencyModel = new DependencyModel();
                            dependencyModel.setMavenInfo(mavenDependencyModel);
                            dependencyModel.setName(artifact.getId());
                            // base version keeps the coordinate stable (1.0-SNAPSHOT); the resolved
                            // timestamped build belongs to snapshotMetadata.resolvedVersion instead
                            dependencyModel.setVersion(artifact.getBaseVersion());
                            dependencyModel.setOptional(artifact.isOptional());
                            dependencyModel.setSnapshot(artifact.isSnapshot());
                            dependencyModel.setRelease(artifact.isRelease());

                            SnapshotMetadataModel snapshotMetadata = snapshotMetadataByCoordinate.get(coordinate(artifact));
                            if (Objects.nonNull(snapshotMetadata)) {
                                dependencyModel.setSnapshotMetadata(snapshotMetadata);
                            }

                            if (StringUtils.isNotEmpty(artifact.getDownloadUrl())) {
                                dependencyModel.setHomepage(new URI(RepositoryUrls.withoutCredentials(artifact.getDownloadUrl())));
                            }
                            if (Objects.nonNull(artifact.getRepository())) {
                                if (StringUtils.isNotEmpty(artifact.getRepository().getUrl())) {
                                    dependencyModel.setRepositoryUrl(new URI(RepositoryUrls.withoutCredentials(artifact.getRepository().getUrl())));
                                }
                            }
                            ctx.getDependencyRegistryModel().getArtifacts().put(artifact.getId(), dependencyModel);
                        }
                    } catch (URISyntaxException err) {
                        ExceptionUtils.wrapAndThrow(err);
                    }
                });
    }
    @VisibleForTesting
    public static Map<Triple<String, String, String>, SnapshotMetadataModel> loadSnapshotMetadata(File metaDir) {
        Map<Triple<String, String, String>, SnapshotMetadataModel> toReturn = Maps.newHashMap();
        if (Objects.nonNull(metaDir) && metaDir.isDirectory()) {
            File[] files = metaDir.listFiles((_, fileName) -> "properties".equals(FilenameUtils.getExtension(fileName)));
            if (ArrayUtils.isNotEmpty(files)) {
                for (File file : files) {
                    Properties props = new Properties();
                    try (InputStream is = Files.newInputStream(file.toPath())) {
                        props.load(is);
                    } catch (IOException err) {
                        ExceptionUtils.wrapAndThrow(err);
                        continue;
                    }

                    String groupId = props.getProperty(SnapshotMetadataStore.KEY_GROUP_ID);
                    String artifactId = props.getProperty(SnapshotMetadataStore.KEY_ARTIFACT_ID);
                    String baseVersion = props.getProperty(SnapshotMetadataStore.KEY_BASE_VERSION);
                    if (StringUtils.isNoneBlank(groupId, artifactId, baseVersion)) {
                        toReturn.put(Triple.of(groupId, artifactId, baseVersion), toSnapshotMetadataModel(props));
                    }
                }
            }
        }
        return toReturn;
    }
    private static void populateModules(SubmissionContext ctx) {
        Path workTree = ctx.getWorkTree();
        ctx.getModules().getProjects().forEach(spec -> {
            if (spec instanceof MavenProjectWrapper mavenSpec) {
                MavenProjectSpec mavenProjectSpec = (MavenProjectSpec) spec;

                Path projectDir = workTree.relativize(mavenSpec.getBaseDirectory().toPath()).normalize();

                MavenModuleModel mavenModuleModel = new MavenModuleModel();
                mavenModuleModel.setGroupId(mavenSpec.getGroupId());
                mavenModuleModel.setArtifactId(mavenSpec.getArtifactId());
                mavenModuleModel.setVersion(mavenSpec.getVersion());
                mavenModuleModel.setPackaging(mavenSpec.getPackaging());
                mavenSpec.parent().ifPresent(parentId -> mavenModuleModel.setParent(parentId));

                ModuleModel moduleModel = new ModuleModel();
                moduleModel.setMavenInfo(mavenModuleModel);
                moduleModel.setId(spec.getId());
                moduleModel.setName(mavenSpec.getName());
                moduleModel.setBaseDirectory(projectDir.toString());

                for (File file : mavenProjectSpec.getCompileSourceRoots()) {
                    moduleModel.getSourceRoots().add(workTree.resolve(projectDir).relativize(file.toPath()).normalize().toString());
                }
                for (File file : mavenProjectSpec.getTestCompileSourceRoots()) {
                    moduleModel.getTestSourceRoots().add(workTree.resolve(projectDir).relativize(file.toPath()).normalize().toString());
                }
                for (org.apache.maven.artifact.Artifact artifact : mavenSpec.getArtifacts().keySet()) {
                    moduleModel.getDependencies().add(artifact.getId());
                    moduleModel.getDependencyUsages().add(usage(artifact));
                }

                ctx.getProjectModel().getModules().add(moduleModel);
            }
        });
    }
    /**
     * How the module uses one resolved artifact. Maven records the path it resolved the artifact through as its
     * dependency trail, the module's own artifact first: a trail of two (the module, then the artifact) is a dependency
     * the module declares, a longer one came in through another dependency. An artifact without a trail did not come
     * from Maven's resolution, so whether it is direct is left unsaid rather than guessed.
     */
    @VisibleForTesting
    public static ModuleDependencyUsageModel usage(org.apache.maven.artifact.Artifact artifact) {
        ModuleDependencyUsageModel toReturn = new ModuleDependencyUsageModel();
        toReturn.setId(artifact.getId());
        toReturn.setScope(StringUtils.trimToNull(artifact.getScope()));
        toReturn.setOptional(artifact.isOptional());
        if (CollectionUtils.isNotEmpty(artifact.getDependencyTrail())) {
            toReturn.setTransitive(artifact.getDependencyTrail().size() > DIRECT_TRAIL_LENGTH);
        }
        return toReturn;
    }
    private static SnapshotMetadataModel toSnapshotMetadataModel(Properties props) {
        SnapshotMetadataModel toReturn = new SnapshotMetadataModel();
        toReturn.setResolvedVersion(props.getProperty(SnapshotMetadataStore.KEY_RESOLVED_VERSION));
        toReturn.setRepositoryId(props.getProperty(SnapshotMetadataStore.KEY_REPOSITORY_ID));

        String deployedAt = props.getProperty(SnapshotMetadataStore.KEY_DEPLOYED_AT);
        if (StringUtils.isNotBlank(deployedAt)) {
            toReturn.setDeployedAt(OffsetDateTime.parse(deployedAt));
        }

        String targetTimestamp = props.getProperty(SnapshotMetadataStore.KEY_TARGET_TIMESTAMP);
        if (StringUtils.isNotBlank(targetTimestamp)) {
            toReturn.setTargetTimestamp(OffsetDateTime.parse(targetTimestamp));
        }

        String buildNumber = props.getProperty(SnapshotMetadataStore.KEY_BUILD_NUMBER);
        if (StringUtils.isNotBlank(buildNumber)) {
            toReturn.setBuildNumber(Integer.valueOf(buildNumber));
        }

        String staleSeconds = props.getProperty(SnapshotMetadataStore.KEY_STALE_SECONDS);
        if (StringUtils.isNotBlank(staleSeconds)) {
            toReturn.setStaleSeconds(Long.valueOf(staleSeconds));
        }

        String targetOffsetSeconds = props.getProperty(SnapshotMetadataStore.KEY_TARGET_OFFSET_SECONDS);
        if (StringUtils.isNotBlank(targetOffsetSeconds)) {
            toReturn.setTargetOffsetSeconds(Long.valueOf(targetOffsetSeconds));
        }

        String repositoryUrl = props.getProperty(SnapshotMetadataStore.KEY_REPOSITORY_URL);
        if (StringUtils.isNotBlank(repositoryUrl)) {
            toReturn.setRepositoryUrl(URI.create(RepositoryUrls.withoutCredentials(repositoryUrl)));
        }

        return toReturn;
    }
    private static Triple<String, String, String> coordinate(org.apache.maven.artifact.Artifact artifact) {
        return Triple.of(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
    }
}
