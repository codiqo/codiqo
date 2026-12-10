package io.codiqo.maven.timemachine.repo;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.spi.connector.layout.RepositoryLayoutProvider;
import org.eclipse.aether.spi.connector.transport.GetTask;
import org.eclipse.aether.spi.connector.transport.Transporter;
import org.eclipse.aether.spi.connector.transport.TransporterProvider;
import org.eclipse.aether.transfer.NoRepositoryLayoutException;
import org.eclipse.aether.transfer.NoTransporterException;

import lombok.extern.slf4j.Slf4j;

/**
 * When a release was published to a repository, read from the HTTP {@code Last-Modified} of its file there. Release
 * metadata ({@code maven-metadata.xml}) lists versions without dates, but a release is immutable once deployed, so its
 * file's {@code Last-Modified} is the moment it was published: Maven Central answers maven-enforcer-plugin's POMs with
 * the day each was released, 3.7.0's and 1.0's alike. A proxying repository that stamps the time it cached a file
 * instead would make a release look newer than it is, and the time-machine would pick an older one.
 *
 * <p>The file is fetched through Resolver's own repository layout and transporter, so the repository's proxy,
 * authentication, configured HTTP headers, SSL settings, timeouts ({@code aether.connector.*}) and scheme are honoured
 * as for any download, at the cost of a GET of the release's few-KB POM rather than a HEAD. Resolver's transporters
 * expose no response headers, but its HTTP transporters copy {@code Last-Modified} onto the downloaded file's
 * modification time: maven-resolver-transport-apache 2.x through {@code PathProcessor.setLastModified}, and
 * maven-resolver-transport-http 1.9.x (Maven 3.9's native transport) through {@code File.setLastModified}, both after
 * parsing it with Apache HttpClient's {@code DateUtils} (RFC 1123, RFC 850 and asctime). A response without one, or with
 * one those cannot parse, leaves the file stamped with the time it was written, which is read as no publish date.
 *
 * <p>Other transporters carry no date, so no publish date is read from a repository they serve and the plugin resolves
 * as Maven resolves it, with a warning. Wagon (maven-resolver-transport-wagon 1.9.x and 2.x over wagon-http 3.5.3, and
 * Maven 3.9 with {@code -Dmaven.resolver.transport=wagon}) reads {@code Last-Modified} into its in-memory
 * {@code Resource} only and never sets the downloaded file's modification time. The file transporter copies a
 * {@code file:} repository's bytes into a new file; Resolver 2's {@code symlink+file:} and {@code hardlink+file:}
 * repositories link the file instead, so its own modification time is read as its publish date. Nothing is asked
 * offline.
 */
@Named
@Singleton
@Slf4j
public class ReleaseDateClient {
    private static final String TEMP_FILE_PREFIX = "codiqo-release-date-";
    private static final String TEMP_FILE_SUFFIX = ".tmp";

    private final RepositoryLayoutProvider layoutProvider;
    private final TransporterProvider transporterProvider;

    @Inject
    public ReleaseDateClient(RepositoryLayoutProvider layoutProvider, TransporterProvider transporterProvider) {
        this.layoutProvider = Objects.requireNonNull(layoutProvider);
        this.transporterProvider = Objects.requireNonNull(transporterProvider);
    }
    public Optional<Instant> publishedAt(RepositorySystemSession session, RemoteRepository repo, Artifact artifact) {
        if (session.isOffline()) {
            log.warn("time-machine: cannot read when {} was published in {} ({}): the build is offline", artifact, repo.getId(), repo.getUrl());
            return Optional.empty();
        }
        try {
            return lastModified(session, repo, artifact);
        } catch (NoRepositoryLayoutException | NoTransporterException | IOException err) {
            log.warn("time-machine: cannot read when {} was published in {} ({}): {}", artifact, repo.getId(), repo.getUrl(), err.toString());
            return Optional.empty();
        }
    }
    /**
     * {@link GetTask#setDataFile(java.io.File)} is deprecated in Resolver 2 in favour of {@code setDataPath}, which
     * Resolver 1.9 (Maven 3.9, which a forked build may run) does not have.
     */
    @SuppressWarnings("deprecation")
    private Optional<Instant> lastModified(RepositorySystemSession session, RemoteRepository repo, Artifact artifact)
            throws NoRepositoryLayoutException, NoTransporterException, IOException {
        URI location = layoutProvider.newRepositoryLayout(session, repo).getLocation(artifact, false);
        Path file = Files.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX);
        try (Transporter transporter = transporterProvider.newTransporter(session, repo)) {
            /**
             * HTTP dates carry whole seconds, and a file system that keeps modification times in whole seconds (HFS+,
             * ext3) truncates the time the file was written. Compared at the full instant, a response without a date
             * written within the second the request started would read as published just before it.
             */
            Instant askedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            try {
                transporter.get(new GetTask(location).setDataFile(file.toFile()));
            } catch (Exception err) {
                if (transporter.classify(err) == Transporter.ERROR_NOT_FOUND) {
                    log.warn("time-machine: {} is not in {} ({})", artifact, repo.getId(), repo.getUrl());
                } else {
                    log.warn("time-machine: cannot read when {} was published in {} ({}): {}", artifact, repo.getId(), repo.getUrl(), err.toString());
                }
                return Optional.empty();
            }

            Instant modified = Files.getLastModifiedTime(file).toInstant();
            if (modified.isBefore(askedAt)) {
                return Optional.of(modified);
            }
            log.warn("time-machine: {} ({}) answered {} without a readable Last-Modified date", repo.getId(), repo.getUrl(), artifact);
            return Optional.empty();
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
