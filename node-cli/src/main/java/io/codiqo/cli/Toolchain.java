package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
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
import com.google.common.collect.Maps;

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
 * its CI resolved it then: of Node the newest with long-term support, as long as the range admits one, and of a package
 * manager the newest that runs on that Node. Resolved today instead, {@code >=18} would build a two-year-old commit on a
 * Node its dependencies never ran on.
 */
@Value
public class Toolchain {
    /** one release and no range: {@code 22.1.0}, {@code v22.1.0} or {@code 7.0.0-rc.1} */
    private static final Pattern EXACT = Pattern.compile("v?(\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?)");
    /** {@code lts/iron} for one line and {@code lts/*} for the newest, also written {@code lts-iron} and {@code lts} */
    private static final Pattern LTS = Pattern.compile("(?i)lts(?:[/-](.+))?");
    /** the names nvm, mise and setup-node have for the newest release, whether its line has long-term support or not */
    private static final Set<String> NEWEST = Set.of("node", "stable", "latest", "current");
    private static final String REGISTRY = "https://registry.npmjs.org/";
    private static final String ANY = "*";
    /** picks among versions, each with the Node releases it runs on, by the rules of the semver package inside every npm */
    private static final String NEWEST_IN = """
            const semver = require(process.argv[1])
            const { versions, range, node, engines } = JSON.parse(require('fs').readFileSync(0, 'utf8'))
            const admitted = (version) => semver.satisfies(version, engines, { includePrerelease: true })
            const usable = Object.keys(versions).filter((version) => semver.satisfies(node, versions[version]) && admitted(version))
            process.stdout.write(semver.maxSatisfying(usable, range) ?? '')
            """;

    String nodeVersion;
    String packageManager;
    String packageManagerVersion;
    /** starts the package manager; its shim directory is on the path too, since a project's scripts call it by name */
    List<String> packageManagerCommand;
    Map<String, String> environment;

