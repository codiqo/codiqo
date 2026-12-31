package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.node.NodeDistributions;
import io.codiqo.node.Release;
import io.codiqo.util.Fetch;
import lombok.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Node and the package manager a commit is installed and tested with. An exact pin is taken as it is; a range or no
 * pin at all becomes the newest version that had been released when the commit was made, as the author's machine and
 * its CI resolved it then, and of Node the newest with long-term support, as long as the range admits one. Resolved
 * today instead, {@code >=18} would build a two-year-old commit on a Node its dependencies never ran on.
 */
@Value
public class Toolchain {
    private static final Pattern EXACT = Pattern.compile("v?(\\d+\\.\\d+\\.\\d+)");
    /** {@code lts/iron} for one line and {@code lts/*} for the newest, also written {@code lts-iron} and {@code lts} */
    private static final Pattern LTS = Pattern.compile("(?i)lts(?:[/-](.+))?");
    /** the names nvm, mise and setup-node have for the newest release, whether its line has long-term support or not */
    private static final Set<String> NEWEST = Set.of("node", "stable", "latest", "current");
    private static final String REGISTRY = "https://registry.npmjs.org/";

    String nodeVersion;
    String packageManager;
    String packageManagerVersion;
    /** starts the package manager; its shim directory is on the path too, since a project's scripts call it by name */
    List<String> packageManagerCommand;
    Map<String, String> environment;

