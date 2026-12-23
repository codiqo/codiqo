package io.codiqo.maven.populator;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.List;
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
import org.apache.maven.artifact.Artifact;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;

import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.MavenProjectSpec;
import io.codiqo.client.model.DependencyModel;
import io.codiqo.client.model.MavenDependencyModel;
import io.codiqo.client.model.ModuleDependencyUsageModel;
import io.codiqo.client.model.SnapshotMetadataModel;
import io.codiqo.maven.timemachine.SnapshotMetadataStore;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.util.RepositoryUrls;

/** A module's dependencies as Maven resolved them, each with the snapshot build a time-machine run pinned it to. */
public class MavenModuleDependencies implements ModuleDependencies {
    /** the module's own artifact, then the dependency it declares */
    private static final int DIRECT_TRAIL_LENGTH = 2;

    private final Map<Triple<String, String, String>, SnapshotMetadataModel> snapshotMetadataByCoordinate;

    /**
     * @param snapshotMetadataDirectory where the time-machine extension recorded which snapshot timestamp each dependency
     *                                  of the commit's build resolved to, attached to the submitted dependencies; empty
     *                                  when the build pinned no snapshot
     */
    public MavenModuleDependencies(Optional<File> snapshotMetadataDirectory) {
        this.snapshotMetadataByCoordinate = snapshotMetadataDirectory.map(MavenModuleDependencies::loadSnapshotMetadata).orElseGet(Maps::newHashMap);
    }
    @Override
    public List<ModuleDependency> of(JvmProjectSpec module) {
        return ((MavenProjectSpec) module).getArtifacts().keySet().stream().map(artifact -> new ModuleDependency(dependency(artifact), usage(artifact))).toList();
    }
    private DependencyModel dependency(Artifact artifact) {
        MavenDependencyModel mavenDependencyModel = new MavenDependencyModel();
        mavenDependencyModel.setGroupId(artifact.getGroupId());
        mavenDependencyModel.setArtifactId(artifact.getArtifactId());
        mavenDependencyModel.setClassifier(artifact.getClassifier());
        mavenDependencyModel.setType(artifact.getType());

        DependencyModel toReturn = new DependencyModel();
        toReturn.setMavenInfo(mavenDependencyModel);
        toReturn.setName(artifact.getId());
        /**
         * The base version keeps the coordinate stable (1.0-SNAPSHOT); the timestamped build it resolved to belongs to
         * the snapshot metadata's resolved version instead.
         */
        toReturn.setVersion(artifact.getBaseVersion());
        toReturn.setOptional(artifact.isOptional());
        toReturn.setSnapshot(artifact.isSnapshot());
        toReturn.setRelease(artifact.isRelease());
        Optional.ofNullable(snapshotMetadataByCoordinate.get(coordinate(artifact))).ifPresent(toReturn::setSnapshotMetadata);

        if (StringUtils.isNotEmpty(artifact.getDownloadUrl())) {
            toReturn.setHomepage(uriOf(artifact.getDownloadUrl()));
        }
        if (Objects.nonNull(artifact.getRepository()) && StringUtils.isNotEmpty(artifact.getRepository().getUrl())) {
            toReturn.setRepositoryUrl(uriOf(artifact.getRepository().getUrl()));
        }
        return toReturn;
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
    /**
     * How the module uses one resolved artifact. Maven records the path it resolved the artifact through as its
     * dependency trail, the module's own artifact first: a trail of two (the module, then the artifact) is a dependency
     * the module declares, a longer one came in through another dependency. An artifact without a trail did not come
     * from Maven's resolution, so whether it is direct is left unsaid rather than guessed.
     */
    @VisibleForTesting
    public static ModuleDependencyUsageModel usage(Artifact artifact) {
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
    private static URI uriOf(String url) {
        for (;;) {
            try {
                return new URI(RepositoryUrls.withoutCredentials(url));
            } catch (URISyntaxException err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }
    private static Triple<String, String, String> coordinate(Artifact artifact) {
        return Triple.of(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
    }
}
