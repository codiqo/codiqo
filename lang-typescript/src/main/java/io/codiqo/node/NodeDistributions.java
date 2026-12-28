package io.codiqo.node;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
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

import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.Fetch;
import lombok.RequiredArgsConstructor;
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
        String sha256 = Files.readAllLines(digests, StandardCharsets.UTF_8).stream()
                .map(line -> Splitter.on(CharMatcher.whitespace()).omitEmptyStrings().splitToList(line))
                .filter(line -> line.contains(archive))
                .findFirst()
                .orElseThrow(() -> new IOException("Node " + version + " was not published for " + platform(version)))
                .iterator().next();
        return unpack(fetch.download(logFactory, url(DIST + "v" + version + "/" + archive), sha256)).resolve(name);
    }
    /** the versions released by the end of the day, newest first */
    public List<Release> releasedBy(LocalDate day) throws IOException {
        Path index = fetch.download(logFactory, url(DIST + "index.json?day=" + LocalDate.now()));
        List<Release> toReturn = Lists.newArrayList();
        for (JsonNode release : JsonMapper.shared().readTree(index.toFile())) {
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
        Path target = UNPACKED.resolve(ARCHIVE_SUFFIX.matcher(archive.getFileName().toString()).replaceFirst(StringUtils.EMPTY));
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
