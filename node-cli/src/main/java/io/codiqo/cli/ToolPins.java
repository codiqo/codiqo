package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import lombok.Value;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.dataformat.toml.TomlMapper;

/**
 * The Node and the package manager a checked-out commit asks for, each as the project wrote it (a version or a range),
 * with the file that said so. The version files come before {@code engines}: they name what the authors ran, while
 * {@code engines} is often a floor nobody uses.
 */
@Value
public class ToolPins {
    /** the shared files mise looks for in a project, one that overrides another before it */
    private static final List<String> MISE_FILES = List.of(
            ".mise.toml", "mise.toml", "mise/config.toml", ".mise/config.toml", ".config/mise.toml", ".config/mise/mise.toml", ".config/mise/config.toml");
    private static final List<String> NODE_VERSION_FILES = List.of(".nvmrc", ".node-version");
    /** pnpm writes {@code lockfileVersion: '9.0'}, npm {@code "lockfileVersion": 3} */
    private static final Pattern LOCKFILE_VERSION = Pattern.compile("\\blockfileVersion['\"]?:\\s*['\"]?(\\d+)");
    /** as Corepack writes it: {@code pnpm@9.1.0+sha512.1fa3} */
    private static final Pattern PACKAGE_MANAGER = Pattern.compile("(?<name>npm|pnpm|yarn)@(?<version>[^+]+)(?:\\+(?<digest>.+))?");
    private static final String ANY = "*";

    Optional<Pin> node;
    Pin packageManager;
    /** all the manifest writes behind the package manager's version, meant to be its archive's digest: {@code sha512.<hexadecimal>} */
    Optional<String> packageManagerDigest;
    /** the range outside of which the package manager installs nothing for this project */
    String packageManagerEngines;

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
        Optional<String> digest = declared.matches() ? Optional.ofNullable(declared.group("digest")) : Optional.empty();

        Pin packageManager = packageManager(workTree, manifest);
        String manager = packageManager.getTool();
        /** pnpm and Yarn refuse a project whose engines name another release of them, npm only warns */
        String engines = "npm".equals(manager) ? ANY : manifest.path("engines").path(manager).asString(ANY);

        return new ToolPins(node(workTree, manifest), packageManager, digest, engines);
    }
    private static Optional<Pin> node(File workTree, JsonNode manifest) throws IOException {
        Optional<Pin> mise = mise(workTree, "node");
        if (mise.isPresent()) {
            return mise;
        }
        for (String file : NODE_VERSION_FILES) {
            /** nvm takes a line apart from its comment, and passes over one that holds nothing else */
            Optional<String> version = text(workTree, file).flatMap(content -> content.lines()
                    .map(line -> StringUtils.substringBefore(line, '#').strip())
                    .filter(StringUtils::isNotEmpty)
                    .findFirst());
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
            return new Pin(declared.group("name"), declared.group("version"), "package.json packageManager");
        }

        Pin unpinned;
        Optional<String> pnpmLock = text(workTree, "pnpm-lock.yaml");
        if (pnpmLock.isPresent()) {
            unpinned = new Pin("pnpm", pnpmRange(lockfileVersion(pnpmLock.get())), "pnpm-lock.yaml");
        } else if (new File(workTree, "yarn.lock").isFile()) {
            unpinned = new Pin("yarn", "^1", "yarn.lock");
        } else {
            /** a project with both files is installed from the first one */
            Optional<String> npmLock = text(workTree, "npm-shrinkwrap.json");
            if (npmLock.isEmpty()) {
                npmLock = text(workTree, "package-lock.json");
            }
            unpinned = new Pin("npm", npmRange(lockfileVersion(npmLock.orElse(StringUtils.EMPTY))), "the Node release");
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
    /** a frozen install came with npm 5.7, and none before 7 reads the third format, which Node 14 and older do not carry */
    private static String npmRange(int lockfileVersion) {
        return lockfileVersion < 3 ? ">=5.7" : ">=7";
    }
    /** the version of the lockfile's format, or 0 when it names none */
    private static int lockfileVersion(String lockfile) {
        Matcher version = LOCKFILE_VERSION.matcher(lockfile);
        return version.find() ? Integer.parseInt(version.group(1)) : 0;
    }
    /**
     * A tool mise installs, under its own name or that of what it comes from ({@code "npm:pnpm" = "9.1.0"}). Its version
     * can stand in a table beside other options, and of several versions the first one runs.
     */
    private static Optional<Pin> mise(File workTree, String tool) throws IOException {
        for (String file : MISE_FILES) {
            JsonNode tools;
            try {
                tools = TomlMapper.shared().readTree(text(workTree, file).orElse(StringUtils.EMPTY)).path("tools");
            } catch (JacksonException err) {
                throw new IllegalArgumentException("the commit's " + file + " is not valid TOML, so mise can install no tool from it", err);
            }
            Optional<Pin> pin = Stream.of(tool, "core:" + tool, "npm:" + tool)
                    .map(tools::path)
                    .flatMap(asked -> asked.isArray() ? asked.valueStream().limit(1) : Stream.of(asked))
                    .flatMap(asked -> written(asked.isObject() ? asked.path("version") : asked, tool, file).stream())
                    .findFirst();
            if (pin.isPresent()) {
                return pin;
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
            String toReturn = FileUtils.readFileToString(file, StandardCharsets.UTF_8);
            /**
             * Windows PowerShell's redirect writes UTF-16, which has a NUL beside every character. No tool reads such a
             * file here either, so it is the commit's own mistake; a version with a NUL in it cannot be handed to a
             * process, which would halt the project.
             */
            if (toReturn.indexOf(CharUtils.NUL) >= 0) {
                throw new IllegalArgumentException("the commit's " + name + " is not UTF-8");
            }
            return Optional.of(toReturn);
        }
        return Optional.empty();
    }

    /** a tool, the version or range written for it, and where it was written */
    public static final class Pin extends ImmutableTriple<String, String, String> {
        private static final long serialVersionUID = 1L;

        public Pin(String tool, String version, String source) {
            super(tool, version, source);
        }
        public String getTool() {
            return getLeft();
        }
        public String getVersion() {
            return getMiddle();
        }
        public String getSource() {
            return getRight();
        }
        @Override
        public String toString() {
            return getTool() + " " + getVersion() + " (" + getSource() + ")";
        }
    }
}
