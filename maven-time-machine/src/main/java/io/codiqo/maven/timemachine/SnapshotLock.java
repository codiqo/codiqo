package io.codiqo.maven.timemachine;

import static org.apache.maven.artifact.Artifact.VERSION_FILE_PATTERN;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.resolution.VersionRequest;

import com.google.common.base.Joiner;
import com.google.common.base.Preconditions;
import com.google.common.base.Splitter;
import com.google.common.collect.Maps;

import lombok.extern.slf4j.Slf4j;

/**
 * The snapshot deploys of codiqo's own artifacts a CI job keeps for all of its Maven calls. A snapshot of a multi-module project is published one
 * module after another, minutes apart, so a call that asked the repositories again during a publish could take a new
 * module beside an older one built against another: a CI job that resolved codiqo's plugin anew for each commit paired
 * a new codiqo-api with the previous plugin, and that commit failed with a {@code NoSuchMethodError}.
 *
 * <p>The file holds one {@code groupId:artifactId:baseVersion=version} line for each floating snapshot the job resolved
 * to a timestamped deploy, appended by the first resolution of that snapshot in the job, in whichever call resolved it
 * first; every later resolution, in that call or a later one, takes the deploy listed, the first line of an artifact
 * winning, as the first resolution does within one call. Each artifact is therefore kept as the call that uses it first resolved it, from the repositories that call
 * resolves it from. A timestamped version names one deploy for good, so a later call reads no snapshot metadata for it,
 * whichever repository id, mirror or update policy would otherwise have served it.
 */
@Slf4j
public final class SnapshotLock {
    /**
     * The group of the artifacts a lock keeps: codiqo's own, the plugin, the jars it injects into each commit's build and
     * their codiqo dependencies, each published whole by one deploy of its module. The analysed project's own snapshots
     * are left to the call's update policy and to the time machine: kept for a whole job, a snapshot the project depends
     * on would stay at the deploy the job's first call saw, while the fork, which codiqo never hands the lock, builds each
     * commit on the deploy its own call resolves.
     */
    private static final String KEPT_GROUP_ID = "io.codiqo";
    /**
     * Maven's request context for the analysed project's own models and dependencies (ProjectModelResolver and
     * DefaultProjectDependenciesResolver set it; a plugin's realm resolves in "plugin", and the plugin's own requests in
     * the default context). Maven 3.10's resolver adds the dependency scope after a slash when it resolves the project's
     * jars ({@code project/compile}, seen on 3.10.3, while the POMs stay {@code project}), so only the part before the
     * slash is compared. A project may depend on a codiqo artifact itself, a client generated from codiqo's API for one:
     * kept, that dependency would be asked of the project's repositories at the deploy the plugin's repository served,
     * which they may not hold, and the host would read the project on another deploy than the fork builds it on.
     */
    private static final String PROJECT_REQUEST_CONTEXT = "project";
    private static final String REQUEST_CONTEXT_SCOPE_SEPARATOR = "/";
    private static final char COORDINATE_SEPARATOR = ':';
    private static final String VERSION_SEPARATOR = "=";
    private static final int COORDINATES = 3;

    private final File file;
    private final Map<Triple<String, String, String>, String> versions;

    private SnapshotLock(File file, Map<Triple<String, String, String>, String> versions) {
        this.file = file;
        this.versions = versions;
    }
    public Optional<String> versionOf(Artifact artifact) {
        return Optional.ofNullable(versions.get(coordinates(artifact)));
    }
    /**
     * Keeps the deploy a floating snapshot resolved to for the rest of the job, unless an earlier resolution kept one,
     * which it returns. Two threads of one call (a parallel build, or a dependency collector that resolves in parallel)
     * can both miss the lock and resolve one snapshot across a deploy: the second must take the deploy the first kept,
     * or the call would mix the two. A version that names no deploy (a snapshot the local repository built, or one no
     * repository holds) is not kept.
     */
    public synchronized Optional<String> keep(Artifact artifact, String version) {
        Triple<String, String, String> coordinates = coordinates(artifact);
        Optional<String> kept = Optional.ofNullable(versions.get(coordinates));
        if (BooleanUtils.and(new boolean[] { kept.isEmpty(), VERSION_FILE_PATTERN.matcher(version).matches() })) {
            String line = Joiner.on(COORDINATE_SEPARATOR).join(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion()) + VERSION_SEPARATOR + version + StringUtils.LF;
            for (;;) {
                try {
                    Files.writeString(file.toPath(), line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    versions.put(coordinates, version);
                    log.info("{}:{}:{} kept at {} for the rest of the job", artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion(), version);
                    break;
                } catch (IOException err) {
                    ExceptionUtils.wrapAndThrow(err);
                }
            }
        }
        return kept;
    }
    public static boolean holds(VersionRequest request) {
        return BooleanUtils.and(new boolean[] { KEPT_GROUP_ID.equals(request.getArtifact().getGroupId()), BooleanUtils.negate(PROJECT_REQUEST_CONTEXT.equals(StringUtils.substringBefore(request.getRequestContext(), REQUEST_CONTEXT_SCOPE_SEPARATOR))) });
    }
    /** The job's lock as its earlier resolutions left it; the first call of the job finds no file yet. */
    public static SnapshotLock open(File file) {
        Map<Triple<String, String, String>, String> versions = Maps.newConcurrentMap();
        if (file.exists()) {
            for (String line : readLines(file)) {
                if (StringUtils.isNotBlank(line)) {
                    List<String> coordinates = Splitter.on(COORDINATE_SEPARATOR).trimResults().splitToList(StringUtils.substringBefore(line, VERSION_SEPARATOR));
                    String version = StringUtils.substringAfter(line, VERSION_SEPARATOR).trim();
                    Preconditions.checkArgument(BooleanUtils.and(new boolean[] { coordinates.size() == COORDINATES, StringUtils.isNotEmpty(version) }), "%s: not a groupId:artifactId:baseVersion=version line: %s", file, line);

                    Iterator<String> coordinate = coordinates.iterator();
                    versions.putIfAbsent(Triple.of(coordinate.next(), coordinate.next(), coordinate.next()), version);
                }
            }
        }
        return new SnapshotLock(file, versions);
    }
    private static Triple<String, String, String> coordinates(Artifact artifact) {
        return Triple.of(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
    }
    private static List<String> readLines(File file) {
        for (;;) {
            try {
                return Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            } catch (IOException err) {
                ExceptionUtils.wrapAndThrow(err);
            }
        }
    }
}
