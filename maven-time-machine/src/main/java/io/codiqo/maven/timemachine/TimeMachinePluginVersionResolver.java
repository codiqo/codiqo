package io.codiqo.maven.timemachine;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.maven.artifact.repository.metadata.Versioning;
import org.apache.maven.artifact.repository.metadata.io.xpp3.MetadataXpp3Reader;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.plugin.MavenPluginManager;
import org.apache.maven.plugin.PluginIncompatibleException;
import org.apache.maven.plugin.PluginResolutionException;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.version.PluginVersionRequest;
import org.apache.maven.plugin.version.PluginVersionResolutionException;
import org.apache.maven.plugin.version.PluginVersionResolver;
import org.apache.maven.plugin.version.PluginVersionResult;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.impl.MetadataResolver;
import org.eclipse.aether.metadata.DefaultMetadata;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.MetadataRequest;
import org.eclipse.aether.resolution.MetadataResult;
import org.eclipse.aether.util.version.GenericVersionScheme;
import org.eclipse.aether.version.InvalidVersionSpecificationException;
import org.eclipse.aether.version.Version;
import org.eclipse.aether.version.VersionScheme;
import org.eclipse.sisu.Priority;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

import io.codiqo.maven.timemachine.repo.ReleaseDateClient;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/**
 * Resolves a build plugin the POM names without a version to the newest release published at or before the commit
 * (its timestamp minus the back-off offset), where Maven itself picks the newest release published by the day the
 * build runs. A versionless plugin otherwise changes under an old commit whenever the plugin is released again: Spring
 * AI's POM declares maven-enforcer-plugin without a version, its own build of a commit ran 3.6.3, and the same commit
 * rebuilt after 3.7.0 was released failed 3.7.0's stricter BannedDependencies rule (every dependency of an
 * auto-configuration module declared optional), so it was recorded as a build failure the commit never had.
 *
 * <p>Like Maven's own resolver, it reads the versions every plugin repository lists in its maven-metadata.xml, walks
 * the releases from the highest down and takes the first whose prerequisites the running Maven meets, but it passes
 * over a release published after the target. Release metadata carries no dates, so each candidate's date is read from
 * the repository ({@link ReleaseDateClient}), newest first, until one qualifies. When a candidate's date cannot be
 * read, or no release before the target qualifies, the plugin resolves as without the time-machine, with a warning:
 * the build then uses what it would have used before this resolver existed, never fails because of it.
 *
 * <p>A version the POM declares, a version range or RELEASE/LATEST of a dependency or plugin, and a plugin that only
 * the local repository lists are not affected. Verified on Maven 3.9.12, 3.9.16 and 3.10.2. Any failure while picking,
 * a {@link LinkageError} from an older Maven's classes included, resolves the plugin as Maven resolves it.
 */
@Slf4j
@Singleton
@Named("codiqo-time-machine")
@Priority(TimeMachineVersionResolver.RESOLVER_PRIORITY)
public class TimeMachinePluginVersionResolver implements PluginVersionResolver {
    private static final String MAVEN_METADATA_XML = "maven-metadata.xml";
    private static final String PLUGIN_CONTEXT = "plugin";
    private static final String POM_EXTENSION = "pom";
    /**
     * typed as the interface, as Maven's own resolver holds it: GenericVersionScheme's own parseVersion returning
     * GenericVersion only exists from maven-resolver-util 1.9.7 on, older Mavens ship the interface method alone
     */
    private static final VersionScheme VERSION_SCHEME = new GenericVersionScheme();

    private final PluginVersionResolver delegate;
    private final MetadataResolver metadataResolver;
    private final MavenPluginManager pluginManager;
    private final ReleaseDateClient releaseDates;
    /**
     * keyed by the target as well: in the analyzing (host) JVM the resolver stays registered across commits and
     * back-off rungs. an empty value is a decision to resolve as Maven does, kept so its warning is logged once and not
     * once per module asking for the plugin.
     */
    private final Map<CacheKey, Optional<PinnedVersion>> picks = Maps.newConcurrentMap();

