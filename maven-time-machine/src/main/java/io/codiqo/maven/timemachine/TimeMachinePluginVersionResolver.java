package io.codiqo.maven.timemachine;

import static java.util.function.Predicate.not;

import java.io.File;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.artifact.repository.metadata.Versioning;
import org.apache.maven.artifact.repository.metadata.io.MetadataReader;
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
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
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

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Suppliers;
import com.google.common.collect.Lists;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;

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
 * <p>Like Maven's own resolver, and through the same public APIs ({@link RepositorySystem}, {@link MetadataReader},
 * {@link MavenPluginManager}), it reads the versions every plugin repository lists in its maven-metadata.xml, walks the
 * releases from the highest down and takes the first whose prerequisites the running Maven meets, but it passes over a
 * release published after the target. Release metadata carries no dates, so each candidate's date is read
 * ({@link ReleaseDateClient}), newest first and only until one qualifies, from the first repository listing it, in the
 * build's order, that can tell it. When none of them can, or no release before the target qualifies, the plugin
 * resolves as without the time-machine, with a warning: the build then uses what it would have used before this
 * resolver existed, never fails because of it.
 *
 * <p>It pins in the build that falls back to the latest snapshots too ({@link TimeMachineConfig#PROP_LATEST_SNAPSHOTS}):
 * a snapshot repository that keeps no old snapshots sends every older commit to that build, and without the pin there
 * Spring AI's commits from before 3.7.0 build with 3.7.0 and fail its stricter rule.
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
    private static final Object CACHE_KEY = new Object();

    private final PluginVersionResolver delegate;
    private final RepositorySystem repositorySystem;
    private final MetadataReader metadataReader;
    private final MavenPluginManager pluginManager;
    private final ReleaseDateClient releaseDates;
    /**
     * typed as the interface, as Maven's own resolver holds it: GenericVersionScheme's own parseVersion returning
     * GenericVersion only exists from maven-resolver-util 1.9.7 on, older Mavens ship the interface method alone
     */
    private final VersionScheme versionScheme;

    @Inject
    public TimeMachinePluginVersionResolver(
            @Named("default") PluginVersionResolver delegate,
            RepositorySystem repositorySystem,
            MetadataReader metadataReader,
            MavenPluginManager pluginManager,
            ReleaseDateClient releaseDates) {
        this(delegate, repositorySystem, metadataReader, pluginManager, releaseDates, new GenericVersionScheme());
    }
    /**
     * takes the version scheme so a test can reject a version: GenericVersionScheme, the scheme Maven's own resolver
     * parses plugin versions with, accepts any string (maven-resolver-util 1.9.24 and 2.0.26 alike), so the skipping of
     * a version the scheme rejects cannot be shown with it
     */
    @VisibleForTesting
    public TimeMachinePluginVersionResolver(
            PluginVersionResolver delegate,
            RepositorySystem repositorySystem,
            MetadataReader metadataReader,
            MavenPluginManager pluginManager,
            ReleaseDateClient releaseDates,
            VersionScheme versionScheme) {
        this.delegate = Objects.requireNonNull(delegate);
        this.repositorySystem = Objects.requireNonNull(repositorySystem);
        this.metadataReader = Objects.requireNonNull(metadataReader);
        this.pluginManager = Objects.requireNonNull(pluginManager);
        this.releaseDates = Objects.requireNonNull(releaseDates);
        this.versionScheme = Objects.requireNonNull(versionScheme);
    }
    @Override
    public PluginVersionResult resolve(PluginVersionRequest request) throws PluginVersionResolutionException {
        Optional<Instant> targetOpt = TimeMachineConfig.targetTimestamp();
        if (BooleanUtils.or(new boolean[] { targetOpt.isEmpty(), declaresVersion(request) })) {
            return delegate.resolve(request);
        }
        Instant target = targetOpt.get().minus(TimeMachineConfig.targetOffset());

        CacheKey key = new CacheKey(request.getGroupId(), request.getArtifactId(), request.getRepositories(), target);
        Optional<PinnedVersion> pick = picks(request.getRepositorySession())
                .computeIfAbsent(key, k -> Suppliers.memoize(() -> pickOrResolveAsMaven(request, target)))
                .get();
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
        for (Map.Entry<Version, Collection<RemoteRepository>> release : releasesNewestFirst(request).asMap().entrySet()) {
            Artifact pom = new DefaultArtifact(request.getGroupId(), request.getArtifactId(), POM_EXTENSION, release.getKey().toString());
            Optional<Pair<RemoteRepository, Instant>> published = publishedAt(request.getRepositorySession(), release.getValue(), pom);
            if (published.isEmpty()) {
                log.warn("time-machine: no publish date for {}:{}:{} in {}, so plugin {}:{} resolves as Maven resolves it, to its newest compatible release",
                        pom.getGroupId(),
                        pom.getArtifactId(),
                        pom.getVersion(),
                        release.getValue().stream().map(RemoteRepository::getId).toList(),
                        pom.getGroupId(),
                        pom.getArtifactId());
                return Optional.empty();
            }
            Instant publishedAt = published.get().getRight();
            if (publishedAt.isAfter(target)) {
                publishedLater.add(pom.getVersion());
            } else if (isCompatible(request, pom.getVersion())) {
                log.info("time-machine: plugin {}:{} -> {} (published {}, target {}){}",
                        pom.getGroupId(),
                        pom.getArtifactId(),
                        pom.getVersion(),
                        publishedAt,
                        target,
                        publishedLater.isEmpty() ? StringUtils.EMPTY : String.format("; passed over %s, published after the target", publishedLater));
                return Optional.of(new PinnedVersion(pom.getVersion(), published.get().getLeft()));
            }
        }
        log.warn("time-machine: no compatible release of plugin {}:{} was published at or before {}, so it resolves as Maven resolves it",
                request.getGroupId(),
                request.getArtifactId(),
                target);
        return Optional.empty();
    }
    private Optional<Pair<RemoteRepository, Instant>> publishedAt(RepositorySystemSession session, Collection<RemoteRepository> repositories, Artifact pom) {
        for (RemoteRepository repo : repositories) {
            Optional<Instant> publishedAt = releaseDates.publishedAt(session, repo, pom);
            if (publishedAt.isPresent()) {
                return Optional.of(Pair.of(repo, publishedAt.get()));
            }
        }
        return Optional.empty();
    }
    /**
     * every release the plugin repositories list, highest version first, each with every repository listing it in the
     * order the build lists them (resolveMetadata answers in request order). unlike Maven's own resolver, it neither
     * tries the metadata's {@code <release>} first, since what that said on the target day is not known, nor reads the
     * local repository: a version only it lists was installed there rather than published, so it has no publish date to
     * compare.
     */
    private SetMultimap<Version, RemoteRepository> releasesNewestFirst(PluginVersionRequest request) {
        DefaultMetadata metadata = new DefaultMetadata(request.getGroupId(), request.getArtifactId(), MAVEN_METADATA_XML, DefaultMetadata.Nature.RELEASE_OR_SNAPSHOT);
        List<MetadataRequest> requests = request.getRepositories().stream()
                .map(repo -> new MetadataRequest(metadata, repo, PLUGIN_CONTEXT))
                .toList();

        SetMultimap<Version, RemoteRepository> toReturn = MultimapBuilder.treeKeys(Comparator.<Version>reverseOrder()).linkedHashSetValues().build();
        for (MetadataResult result : repositorySystem.resolveMetadata(request.getRepositorySession(), requests)) {
            RemoteRepository repo = result.getRequest().getRepository();
            listedVersions(result).stream()
                    .filter(not(ArtifactUtils::isSnapshot))
                    .map(version -> parseVersion(request, version))
                    .flatMap(Optional::stream)
                    .forEach(release -> toReturn.put(release, repo));
        }
        return toReturn;
    }
    /**
     * the versions one repository's metadata lists, read leniently as Maven's own resolver reads them. a file that
     * cannot be read is passed over with a warning, as Maven's own resolver passes it over, so a broken metadata file
     * costs that repository's versions and never the build. {@link Metadata#getFile()} is deprecated in Resolver 2 in
     * favour of {@code getPath}, which Resolver 1.9 (Maven 3.9, which a forked build may run) does not have.
     */
    @SuppressWarnings("deprecation")
    private List<String> listedVersions(MetadataResult result) {
        Optional<File> file = Optional.ofNullable(result.getMetadata()).map(Metadata::getFile).filter(File::isFile);
        if (file.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return Optional.ofNullable(metadataReader.read(file.get(), Map.of(MetadataReader.IS_STRICT, Boolean.FALSE)).getVersioning())
                    .map(Versioning::getVersions)
                    .orElse(Collections.emptyList());
        } catch (Exception err) {
            log.warn("time-machine: cannot read {}: {}", file.get(), err.toString());
            return Collections.emptyList();
        }
    }
    /**
     * a version the scheme rejects is skipped, as Maven's own resolver skips it, so it costs that version and never
     * the pick
     */
    private Optional<Version> parseVersion(PluginVersionRequest request, String version) {
        try {
            return Optional.of(versionScheme.parseVersion(version));
        } catch (InvalidVersionSpecificationException err) {
            log.debug("time-machine: ignoring invalid version {} of plugin {}:{}", version, request.getGroupId(), request.getArtifactId(), err);
            return Optional.empty();
        }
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
    /**
     * the decisions of this session, kept in its data as Maven's own resolver keeps its results, for as long as the
     * session lives: one per plugin, plugin repositories and target. The target is part of the key because it is read
     * from a system property on each request rather than fixed with the session. An empty decision is one to resolve as
     * Maven does, kept so its warning is logged once and not once per module asking for the plugin. In the analyzing
     * (host) JVM, model building runs on sessions given session data of their own (the plugin's
     * {@code Maven.isolateRepositorySession}), so each of them decides again, at the cost of a few GETs per session.
     *
     * <p>A decision is stored as a memoizing supplier and asked for outside {@code computeIfAbsent}: ConcurrentHashMap
     * locks the key's bin while computeIfAbsent's function runs, and its Javadoc asks for that computation to be short
     * and simple since other updates may block on it, so a pick inside it (metadata, a GET per candidate, plugin
     * descriptors) would hold up modules asking for other plugins under {@code -T}. Asked outside, modules asking for the
     * same plugin wait for its one pick, and nothing else waits.
     */
    @SuppressWarnings("unchecked")
    private static ConcurrentMap<CacheKey, Supplier<Optional<PinnedVersion>>> picks(RepositorySystemSession session) {
        return (ConcurrentMap<CacheKey, Supplier<Optional<PinnedVersion>>>) session.getData().computeIfAbsent(CACHE_KEY, ConcurrentHashMap::new);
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

    @Value
    private static class CacheKey {
        String groupId;
        String artifactId;
        List<RemoteRepository> repositories;
        Instant target;
    }

    @Value
    private static class PinnedVersion implements PluginVersionResult {
        String version;
        RemoteRepository repository;
    }
}
