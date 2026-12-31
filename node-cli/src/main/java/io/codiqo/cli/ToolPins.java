package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;

import lombok.Value;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

/**
 * The Node and the package manager a checked-out commit asks for, each as the project wrote it (a version or a range),
 * with the file that said so. The version files come before {@code engines}: they name what the authors ran, while
 * {@code engines} is often a floor nobody uses.
 */
@Value
public class ToolPins {
    private static final List<String> MISE_FILES = List.of("mise.toml", ".mise.toml");
    private static final List<String> NODE_VERSION_FILES = List.of(".nvmrc", ".node-version");
    private static final Pattern LOCKFILE_VERSION = Pattern.compile("(?m)^lockfileVersion:\\s*['\"]?(\\d+)");
    private static final Pattern PACKAGE_MANAGER = Pattern.compile("(npm|pnpm|yarn)@([^+]+)(?:\\+(sha\\d+\\.\\p{XDigit}+))?.*");

    Optional<Pin> node;
    Pin packageManager;
    /** the digest of the package manager's archive, when the manifest states it: {@code sha512.<hexadecimal>} */
    Optional<String> packageManagerDigest;

    public static ToolPins read(File workTree) throws IOException {
        JsonNode manifest = MissingNode.getInstance();
        File manifestFile = new File(workTree, "package.json");
        if (manifestFile.isFile()) {
            try {
                manifest = JsonMapper.shared().readTree(manifestFile);
            } catch (JacksonException err) {
                throw new IllegalArgumentException("the commit's package.json is not valid JSON, so no package manager can install it", err);
            }
        }
        Matcher declared = PACKAGE_MANAGER.matcher(manifest.path("packageManager").asString(StringUtils.EMPTY));
        return new ToolPins(node(workTree, manifest), packageManager(workTree, manifest), declared.matches() ? Optional.ofNullable(declared.group(3)) : Optional.empty());
    }
    private static Optional<Pin> node(File workTree, JsonNode manifest) throws IOException {
        Optional<Pin> mise = mise(workTree, "node");
        if (mise.isPresent()) {
            return mise;
        }
        for (String file : NODE_VERSION_FILES) {
            Optional<String> version = text(workTree, file).map(String::strip).filter(StringUtils::isNotEmpty);
            if (version.isPresent()) {
                return Optional.of(new Pin("node", version.get(), file));
            }
        }
        Matcher asdf = Pattern.compile("(?m)^node(?:js)?\\s+(\\S+)").matcher(text(workTree, ".tool-versions").orElse(StringUtils.EMPTY));
        if (asdf.find()) {
            return Optional.of(new Pin("node", asdf.group(1), ".tool-versions"));
        }
        return ofManifest(manifest, "runtime", "node").or(() -> written(manifest.at("/engines/node"), "node", "package.json engines"));
    }
    /**
     * The one {@code packageManager} names with its version, or else the one that wrote the lockfile, which no other can
     * install from, in the version the project pins for it.
     */
    private static Pin packageManager(File workTree, JsonNode manifest) throws IOException {
        Matcher declared = PACKAGE_MANAGER.matcher(manifest.path("packageManager").asString(StringUtils.EMPTY));
        if (declared.matches()) {
            return new Pin(declared.group(1), declared.group(2), "package.json packageManager");
        }

        Pin unpinned = new Pin("npm", StringUtils.EMPTY, "the Node release");
        Optional<String> pnpmLock = text(workTree, "pnpm-lock.yaml");
        if (pnpmLock.isPresent()) {
            Matcher version = LOCKFILE_VERSION.matcher(pnpmLock.get());
            unpinned = new Pin("pnpm", pnpmRange(version.find() ? Integer.parseInt(version.group(1)) : 0), "pnpm-lock.yaml");
        } else if (new File(workTree, "yarn.lock").isFile()) {
            unpinned = new Pin("yarn", "^1", "yarn.lock");
        }

        String manager = unpinned.getTool();
        /** {@code latest} pins nothing, and the newest one of all may no longer read the lockfile */
        return mise(workTree, manager).filter(pin -> BooleanUtils.negate("latest".equals(pin.getVersion())))
                .or(() -> ofManifest(manifest, "packageManager", manager))
                .orElse(unpinned);
    }
    /** the pnpm lines that read a lockfile version without rewriting it, which a frozen install refuses to do */
    private static String pnpmRange(int lockfileVersion) {
        return switch (lockfileVersion) {
            /** the first of these were written years before pnpm 7 was released, the last pnpm that reads them */
            case 5 -> "<8";
            case 6 -> "^8";
            default -> ">=9";
        };
    }
    /** a tool mise installs, under its own name or as an npm package ({@code "npm:pnpm" = "9.1.0"}) */
    private static Optional<Pin> mise(File workTree, String tool) throws IOException {
        Pattern written = Pattern.compile("(?m)^\\s*\"?(?:npm:)?" + tool + "\"?\\s*=\\s*[\"']([^\"']+)[\"']");
        for (String file : MISE_FILES) {
            Matcher version = written.matcher(text(workTree, file).orElse(StringUtils.EMPTY));
            if (version.find()) {
                return Optional.of(new Pin(tool, version.group(1), file));
            }
        }
        return Optional.empty();
    }
    /** a tool as the manifest pins it for Volta, or as {@code devEngines} asks for it, alone or in a list of tools of its kind */
    private static Optional<Pin> ofManifest(JsonNode manifest, String kind, String tool) {
        JsonNode asked = manifest.path("devEngines").path(kind);
        return written(manifest.path("volta").path(tool), tool, "package.json volta")
                .or(() -> (asked.isArray() ? asked.valueStream() : Stream.of(asked))
                        .filter(engine -> tool.equals(engine.path("name").asString(StringUtils.EMPTY)))
                        .findFirst()
                        .flatMap(engine -> written(engine.path("version"), tool, "package.json devEngines")));
    }
    private static Optional<Pin> written(JsonNode value, String tool, String source) {
        return value.isString() ? Optional.of(new Pin(tool, value.asString(), source)) : Optional.empty();
    }
    private static Optional<String> text(File workTree, String name) throws IOException {
        File file = new File(workTree, name);
        if (file.isFile()) {
            byte[] content = Files.readAllBytes(file.toPath());
            String toReturn = new String(content, StandardCharsets.UTF_8);
            /**
             * Windows PowerShell's redirect writes UTF-16, which no tool reads here either: the commit's own mistake,
             * and no unreadable file of codiqo's. Without a byte order mark such a file is valid UTF-8 with a NUL beside
             * every character, and a version holding one cannot be handed to a process, which would halt the project.
             */
            if (BooleanUtils.or(new boolean[] { toReturn.indexOf(CharUtils.NUL) >= 0, BooleanUtils.negate(Arrays.equals(toReturn.getBytes(StandardCharsets.UTF_8), content)) })) {
                throw new IllegalArgumentException("the commit's " + name + " is not UTF-8");
            }
            return Optional.of(toReturn);
        }
        return Optional.empty();
    }

    /** a tool, the version or range written for it, and where it was written */
    @Value
    public static class Pin {
        String tool;
        String version;
        String source;

        @Override
        public String toString() {
            return tool + " " + version + " (" + source + ")";
        }
    }
}