    @Inject
    public TimeMachinePluginVersionResolver(
            @Named("default") PluginVersionResolver delegate,
            MetadataResolver metadataResolver,
            MavenPluginManager pluginManager,
            ReleaseDateClient releaseDates) {
        this.delegate = Objects.requireNonNull(delegate);
        this.metadataResolver = Objects.requireNonNull(metadataResolver);
        this.pluginManager = Objects.requireNonNull(pluginManager);
        this.releaseDates = Objects.requireNonNull(releaseDates);
    }
    @Override
    public PluginVersionResult resolve(PluginVersionRequest request) throws PluginVersionResolutionException {
        Optional<Instant> targetOpt = TimeMachineConfig.targetTimestamp();
        if (BooleanUtils.or(new boolean[] { targetOpt.isEmpty(), declaresVersion(request) })) {
            return delegate.resolve(request);
        }
        Instant target = targetOpt.get().minus(TimeMachineConfig.targetOffset());

        CacheKey key = new CacheKey(request.getGroupId(), request.getArtifactId(), request.getRepositories(), target);
        Optional<PinnedVersion> pick = picks.computeIfAbsent(key, k -> pickOrResolveAsMaven(request, target));
        if (pick.isPresent()) {
            return pick.get();
        }
        return delegate.resolve(request);
    }
    /**
     * never fails the build: whatever goes wrong while picking (a malformed URL or redirect, a resolver lock timeout,
     * an older Maven missing a method) is a decision to resolve as Maven does, kept like any other
     */
    private Optional<PinnedVersion> pickOrResolveAsMaven(PluginVersionRequest request, Instant target) {
        try {
            return pick(request, target);
        } catch (Exception | LinkageError err) {
            log.warn("time-machine: cannot pick a release of plugin {}:{} published at or before {}, so it resolves as Maven resolves it",
                    request.getGroupId(),
                    request.getArtifactId(),
                    target,
                    err);
            return Optional.empty();
        }
    }
    private Optional<PinnedVersion> pick(PluginVersionRequest request, Instant target) {
        List<String> publishedLater = Lists.newArrayList();
        for (Map.Entry<Version, RemoteRepository> release : releasesNewestFirst(request).entrySet()) {
            Artifact pom = new DefaultArtifact(request.getGroupId(), request.getArtifactId(), POM_EXTENSION, release.getKey().toString());
            Optional<Instant> publishedAt = releaseDates.publishedAt(request.getRepositorySession(), release.getValue(), pom);
            if (publishedAt.isEmpty()) {
                log.warn("time-machine: no publish date for {}:{}:{} in {}, so plugin {}:{} resolves as Maven resolves it, to its newest compatible release",
                        pom.getGroupId(),
                        pom.getArtifactId(),
                        pom.getVersion(),
                        release.getValue().getId(),
                        pom.getGroupId(),
                        pom.getArtifactId());
                return Optional.empty();
            }
            if (publishedAt.get().isAfter(target)) {
                publishedLater.add(pom.getVersion());
            } else if (isCompatible(request, pom.getVersion())) {
                log.info("time-machine: plugin {}:{} -> {} (published {}, target {}){}",
                        pom.getGroupId(),
                        pom.getArtifactId(),
                        pom.getVersion(),
                        publishedAt.get(),
                        target,
                        publishedLater.isEmpty() ? StringUtils.EMPTY : String.format("; passed over %s, published after the target", publishedLater));
                return Optional.of(new PinnedVersion(pom.getVersion(), release.getValue()));
            }
        }
        log.warn("time-machine: no compatible release of plugin {}:{} was published at or before {}, so it resolves as Maven resolves it",
                request.getGroupId(),
                request.getArtifactId(),
                target);
        return Optional.empty();
    }
    /**
     * every release the plugin repositories list, highest version first, each with the first repository listing it.
     * unlike Maven's own resolver, it neither tries the metadata's {@code <release>} first, since what that said on the
     * target day is not known, nor reads the local repository: a version only it lists was installed there rather than
     * published, so it has no publish date to compare.
     */
    private NavigableMap<Version, RemoteRepository> releasesNewestFirst(PluginVersionRequest request) {
        DefaultMetadata metadata = new DefaultMetadata(request.getGroupId(), request.getArtifactId(), MAVEN_METADATA_XML, DefaultMetadata.Nature.RELEASE_OR_SNAPSHOT);
        List<MetadataRequest> requests = request.getRepositories().stream()
                .map(repo -> new MetadataRequest(metadata, repo, PLUGIN_CONTEXT))
                .toList();

        NavigableMap<Version, RemoteRepository> toReturn = Maps.newTreeMap(Comparator.<Version>reverseOrder());
        for (MetadataResult result : metadataResolver.resolveMetadata(request.getRepositorySession(), requests)) {
            RemoteRepository repo = result.getRequest().getRepository();
            listedVersions(result).stream()
                    .map(version -> new DefaultArtifact(request.getGroupId(), request.getArtifactId(), POM_EXTENSION, version))
                    .filter(not(Artifact::isSnapshot))
                    .forEach(release -> toReturn.putIfAbsent(parseVersion(release.getVersion()), repo));
        }
        return toReturn;
    }
    /**
     * the prerequisite check Maven's own resolver applies to each candidate. checkRequiredMavenVersion is deprecated
     * in recent Mavens, where it runs every prerequisite check (Maven and JDK version); checkPrerequisites is missing
     * from 3.9.6 and older, and a fork may run an older Maven (codiqo.mavenHome).
     */
    @SuppressWarnings("deprecation")
    private boolean isCompatible(PluginVersionRequest request, String version) {
        Plugin plugin = new Plugin();
        plugin.setGroupId(request.getGroupId());
        plugin.setArtifactId(request.getArtifactId());
        plugin.setVersion(version);

        PluginDescriptor descriptor;
        try {
            descriptor = pluginManager.getPluginDescriptor(plugin, request.getRepositories(), request.getRepositorySession());
        } catch (PluginResolutionException err) {
            log.debug("ignoring unresolvable plugin version {}", version, err);
            return false;
        } catch (Exception err) {
            /**
             * as Maven's own resolver does: a descriptor that resolves but cannot be read is left for the build to
             * report when it loads the plugin, with Maven's own message
             */
            return true;
        }

        try {
            pluginManager.checkRequiredMavenVersion(descriptor);
            return true;
        } catch (PluginIncompatibleException err) {
            log.warn("time-machine: ignoring incompatible plugin version {}:{}:{}: {}", request.getGroupId(), request.getArtifactId(), version, err.getMessage());
            return false;
        }
    }
    private static boolean declaresVersion(PluginVersionRequest request) {
        return Optional.ofNullable(request.getPom()).map(Model::getBuild).stream()
                .flatMap(build -> Stream.concat(
                        build.getPlugins().stream(),
                        Optional.ofNullable(build.getPluginManagement()).map(PluginManagement::getPlugins).orElse(Collections.emptyList()).stream()))
                .anyMatch(plugin -> BooleanUtils.and(new boolean[] {
                        request.getGroupId().equals(plugin.getGroupId()),
                        request.getArtifactId().equals(plugin.getArtifactId()),
                        Objects.nonNull(plugin.getVersion()) }));
    }
    /**
     * the versions one repository's metadata lists. a file that cannot be read is passed over with a warning, as Maven's
     * own resolver passes it over, so a broken metadata file costs that repository's versions and never the build
     */
    @SuppressWarnings("deprecation")
    private static List<String> listedVersions(MetadataResult result) {
        Optional<File> file = Optional.ofNullable(result.getMetadata()).map(Metadata::getFile).filter(File::isFile);
        if (file.isEmpty()) {
            return Collections.emptyList();
        }
        try (InputStream is = Files.newInputStream(file.get().toPath())) {
            return Optional.ofNullable(new MetadataXpp3Reader().read(is, false).getVersioning()).map(Versioning::getVersions).orElse(Collections.emptyList());
        } catch (Exception err) {
            log.warn("time-machine: cannot read {}: {}", file.get(), err.toString());
            return Collections.emptyList();
        }
    }
    private static Version parseVersion(String version) {
        for (;;) {
            try {
                return VERSION_SCHEME.parseVersion(version);
            } catch (InvalidVersionSpecificationException err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }

    @Value
    private static class CacheKey {
        String groupId;
        String artifactId;
        List<RemoteRepository> repositories;
        Instant target;
    }

    private static final class PinnedVersion extends ImmutablePair<String, RemoteRepository> implements PluginVersionResult {
        private PinnedVersion(String version, RemoteRepository repository) {
            super(version, repository);
        }
        @Override
        public String getVersion() {
            return getLeft();
        }
        @Override
        public RemoteRepository getRepository() {
            return getRight();
        }
    }
}
