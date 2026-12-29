package io.codiqo.node;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.ArchUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;

import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.hash.Hashing;
import com.google.common.io.MoreFiles;

import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.DownloadFailedException;
import io.codiqo.util.Fetch;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Node releases as nodejs.org publishes them, each unpacked once into the runner's cache. A version stays available
 * there after its line has ended, so a commit of any age gets the Node its project pinned.
 */
@RequiredArgsConstructor
public class NodeDistributions {
    private static final Path UNPACKED = Fetch.CACHE.resolve("unpacked");
    /** taken off as a whole: a version has dots too, and 11.1.0 cut to 11.1 would be served for 11.1.3 */
    private static final Pattern ARCHIVE_SUFFIX = Pattern.compile("\\.(tar\\.gz|tgz)$");
    /** the first two bytes of every gzip file */
    private static final byte[] GZIP = { 0x1f, (byte) 0x8b };
    private static final Pattern DIGEST_LINE = Pattern.compile("(?m)^\\p{XDigit}{64}\\s");
    private static final int HASH_LENGTH = 16;
    private static final String DIST = "https://nodejs.org/dist/";
    /** the first major published for Apple silicon; older ones run as x64 */
    private static final int FIRST_DARWIN_ARM64_MAJOR = 16;

    private final LogFactory logFactory;
    private final Fetch fetch;

    /** the release's directory, holding {@code bin/node} and the npm it ships with */
    public Path install(String version) throws IOException {
        String name = "node-v" + version + "-" + platform(version);
        String archive = name + ".tar.gz";
        /** the query keeps one release's digests apart from another's: the download cache names a file by the end of its URL */
        Path digests = fetch.download(logFactory, url(DIST + "v" + version + "/SHASUMS256.txt?v=" + version));
        if (BooleanUtils.negate(DIGEST_LINE.matcher(Files.readString(digests, StandardCharsets.ISO_8859_1)).find())) {
            Files.deleteIfExists(digests);
            throw new DownloadFailedException("nodejs.org answered with something else than the digests of Node " + version);
        }
        String sha256 = Files.readAllLines(digests, StandardCharsets.UTF_8).stream()
                .map(line -> Splitter.on(CharMatcher.whitespace()).omitEmptyStrings().splitToList(line))
                .filter(line -> line.contains(archive))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Node " + version + " was not published for " + platform(version)))
                .iterator().next();
        return unpack(fetch.download(logFactory, url(DIST + "v" + version + "/" + archive), sha256)).resolve(name);
    }
    /** a version missing from the day's copy may have been released since that was read, so the list is then read anew */
    public boolean isReleased(String version) throws IOException {
        for (boolean fresh : new boolean[] { false, true }) {
            for (JsonNode release : published(DIST + "index.json", fresh)) {
                if (release.get("version").asString().equals("v" + version)) {
                    return true;
                }
            }
        }
        return false;
    }
    /**
     * A published list of releases.
     *
     * @param fresh whether to ask the host now; otherwise the copy the day's first run read is good enough
     */
    public JsonNode published(String address, boolean fresh) throws IOException {
        Path file = fetch.download(logFactory, url(address + (fresh ? "?at=" + System.currentTimeMillis() : "?day=" + LocalDate.now())));
        try {
            JsonNode toReturn = JsonMapper.shared().readTree(file.toFile());
            if (fresh) {
                Files.deleteIfExists(file);
            }
            return toReturn;
        } catch (JacksonException err) {
            /** a host in trouble can answer with a page and status 200, and kept, the page would fail every run of the day */
            Files.deleteIfExists(file);
            throw new DownloadFailedException(address + " answered with something else than JSON", err);
        }
    }
    /** the versions released by the end of the day, newest first */
    public List<Release> releasedBy(LocalDate day) throws IOException {
        List<Release> toReturn = Lists.newArrayList();
        for (JsonNode release : published(DIST + "index.json", false)) {
            LocalDate released = LocalDate.parse(release.get("date").asString());
            if (BooleanUtils.negate(released.isAfter(day))) {
                JsonNode lts = release.get("lts");
                toReturn.add(new Release(StringUtils.removeStart(release.get("version").asString(), "v"), released, lts.isString() ? lts.asString() : StringUtils.EMPTY));
            }
        }
        toReturn.sort(Comparator.comparing(Release::getReleased).reversed());
        return toReturn;
    }
    /** the archive's content, unpacked beside its final place and moved, so a run killed while unpacking leaves no half */
    public static Path unpack(Path archive) throws IOException {
        requireArchive(archive);
        /** named by its content too: a damaged copy unpacked earlier would otherwise run in place of the one just checked */
        String content = MoreFiles.asByteSource(archive).hash(Hashing.sha256()).toString().substring(0, HASH_LENGTH);
        Path target = UNPACKED.resolve(ARCHIVE_SUFFIX.matcher(archive.getFileName().toString()).replaceFirst("-" + content));
        if (Files.isDirectory(target)) {
            return target;
        }
        FileUtils.forceMkdir(UNPACKED.toFile());
        Path staging = Files.createTempDirectory(UNPACKED, "unpacking");
        run(staging.toFile(), List.of("tar", "xzf", archive.toString()));
        if (Files.isDirectory(target)) {
            FileUtils.deleteDirectory(staging.toFile());
        } else {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        }
        return target;
    }
    /** a host in trouble can answer with a page and status 200: an outage, whatever digest a commit pins for the archive */
    public static Path requireArchive(Path downloaded) throws IOException {
        try (InputStream in = Files.newInputStream(downloaded)) {
            if (Arrays.equals(in.readNBytes(GZIP.length), GZIP)) {
                return downloaded;
            }
        }
        Files.deleteIfExists(downloaded);
        throw new DownloadFailedException(downloaded.getFileName() + " was downloaded, but is no archive");
    }
    public static URL url(String address) throws IOException {
        return URI.create(address).toURL();
    }
    private static String platform(String version) {
        int major = Integer.parseInt(StringUtils.substringBefore(version, '.'));
        boolean arm = ArchUtils.getProcessor().isAarch64();
        if (SystemUtils.IS_OS_MAC) {
            return BooleanUtils.and(new boolean[] { arm, major >= FIRST_DARWIN_ARM64_MAJOR }) ? "darwin-arm64" : "darwin-x64";
        }
        return arm ? "linux-arm64" : "linux-x64";
    }
    private static void run(File directory, List<String> command) throws IOException {
        Process process = new ProcessBuilder(command).directory(directory).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.onExit().join().exitValue();
        if (exit != 0) {
            throw new IOException(command + " exited with " + exit + ": " + output);
        }
    }
}
