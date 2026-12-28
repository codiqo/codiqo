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
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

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
 * its CI resolved it then. Resolved today instead, {@code >=18} would build a two-year-old commit on a Node its
 * dependencies never ran on.
 */
@Value
public class Toolchain {
    private static final Pattern EXACT = Pattern.compile("v?(\\d+\\.\\d+\\.\\d+)");
    private static final String LTS_PREFIX = "lts/";
    private static final String REGISTRY = "https://registry.npmjs.org/";

    String nodeVersion;
    Path nodeBin;
    String packageManager;
    String packageManagerVersion;
    /** starts the package manager; its shim directory is on the path too, since a project's scripts call it by name */
    List<String> packageManagerCommand;
    Map<String, String> environment;

    /** @param directory where the shims of this run are written */
    public static Toolchain install(ToolPins pins, LocalDate committed, File directory, LogFactory logFactory, Fetch fetch) throws IOException {
        NodeDistributions distributions = new NodeDistributions(logFactory, fetch);
        String nodeVersion = nodeVersion(pins, committed, distributions);
        Path nodeBin = distributions.install(nodeVersion).resolve("bin");
        String node = nodeBin.resolve("node").toString();

        String manager = pins.getPackageManager().getTool();
        String managerVersion = StringUtils.EMPTY;
        List<String> command = List.of(node, nodeBin.resolveSibling("lib/node_modules/npm/bin/npm-cli.js").toString());
        if (BooleanUtils.negate("npm".equals(manager))) {
            managerVersion = managerVersion(pins, committed, distributions, logFactory, fetch);
            Path unpacked = NodeDistributions.unpack(fetch.download(logFactory, NodeDistributions.url(REGISTRY + manager + "/-/" + manager + "-" + managerVersion + ".tgz")));
            command = List.of(node, entryPoint(unpacked, manager).toString());
        }

        File shims = new File(directory, "bin");
        FileUtils.forceMkdir(shims);
        File shim = new File(shims, manager);
        Files.writeString(shim.toPath(), "#!/bin/sh\nexec \"" + command.getFirst() + "\" \"" + command.getLast() + "\" \"$@\"\n", StandardCharsets.UTF_8);
        if (BooleanUtils.negate(shim.setExecutable(true))) {
            throw new IOException("could not make " + shim + " executable");
        }

        return new Toolchain(nodeVersion, nodeBin, manager, managerVersion, command, Map.of(
                "PATH", shims + File.pathSeparator + nodeBin + File.pathSeparator + System.getenv("PATH"),
                "CI", "true",
                /** a git hook installed into the analysis clone would run on nothing, and its installer can fail there */
                "HUSKY", "0"));
    }
    private static String nodeVersion(ToolPins pins, LocalDate committed, NodeDistributions distributions) throws IOException {
        String asked = pins.getNode().map(ToolPins.Pin::getVersion).orElse(LTS_PREFIX + "*");
        var exact = EXACT.matcher(asked);
        if (exact.matches()) {
            return exact.group(1);
        }

        List<Release> released = distributions.releasedBy(committed);
        if (Strings.CI.startsWith(asked, LTS_PREFIX)) {
            String line = asked.substring(LTS_PREFIX.length());
            return released.stream()
                    .filter(release -> "*".equals(line) ? StringUtils.isNotEmpty(release.getLts()) : line.equalsIgnoreCase(release.getLts()))
                    .findFirst()
                    .orElseThrow(() -> new IOException("no Node release matched " + asked + " by " + committed))
                    .getVersion();
        }
        /** the long-term-support lines first: an open range such as {@code >=18} also admits the current line, which few projects ran on */
        List<String> supported = released.stream().filter(release -> StringUtils.isNotEmpty(release.getLts())).map(Release::getVersion).toList();
        Optional<String> newest = newestIn(distributions, supported, asked);
        if (newest.isEmpty()) {
            newest = newestIn(distributions, released.stream().map(Release::getVersion).toList(), asked);
        }
        return newest.orElseThrow(() -> new IOException("no Node release satisfied " + asked + " by " + committed));
    }
    private static String managerVersion(ToolPins pins, LocalDate committed, NodeDistributions distributions, LogFactory logFactory, Fetch fetch) throws IOException {
        ToolPins.Pin pin = pins.getPackageManager();
        var exact = EXACT.matcher(pin.getVersion());
        if (exact.matches()) {
            return exact.group(1);
        }

        Path published = fetch.download(logFactory, NodeDistributions.url(REGISTRY + pin.getTool() + "?day=" + LocalDate.now()));
        List<String> released = Lists.newArrayList();
        for (Map.Entry<String, JsonNode> version : JsonMapper.shared().readTree(published.toFile()).get("time").properties()) {
            boolean inTime = BooleanUtils.negate(LocalDate.parse(StringUtils.substringBefore(version.getValue().asString(), 'T')).isAfter(committed));
            if (BooleanUtils.and(new boolean[] { inTime, EXACT.matcher(version.getKey()).matches() })) {
                released.add(version.getKey());
            }
        }
        return newestIn(distributions, released, pin.getVersion()).orElseThrow(() -> new IOException("no release satisfied " + pin + " by " + committed));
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
        return Optional.of(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).filter(StringUtils::isNotEmpty);
    }
    /** the script the package names as its command, which moved between releases ({@code pnpm.cjs}, {@code pnpm.mjs}) */
    private static Path entryPoint(Path unpacked, String manager) throws IOException {
        try (var children = Files.list(unpacked)) {
            Path root = children.findFirst().orElseThrow(() -> new IOException("empty package: " + unpacked));
            JsonNode bin = JsonMapper.shared().readTree(root.resolve("package.json").toFile()).get("bin");
            return root.resolve(bin.isString() ? bin.asString() : bin.get(manager).asString()).normalize();
        }
    }
}
