package io.codiqo.core.typescript;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.CharUtils;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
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
    private static final JsonMapper JSON = JsonMapper.shared();

    private final Path directory;
    private final File errors;
    private final Process process;
    private final BufferedWriter requests;
    private final BufferedReader answers;

    public Sidecar(Path node, Path typescript) throws IOException {
        directory = Files.createTempDirectory("codiqo-typescript");
        for (String script : SCRIPTS) {
            try (InputStream in = Objects.requireNonNull(Sidecar.class.getResourceAsStream("/io/codiqo/typescript/" + script), script)) {
                Files.copy(in, directory.resolve(script));
            }
        }

        errors = directory.resolve("errors.log").toFile();
        process = new ProcessBuilder(
                node.toString(),
                "--max-old-space-size=" + RunArgs.TYPESCRIPT_HEAP_MB,
                directory.resolve("main.cjs").toString(),
                typescript.toString())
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
        process.onExit().join();
        FileUtils.deleteDirectory(directory.toFile());
    }
    private static JavaType listOf(Class<?> element) {
        return JSON.getTypeFactory().constructCollectionType(Lists.newArrayList().getClass(), element);
    }
}
