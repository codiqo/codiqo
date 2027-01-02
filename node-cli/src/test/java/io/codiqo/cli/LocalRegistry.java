package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.Maps;
import com.google.common.hash.HashCode;
import com.google.common.hash.Hashing;
import com.google.common.io.BaseEncoding;
import com.google.common.io.MoreFiles;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.node.NodeDistributions;
import io.codiqo.util.Fetch;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** nodejs.org and the npm registry, with one release of Node, which codiqo runs on as well, and the packages a test publishes */
final class LocalRegistry extends Fetch {
    static final String NODE = RunArgs.ANALYSIS_NODE_VERSION;

    private final Path root;
    private final Map<String, String> lists = Maps.newHashMap();
    private final Map<String, Path> archives = Maps.newHashMap();
    private final Map<String, ObjectNode> packages = Maps.newHashMap();

    /** @param node the shell script that is run in Node's place, but for the start that only asks for its version */
    LocalRegistry(Path root, String node) throws IOException {
        super(new RunArgs());
        this.root = Files.createDirectories(root);

        String name = "node-v" + NODE + "-" + NodeDistributions.platform(NODE) + ".tar.gz";
        Path archive = archive(name, Map.of("bin/node", "#!/bin/sh\n[ \"$1\" = --version ] && exit\n" + node, "lib/node_modules/npm/package.json", "{\"version\": \"10.7.0\"}"));
        archives.put("https://nodejs.org/dist/v" + NODE + "/" + name, archive);
        lists.put("https://nodejs.org/dist/index.json", "[{\"version\": \"v" + NODE + "\", \"date\": \"2024-05-15\", \"lts\": false}]");
        lists.put("https://nodejs.org/dist/v" + NODE + "/SHASUMS256.txt", MoreFiles.asByteSource(archive).hash(Hashing.sha256()) + "  " + name + "\n");
    }
    void publish(String name, String version, String manifest, String file) throws IOException {
        String address = "https://registry.npmjs.org/" + name + "/-/" + FilenameUtils.getName(name) + "-" + version + ".tgz";
        Path archive = archive(FilenameUtils.getName(address), Map.of(file, StringUtils.EMPTY));
        archives.put(address, archive);

        ObjectNode release = (ObjectNode) JsonMapper.shared().readTree(manifest);
        release.put("version", version);
        String digest = BaseEncoding.base64().encode(MoreFiles.asByteSource(archive).hash(Hashing.sha512()).asBytes());
        release.putObject("dist").put("tarball", address).put("integrity", "sha512-" + digest);

        ObjectNode releases = packages.computeIfAbsent(name, _ -> JsonMapper.shared().createObjectNode());
        releases.withObjectProperty("versions").set(version, release);
        lists.put("https://registry.npmjs.org/" + name, releases.toString());
    }
    @Override
    public Path download(LogFactory logFactory, URL url) throws IOException {
        return Files.writeString(Files.createTempFile(root, "list", ".txt"), lists.get(StringUtils.substringBefore(url.toString(), "?")));
    }
    @Override
    public Path download(LogFactory logFactory, URL url, HashCode digest) throws IOException {
        Path toReturn = archives.get(url.toString());
        assertEquals(digest, MoreFiles.asByteSource(toReturn).hash(digest.bits() == 512 ? Hashing.sha512() : Hashing.sha256()));
        return toReturn;
    }
    private Path archive(String name, Map<String, String> files) throws IOException {
        Path packed = Files.createTempDirectory(root, "packed");
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path target = packed.resolve("package").resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue());
            assertTrue(target.toFile().setExecutable(true));
        }
        Path toReturn = root.resolve(name);
        assertEquals(0, new ProcessBuilder("tar", "-czf", toReturn.toString(), "-C", packed.toString(), "package").start().onExit().join().exitValue());
        return toReturn;
    }
}