    /**
     * @param directory where the shims of this run are written
     * @throws IllegalArgumentException when no such Node or package manager was released, or it is not the one pinned:
     *         the commit's own mistake, which no later run cures, unlike a failed download
     */
    public static Toolchain install(ToolPins pins, LocalDate committed, File directory, LogFactory logFactory, Fetch fetch) throws IOException {
        NodeDistributions distributions = new NodeDistributions(logFactory, fetch);
        String nodeVersion = nodeVersion(pins, committed, distributions);
        Path nodeBin = distributions.install(nodeVersion).resolve("bin");
        String node = nodeBin.resolve("node").toString();

        String manager = pins.getPackageManager().getTool();
        /** the npm the Node release carries, as on the author's machine, unless the commit asks for another or pins an archive */
        Path npm = nodeBin.resolveSibling("lib/node_modules/npm");
        List<String> command = List.of(node, npm.resolve("bin/npm-cli.js").toString());
        String managerVersion = manifest(npm).get("version").asString();
        boolean carried = BooleanUtils.and(new boolean[] { "npm".equals(manager), pins.getPackageManagerDigest().isEmpty() })
                && newestIn(distributions, List.of(managerVersion), pins.getPackageManager().getVersion()).isPresent();
        if (BooleanUtils.negate(carried)) {
            managerVersion = managerVersion(pins, committed, distributions);
            URL url = NodeDistributions.url(REGISTRY + manager + "/-/" + manager + "-" + managerVersion + ".tgz");
            Path archive = NodeDistributions.requireArchive(fetch.download(logFactory, url));
            if (pins.getPackageManagerDigest().isPresent()) {
                String pinned = pins.getPackageManagerDigest().get();
                if (BooleanUtils.negate(hasDigest(archive, pinned))) {
                    /** the cached copy may be damaged, and only one fresh from the registry can prove the pin wrong */
                    Files.deleteIfExists(archive);
                    archive = NodeDistributions.requireArchive(fetch.download(logFactory, url));
                }
                if (BooleanUtils.negate(hasDigest(archive, pinned))) {
                    throw new IllegalArgumentException(url + " is not the package manager the commit pins with " + pinned);
                }
            }
            Path unpacked = NodeDistributions.unpack(archive);
            command = List.of(node, entryPoint(unpacked, manager).toString());
        }

        File shims = new File(directory, "bin");
        FileUtils.forceMkdir(shims);
        File shim = new File(shims, manager);
        Files.writeString(shim.toPath(), "#!/bin/sh\nexec \"" + command.getFirst() + "\" \"" + command.getLast() + "\" \"$@\"\n", StandardCharsets.UTF_8);
        if (BooleanUtils.negate(shim.setExecutable(true))) {
            throw new IOException("could not make " + shim + " executable");
        }

        return new Toolchain(nodeVersion, manager, managerVersion, command, Map.of(
                "PATH", shims + File.pathSeparator + nodeBin + File.pathSeparator + System.getenv("PATH"),
                "CI", "true",
                /** a git hook installed into the analysis clone would run on nothing, and its installer can fail there */
                "HUSKY", "0"));
    }
    @VisibleForTesting
    public static String nodeVersion(ToolPins pins, LocalDate committed, NodeDistributions distributions) throws IOException {
        String asked = pins.getNode().map(ToolPins.Pin::getVersion).orElse("lts/*");
        var exact = EXACT.matcher(asked);
        if (exact.matches()) {
            /** asked for unseen, a version nobody published would look like an outage, and the commit would be tried again forever */
            if (distributions.isReleased(exact.group(1))) {
                return exact.group(1);
            }
            throw new IllegalArgumentException("Node " + asked + " was never released");
        }

        List<Release> released = distributions.releasedBy(committed);
        var lts = LTS.matcher(asked);
        if (lts.matches()) {
            String line = Optional.ofNullable(lts.group(1)).orElse("*");
            /** by version and not by day: an old line still gets patches after the newest line's last release */
            List<String> named = released.stream()
                    .filter(release -> "*".equals(line) ? StringUtils.isNotEmpty(release.getLts()) : line.equalsIgnoreCase(release.getLts()))
                    .map(Release::getVersion)
                    .toList();
            return newestIn(distributions, named, "*")
                    .orElseThrow(() -> new IllegalArgumentException("no Node release matched " + asked + " by " + committed));
        }
        List<String> all = released.stream().map(Release::getVersion).toList();
        if (NEWEST.contains(asked)) {
            return newestIn(distributions, all, "*").orElseThrow(() -> new IllegalArgumentException("no Node was released by " + committed));
        }
        /** the long-term-support lines first: an open range such as {@code >=18} also admits the current line, which few projects ran on */
        List<String> supported = released.stream().filter(release -> StringUtils.isNotEmpty(release.getLts())).map(Release::getVersion).toList();
        Optional<String> newest = newestIn(distributions, supported, asked);
        if (newest.isEmpty()) {
            newest = newestIn(distributions, all, asked);
        }
        return newest.orElseThrow(() -> new IllegalArgumentException("no Node release satisfied " + asked + " by " + committed));
    }
    private static String managerVersion(ToolPins pins, LocalDate committed, NodeDistributions distributions) throws IOException {
        ToolPins.Pin pin = pins.getPackageManager();
        var exact = EXACT.matcher(pin.getVersion());
        if (exact.matches()) {
            for (boolean fresh : new boolean[] { false, true }) {
                if (distributions.published(REGISTRY + pin.getTool(), fresh).get("versions").has(exact.group(1))) {
                    return exact.group(1);
                }
            }
            throw new IllegalArgumentException(pin + " was never published as a package of that name");
        }

        /** the times name withdrawn versions too, whose archive is gone */
        List<String> released = Lists.newArrayList();
        JsonNode published = distributions.published(REGISTRY + pin.getTool(), false);
        for (Map.Entry<String, JsonNode> version : published.get("time").properties()) {
            boolean inTime = BooleanUtils.negate(LocalDate.parse(StringUtils.substringBefore(version.getValue().asString(), 'T')).isAfter(committed));
            if (BooleanUtils.and(new boolean[] { inTime, published.get("versions").has(version.getKey()), EXACT.matcher(version.getKey()).matches() })) {
                released.add(version.getKey());
            }
        }
        return newestIn(distributions, released, pin.getVersion()).orElseThrow(() -> new IllegalArgumentException("no release satisfied " + pin + " by " + committed));
    }
    /**
     * @param pinned the algorithm and the hexadecimal digest, as Corepack writes them behind the version
     * @throws IllegalArgumentException when no such algorithm exists
     */
    @VisibleForTesting
    public static boolean hasDigest(Path archive, String pinned) throws IOException {
        return new DigestUtils("SHA-" + StringUtils.substringBetween(pinned, "sha", ".")).digestAsHex(archive).equalsIgnoreCase(StringUtils.substringAfter(pinned, "."));
    }
    /** npm's own range rules, from the semver package every Node release carries inside its npm */
    private static Optional<String> newestIn(NodeDistributions distributions, List<String> versions, String range) throws IOException {
        Path node = distributions.install(RunArgs.ANALYSIS_NODE_VERSION);
        Process process = new ProcessBuilder(
                node.resolve("bin/node").toString(),
                "-e",
                "const v=JSON.parse(require('fs').readFileSync(0,'utf8'));process.stdout.write(require(process.argv[1]).maxSatisfying(v,process.argv[2])??'')",
                node.resolve("lib/node_modules/npm/node_modules/semver").toString(),
                range).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var in = process.getOutputStream()) {
            in.write(JsonMapper.shared().writeValueAsBytes(versions));
        }
        String newest = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.onExit().join().exitValue();
        if (exit != 0) {
            throw new IOException("choosing a release for " + range + " failed: node exited with " + exit);
        }
        return Optional.of(newest).filter(StringUtils::isNotEmpty);
    }
    /** the script the package names as its command, which moved between releases ({@code pnpm.cjs}, {@code pnpm.mjs}) */
    private static Path entryPoint(Path unpacked, String manager) throws IOException {
        try (var children = Files.list(unpacked)) {
            Path root = children.findFirst().orElseThrow(() -> new IOException("empty package: " + unpacked));
            JsonNode bin = manifest(root).get("bin");
            return root.resolve(bin.isString() ? bin.asString() : bin.get(manager).asString()).normalize();
        }
    }
    private static JsonNode manifest(Path unpacked) {
        return JsonMapper.shared().readTree(unpacked.resolve("package.json").toFile());
    }
}
