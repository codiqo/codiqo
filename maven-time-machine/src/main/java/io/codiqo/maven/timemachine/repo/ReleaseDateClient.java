package io.codiqo.maven.timemachine.repo;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.AuthenticationContext;
import org.eclipse.aether.repository.RemoteRepository;

import com.google.api.client.http.GenericUrl;
import com.google.api.client.http.HttpHeaders;
import com.google.api.client.http.HttpRequest;
import com.google.api.client.http.HttpRequestFactory;
import com.google.api.client.http.HttpResponse;
import com.google.api.client.http.javanet.NetHttpTransport;

import io.codiqo.maven.timemachine.TimeMachineConfig;
import lombok.extern.slf4j.Slf4j;

/**
 * When a release was published to a repository, read from the HTTP {@code Last-Modified} of its file there. Release
 * metadata ({@code maven-metadata.xml}) lists versions without dates, but a release is immutable once deployed, so its
 * file's {@code Last-Modified} is the moment it was published: Maven Central answers maven-enforcer-plugin's POMs with
 * the day each was released, 3.7.0's and 1.0's alike. A proxying repository that stamps the time it cached a file
 * instead would make a release look newer than it is, and the time-machine would pick an older one.
 *
 * <p>Only a repository reached directly over http(s) is asked, and nothing is asked offline. A proxy from settings.xml
 * is not honoured, so a repository behind one is not asked at all rather than left to time out on every release; nor
 * are credentials beyond a username and password, such as a token in configured HTTP headers.
 */
@Named
@Singleton
@Slf4j
public class ReleaseDateClient {
    private static final Set<String> HTTP_PROTOCOLS = Set.of("http", "https");
    /** the Maven 2 repository layout of an artifact without a classifier: group path, artifactId, version, file name */
    private static final String ARTIFACT_PATH = "%s/%s/%s/%s-%s.%s";
    private static final String URL_SEPARATOR = "/";

    private final HttpRequestFactory requestFactory = new NetHttpTransport().createRequestFactory();

    public Optional<Instant> publishedAt(RepositorySystemSession session, RemoteRepository repo, Artifact artifact) {
        if (BooleanUtils.and(new boolean[] { BooleanUtils.negate(session.isOffline()), HTTP_PROTOCOLS.contains(repo.getProtocol()), Objects.isNull(repo.getProxy()) })) {
            return lastModified(session, repo, url(repo, artifact));
        }
        log.warn("time-machine: cannot read when {} was published in {} ({}): the build is offline, or the repository is not reached directly over http(s)",
                artifact,
                repo.getId(),
                repo.getUrl());
        return Optional.empty();
    }
    private Optional<Instant> lastModified(RepositorySystemSession session, RemoteRepository repo, String url) {
        try {
            int timeoutMillis = Math.toIntExact(Duration.ofSeconds(TimeMachineConfig.httpTimeoutSeconds()).toMillis());
            HttpRequest head = requestFactory.buildHeadRequest(new GenericUrl(url));
            head.setConnectTimeout(timeoutMillis);
            head.setReadTimeout(timeoutMillis);
            head.setThrowExceptionOnExecuteError(false);
            authorize(head.getHeaders(), session, repo);

            HttpResponse response = head.execute();
            try {
                String lastModified = response.getHeaders().getLastModified();
                if (response.isSuccessStatusCode() && StringUtils.isNotBlank(lastModified)) {
                    return Optional.of(Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(lastModified)));
                }
                log.warn("time-machine: HEAD {} answered {} {} without a publish date", url, response.getStatusCode(), StringUtils.defaultString(response.getStatusMessage()));
                return Optional.empty();
            } finally {
                response.disconnect();
            }
        } catch (IOException | DateTimeParseException err) {
            log.warn("time-machine: HEAD {} failed: {}", url, err.toString());
            return Optional.empty();
        }
    }
    private static void authorize(HttpHeaders headers, RepositorySystemSession session, RemoteRepository repo) {
        try (AuthenticationContext auth = AuthenticationContext.forRepository(session, repo)) {
            if (Objects.nonNull(auth)) {
                String username = auth.get(AuthenticationContext.USERNAME);
                if (Objects.nonNull(username)) {
                    headers.setBasicAuthentication(username, StringUtils.defaultString(auth.get(AuthenticationContext.PASSWORD)));
                }
            }
        }
    }
    private static String url(RemoteRepository repo, Artifact artifact) {
        return Strings.CS.appendIfMissing(repo.getUrl(), URL_SEPARATOR) + String.format(
                ARTIFACT_PATH,
                artifact.getGroupId().replace(".", URL_SEPARATOR),
                artifact.getArtifactId(),
                artifact.getBaseVersion(),
                artifact.getArtifactId(),
                artifact.getVersion(),
                artifact.getExtension());
    }
}
