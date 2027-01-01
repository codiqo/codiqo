package io.codiqo.node;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.ArchUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;

import com.google.common.collect.Lists;
import com.google.common.hash.HashCode;
import com.google.common.io.BaseEncoding;

import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.DownloadFailedException;
import io.codiqo.util.Fetch;
import io.netty.handler.codec.http.QueryStringEncoder;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Node releases as nodejs.org publishes them. A version stays available there after its line has ended, so a commit of
 * any age gets the Node its project pinned.
 */
@RequiredArgsConstructor
public class NodeDistributions {
    private static final Pattern DIGEST_LINE = Pattern.compile("(?m)^(?<digest>[0-9a-f]{64})\\s+(?<archive>\\S+)$");
    private static final String DIST = "https://nodejs.org/dist/";
    /** the cached copy of a release's digests, and one fresh from the host when that is damaged */
    private static final int DIGEST_ATTEMPTS = 2;
    /** the first major published for Apple silicon; older ones run as x64 */
    private static final int FIRST_DARWIN_ARM64_MAJOR = 16;

    private final LogFactory logFactory;
    private final Fetch fetch;
    /**
     * Where this run unpacks its releases, deleted with the run. A copy kept for later runs, half restored by a CI cache
     * or cleaned up in part, would fail them all, since nothing tells it from a whole one as an archive's digest does.
     */
    private final Path directory;

    /**
     * The release's directory, holding {@code bin/node} and the npm it ships with. It is started once to see that it runs
     * here: every release needs glibc, and from 26 on libatomic as well, which slim images lack. An install on a Node that
     * does not start only fails, as one the commit broke does, so each commit of such a machine would be scored without
     * its tests and its linter.
     */
    public Path install(String version) throws IOException {
        Path toReturn = directory.resolve("node-" + version);
        if (Files.notExists(toReturn)) {
            unpack(download(version, logFactory, fetch), toReturn);
            run(List.of(toReturn.resolve("bin/node").toString(), "--version"));
        }
        return toReturn;
    }
    public boolean isReleased(String version) throws IOException {
        return published(DIST + "index.json").valueStream().anyMatch(release -> release.get("version").asString().equals("v" + version));
    }
    /**
     * A published list of releases, which the host is asked for each time. It gets longer every few days, so a copy in the
     * download cache, which nothing there ever deletes, would miss the newest release or be one of hundreds.
     */
    public JsonNode published(String address) throws IOException {
        Path file = fetch.download(logFactory, url(address, "at", Long.toString(System.currentTimeMillis())));
        try {
            return JsonMapper.shared().readTree(file.toFile());
        } catch (JacksonException err) {
            /** a host in trouble can answer with a page and status 200 */
            throw new DownloadFailedException(address + " answered with something else than JSON", err);
        } finally {
            Files.deleteIfExists(file);
        }
    }
    /**
     * The archive of a package's release.
     *
     * @param release as the npm registry describes it, with the digest its archive is checked against
     */
    public Path downloadPackage(JsonNode release) throws IOException {
        String sha512 = StringUtils.removeStart(release.at("/dist/integrity").asString(), "sha512-");
        return fetch.download(logFactory, url(release.at("/dist/tarball").asString()), HashCode.fromBytes(BaseEncoding.base64().decode(sha512)));
    }
    /** the versions released by the end of the day, newest first */
    public List<Release> releasedBy(LocalDate day) throws IOException {
        List<Release> toReturn = Lists.newArrayList();
        for (JsonNode release : published(DIST + "index.json")) {
            LocalDate released = LocalDate.parse(release.get("date").asString());
            if (BooleanUtils.negate(released.isAfter(day))) {
                JsonNode lts = release.get("lts");
                toReturn.add(new Release(StringUtils.removeStart(release.get("version").asString(), "v"), released, lts.isString() ? lts.asString() : StringUtils.EMPTY));
            }
        }
        toReturn.sort(Comparator.comparing(Release::getReleased).reversed());
        return toReturn;
    }
    /** the release's archive for this machine, checked against the digest nodejs.org lists for it */
    public static Path download(String version, LogFactory logFactory, Fetch fetch) throws IOException {
        String release = DIST + "v" + version + "/";
        String archive = "node-v" + version + "-" + platform(version) + ".tar.gz";
        Map<String, String> digests = Map.of();
        for (int attempt = 0; attempt < DIGEST_ATTEMPTS; attempt++) {
            Path list = fetch.download(logFactory, url(release + "SHASUMS256.txt", "v", version));
            digests = DIGEST_LINE.matcher(Files.readString(list, StandardCharsets.ISO_8859_1)).results()
                    .collect(Collectors.toMap(line -> line.group("archive"), line -> line.group("digest")));
            if (digests.containsKey(archive)) {
                return fetch.download(logFactory, url(release + archive), digests.get(archive));
            }
            Files.deleteIfExists(list);
        }
        if (digests.isEmpty()) {
            throw new DownloadFailedException("nodejs.org answered with something else than the digests of Node " + version);
        }
        throw new IllegalArgumentException("Node " + version + " was not published for " + platform(version));
    }
    /** the archive's content, without the one directory that a release or a package is packed in */
    public static void unpack(Path archive, Path target) throws IOException {
        FileUtils.forceMkdir(target.toFile());
        run(List.of("tar", "-xzf", archive.toString(), "-C", target.toString(), "--strip-components=1"));
    }
    /**
     * The exit code of a process that ends by itself, waited for on the calling thread. {@link Process#onExit} completes
     * on the common pool, and a parallel stream blocks that whole pool on the sidecar's lock while one of its threads
     * unpacks the sidecar's Node: a wait for it under that lock never ended.
     */
    public static int exitCode(Process process) {
        try {
            return process.waitFor();
        } catch (InterruptedException err) {
            /** thrown while something closes, it is only suppressed by the first failure, and the flag alone tells then that the run was stopped */
            Thread.currentThread().interrupt();
            return ExceptionUtils.wrapAndThrow(err);
        }
    }
    public static URL url(String address) throws IOException {
        return URI.create(address).toURL();
    }
    /**
     * A process of codiqo's own, without the {@code NODE_OPTIONS} a CI sets for the project's tools. An option this Node
     * does not know, or a module to be loaded first by a path that leads nowhere from here, would end it as it starts, and
     * the run with it, whatever the commit.
     */
    public static ProcessBuilder process(List<String> command) {
        ProcessBuilder toReturn = new ProcessBuilder(command);
        toReturn.environment().remove("NODE_OPTIONS");
        return toReturn;
    }
    private static void run(List<String> command) throws IOException {
        Process process = process(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = exitCode(process);
        if (exit != 0) {
            throw new IOException(command + " exited with " + exit + ": " + output);
        }
    }
    /** a query no host reads: the download cache names a file by the end of its URL, and every list of a kind has the same name */
    private static URL url(String address, String parameter, String value) throws IOException {
        QueryStringEncoder toReturn = new QueryStringEncoder(address);
        toReturn.addParam(parameter, value);
        return url(toReturn.toString());
    }
    /** the system and the processor a release runs on here, as npm packages of native programs are named after them too */
    public static String platform(String version) {
        int major = Integer.parseInt(StringUtils.substringBefore(version, '.'));
        boolean arm = ArchUtils.getProcessor().isAarch64();
        if (SystemUtils.IS_OS_MAC) {
            return BooleanUtils.and(new boolean[] { arm, major >= FIRST_DARWIN_ARM64_MAJOR }) ? "darwin-arm64" : "darwin-x64";
        }
        return arm ? "linux-arm64" : "linux-x64";
    }
}