    /**
     * @param directory where the tools of this run are unpacked and its shims are written
     * @throws IllegalArgumentException when no such Node or package manager was released, or it is not the one pinned:
     *         the commit's own mistake, which no later run cures, unlike a failed download
     */
    public static Toolchain install(ToolPins pins, LocalDate committed, File directory, LogFactory logFactory, Fetch fetch) throws IOException {
        NodeDistributions distributions = new NodeDistributions(logFactory, fetch, directory.toPath());
        String nodeVersion = nodeVersion(pins, committed, distributions);
        Path nodeBin = distributions.install(nodeVersion).resolve("bin");

        String manager = pins.getPackageManager().getTool();
        /** the npm the Node release carries, as on the author's machine, unless the commit asks for another or pins an archive */
        Path npm = nodeBin.resolveSibling("lib/node_modules/npm");
        String npmVersion = JsonMapper.shared().readTree(npm.resolve("package.json").toFile()).get("version").asString();
        boolean carried = BooleanUtils.and(new boolean[] { "npm".equals(manager), pins.getPackageManagerDigest().isEmpty() })
                && newestIn(distributions, List.of(npmVersion), pins.getPackageManager().getVersion()).isPresent();
        String managerVersion;
        Path script;
        if (carried) {
            managerVersion = npmVersion;
            script = npm.resolve("bin/npm-cli.js");
        } else {
            JsonNode release = managerRelease(pins, nodeVersion, committed, distributions);
            managerVersion = release.get("version").asString();
            script = unpack(release, pins, nodeVersion, directory.toPath().resolve("node_modules"), distributions);
        }
        List<String> command = List.of(nodeBin.resolve("node").toString(), script.toString());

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
    /**
     * Unpacks the package manager into the directory where npm would install it under its name: some releases of pnpm
     * look themselves up there, and since 12 it is a program in a package of its own, which its script looks up.
     *
     * @return the script that starts it
     */
    private static Path unpack(JsonNode release, ToolPins pins, String nodeVersion, Path packages, NodeDistributions distributions) throws IOException {
        String manager = pins.getPackageManager().getTool();
        Path archive = distributions.downloadPackage(release);
        if (pins.getPackageManagerDigest().isPresent()) {
            String pinned = pins.getPackageManagerDigest().get();
            if (BooleanUtils.negate(hasDigest(archive, pinned))) {
                throw new IllegalArgumentException("the commit pins " + pins.getPackageManager() + " with " + pinned + ", which is not the digest of its archive");
            }
        }
        Path unpacked = packages.resolve(manager);
        NodeDistributions.unpack(archive, unpacked);

        String program = "@pnpm/exe." + NodeDistributions.platform(nodeVersion);
        JsonNode programVersion = release.path("optionalDependencies").path(program);
        if (programVersion.isString()) {
            NodeDistributions.unpack(distributions.downloadPackage(release(program, programVersion.asString(), distributions)), packages.resolve(program));
            /** as Corepack starts it: the command the package names is an empty one, which its install script replaces with the program */
            return unpacked.resolve("bin/pnpm.mjs");
        }
        return unpacked.resolve(release.get("bin").get(manager).asString()).normalize();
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
    /** the package manager's release as the registry describes it */
    @VisibleForTesting
    public static JsonNode managerRelease(ToolPins pins, String nodeVersion, LocalDate committed, NodeDistributions distributions) throws IOException {
        ToolPins.Pin pin = pins.getPackageManager();
        var exact = EXACT.matcher(pin.getVersion());
        if (exact.matches()) {
            return release(pin.getTool(), exact.group(1), distributions);
        }

        Map<String, String> released = Maps.newHashMap();
        JsonNode published = distributions.published(REGISTRY + pin.getTool());
        for (Map.Entry<String, JsonNode> version : published.get("versions").properties()) {
            LocalDate day = LocalDate.parse(StringUtils.substringBefore(published.get("time").get(version.getKey()).asString(), 'T'));
            if (BooleanUtils.negate(day.isAfter(committed))) {
                released.put(version.getKey(), version.getValue().at("/engines/node").asString(ANY));
            }
        }
        String engines = pins.getPackageManagerEngines();
        return newestIn(distributions, released, pin.getVersion(), nodeVersion, engines)
                .map(published.get("versions")::get)
                .orElseThrow(() -> new IllegalArgumentException(
                        "no release satisfied " + pin + " and the project's engines (" + engines + ") by " + committed + " and runs on Node " + nodeVersion));
    }
    private static JsonNode release(String name, String version, NodeDistributions distributions) throws IOException {
        JsonNode toReturn = distributions.published(REGISTRY + name).get("versions").path(version);
        if (toReturn.isObject()) {
            return toReturn;
        }
        throw new IllegalArgumentException(name + " " + version + " was never published as a package of that name");
    }
    /**
     * @param pinned the algorithm and the hexadecimal digest, as Corepack writes them behind the version
     * @throws IllegalArgumentException when no such algorithm exists
     */
    @VisibleForTesting
    public static boolean hasDigest(Path archive, String pinned) throws IOException {
        return new DigestUtils("SHA-" + StringUtils.substringBetween(pinned, "sha", ".")).digestAsHex(archive).equalsIgnoreCase(StringUtils.substringAfter(pinned, "."));
    }
    private static Optional<String> newestIn(NodeDistributions distributions, List<String> versions, String range) throws IOException {
        return newestIn(distributions, Maps.toMap(versions, _ -> ANY), range, RunArgs.ANALYSIS_NODE_VERSION, ANY);
    }
    /**
     * The newest version that both ranges admit and that runs on the Node.
     *
     * @param versions each with the range of Node releases it runs on
     */
    private static Optional<String> newestIn(NodeDistributions distributions, Map<String, String> versions, String range, String nodeVersion, String engines) throws IOException {
        Path node = distributions.install(RunArgs.ANALYSIS_NODE_VERSION);
        Process process = NodeDistributions.process(List.of(
                node.resolve("bin/node").toString(),
                "-e",
                NEWEST_IN,
                node.resolve("lib/node_modules/npm/node_modules/semver").toString())).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var in = process.getOutputStream()) {
            in.write(JsonMapper.shared().writeValueAsBytes(Map.of("versions", versions, "range", range, "node", nodeVersion, "engines", engines)));
        }
        String newest = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = NodeDistributions.exitCode(process);
        if (exit != 0) {
            throw new IOException("choosing a release for " + range + " failed: node exited with " + exit);
        }
        return Optional.of(newest).filter(StringUtils::isNotEmpty);
    }
}
