package io.codiqo.core.typescript;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.CharUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.node.NodeDistributions;
import io.codiqo.util.Fetch;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Node process that reads TypeScript for the analysis ({@code main.cjs}): one request line, one answer line, one at
 * a time. The compiler exists only as a JavaScript library, so its syntax tree and its references are asked for here
 * rather than parsed a second way in Java.
 */
public class Sidecar implements Closeable {
    private static final List<String> SCRIPTS = List.of("main.cjs", "units.cjs", "project.cjs", "navigation.cjs");
    /**
     * Writes ASCII, every other character escaped: the line reader of Node 24 and newer ends a line at a LINE SEPARATOR and
     * at a PARAGRAPH SEPARATOR as well, so a source that holds one would cut its request in two and end the run.
     */
    private static final JsonMapper JSON = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();

    /** holds what the process runs and writes, and is deleted when it ends */
    private final Path directory;
    private final File errors;
    private final Process process;
    private final BufferedWriter requests;
    private final BufferedReader answers;

    @VisibleForTesting
    public Sidecar(Path directory, Path node, Path typescript) throws IOException {
        this.directory = Objects.requireNonNull(directory);
        for (String script : SCRIPTS) {
            try (InputStream in = Objects.requireNonNull(Sidecar.class.getResourceAsStream("/io/codiqo/typescript/" + script), script)) {
                Files.copy(in, directory.resolve(script));
            }
        }

        errors = directory.resolve("errors.log").toFile();
        process = NodeDistributions.process(List.of(
                node.toString(),
                "--max-old-space-size=" + RunArgs.TYPESCRIPT_HEAP_MB,
                "--stack-size=" + RunArgs.TYPESCRIPT_STACK_KB,
                directory.resolve("main.cjs").toString(),
                typescript.toString()))
                .directory(directory.toFile())
                .redirectError(errors)
                .start();
        requests = process.outputWriter(StandardCharsets.UTF_8);
        answers = process.inputReader(StandardCharsets.UTF_8);
    }
    public synchronized <T> List<T> ask(String method, Object params, Class<T> element) throws IOException {
        return JSON.convertValue(ask(method, params), listOf(element));
    }
    public synchronized JsonNode ask(String method, Object params) throws IOException {
        requests.write(JSON.writeValueAsString(Map.of("method", method, "params", params)));
        requests.write(CharUtils.LF);
        requests.flush();

        String line = answers.readLine();
        if (Objects.isNull(line)) {
            throw new IOException("the TypeScript reader ended while answering " + method + ": " + Files.readString(errors.toPath(), StandardCharsets.UTF_8));
        }
        JsonNode answer = JSON.readTree(line);
        if (answer.has("error")) {
            throw new IOException("the TypeScript reader could not answer " + method + ": " + answer.get("error").asString());
        }
        return answer.get("result");
    }
    @Override
    public void close() throws IOException {
        process.destroy();
        try {
            NodeDistributions.exitCode(process);
        } finally {
            FileUtils.deleteDirectory(directory.toFile());
        }
    }
    /** with a Node and a TypeScript of its own */
    public static Sidecar start(LogFactory logFactory, Fetch fetch) throws IOException {
        Path directory = Files.createTempDirectory("codiqo-typescript");
        try {
            return new Sidecar(directory, node(directory, logFactory, fetch), typescript(directory, logFactory, fetch));
        } catch (Exception err) {
            /** the caller gets nothing to close, so a full disk would keep the half copy that filled it */
            FileUtils.deleteQuietly(directory.toFile());
            throw err;
        }
    }
    /** what {@link #start} unpacks */
    public static void download(LogFactory logFactory, Fetch fetch) throws IOException {
        NodeDistributions.download(RunArgs.ANALYSIS_NODE_VERSION, logFactory, fetch);
        downloadTypescript(logFactory, fetch);
    }
    /** codiqo's own Node, never the project's: an old commit's Node may not run the compiler */
    @VisibleForTesting
    public static Path node(Path directory, LogFactory logFactory, Fetch fetch) throws IOException {
        return new NodeDistributions(logFactory, fetch, directory).install(RunArgs.ANALYSIS_NODE_VERSION).resolve("bin").resolve("node");
    }
    @VisibleForTesting
    public static Path typescript(Path directory, LogFactory logFactory, Fetch fetch) throws IOException {
        Path toReturn = directory.resolve("typescript");
        NodeDistributions.unpack(downloadTypescript(logFactory, fetch), toReturn);
        return toReturn.resolve("lib").resolve("typescript.js");
    }
    private static Path downloadTypescript(LogFactory logFactory, Fetch fetch) throws IOException {
        URL url = NodeDistributions.url("https://registry.npmjs.org/typescript/-/typescript-" + RunArgs.TYPESCRIPT_VERSION + ".tgz");
        return fetch.download(logFactory, url, RunArgs.TYPESCRIPT_SHA256);
    }
    private static JavaType listOf(Class<?> element) {
        return JSON.getTypeFactory().constructCollectionType(Lists.newArrayList().getClass(), element);
    }
}
