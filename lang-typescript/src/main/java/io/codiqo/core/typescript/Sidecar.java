package io.codiqo.core.typescript;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.EOFException;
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
import java.util.Optional;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.node.NodeDistributions;
import io.codiqo.util.Fetch;
import tools.jackson.core.JacksonException;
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

    /**
     * The questions whose answer the process keeps for later ones: the open program for {@code navigate} and
     * {@code callers}, the chosen units for {@code tokens}. One started in its place is asked them again; a method of
     * {@code main.cjs} that keeps something has to be named here, or the questions after a restart fail.
     */
    private static final Set<String> KEPT = Set.of("open", "sharing");

    /** holds what the process runs and writes, and is deleted when it ends */
    private final Path directory;
    private final File errors;
    private final List<String> command;
    private final Log log;
    private volatile Process process;
    private boolean closed;
    private BufferedWriter requests;
    private BufferedReader answers;
    /** the last of each of {@link #KEPT} the process answered, in the order they were asked */
    private final Map<String, Object> kept = Maps.newLinkedHashMap();

    @VisibleForTesting
    public Sidecar(Path directory, Path node, Path typescript, Log log) throws IOException {
        this.directory = Objects.requireNonNull(directory);
        this.log = Objects.requireNonNull(log);
        for (String script : SCRIPTS) {
            try (InputStream in = Objects.requireNonNull(Sidecar.class.getResourceAsStream("/io/codiqo/typescript/" + script), script)) {
                Files.copy(in, directory.resolve(script));
            }
        }

        errors = directory.resolve("errors.log").toFile();
        command = List.of(
                node.toString(),
                "--max-old-space-size=" + RunArgs.TYPESCRIPT_HEAP_MB,
                "--stack-size=" + RunArgs.TYPESCRIPT_STACK_KB,
                directory.resolve("main.cjs").toString(),
                typescript.toString());
        startProcess();
    }
    public synchronized <T> List<T> ask(String method, Object params, Class<T> element) throws IOException {
        return JSON.convertValue(ask(method, params), listOf(element));
    }
    /**
     * The analysis's question. A process that ended is started again for it: the review's agents ask the same one, so a
     * lookup that ran it out of memory would otherwise fail the analysis of a commit that can be analysed, and halt its
     * project. The question it ended on fails: asked again, it would end the next process as well.
     */
    public synchronized JsonNode ask(String method, Object params) throws IOException {
        if (hasEnded()) {
            log.warn("the TypeScript reader ended after its last answer, so the analysis starts it again");
            restart();
        }

        JsonNode toReturn = exchange(method, params);
        if (KEPT.contains(method)) {
            kept.put(method, params);
        }
        return toReturn;
    }
    /**
     * An agent's question, which never starts a process that ended. The review runs beside the package's build and tests,
     * which may rewrite tracked files until the checkout is restored: a program opened then would answer the analysis's
     * callers from files that are not the commit's.
     */
    public synchronized JsonNode lookUp(String method, Object params) throws IOException {
        if (hasEnded()) {
            throw new IOException("the TypeScript reader has ended");
        }
        return exchange(method, params);
    }
    /** the handle sees the process gone as soon as it is, {@link Process#isAlive} only once its own reaper has noticed */
    private boolean hasEnded() {
        return BooleanUtils.negate(process.toHandle().isAlive());
    }
    private void restart() throws IOException {
        startProcess();
        try {
            for (Map.Entry<String, Object> question : kept.entrySet()) {
                exchange(question.getKey(), question.getValue());
            }
        } catch (IOException | RuntimeException err) {
            /** left running, it would answer the next question without what it is missing */
            end(process);
            throw err;
        }
    }
    /** under the lock {@link #close} takes, or a process started while it closes would be one nobody ends */
    private void startProcess() throws IOException {
        synchronized (command) {
            if (closed) {
                throw new IOException("the TypeScript reader is closed");
            }
            process = NodeDistributions.process(command).directory(directory.toFile()).redirectError(errors).start();
        }
        requests = process.outputWriter(StandardCharsets.UTF_8);
        answers = process.inputReader(StandardCharsets.UTF_8);
    }
    private JsonNode exchange(String method, Object params) throws IOException {
        JsonNode answer;
        try {
            requests.write(JSON.writeValueAsString(Map.of("method", method, "params", params)));
            requests.write(CharUtils.LF);
            requests.flush();
            answer = JSON.readTree(Optional.ofNullable(answers.readLine()).orElseThrow(EOFException::new));
        } catch (IOException | JacksonException err) {
            /** it breaks off before it has ended, and the next question would take it for alive */
            end(process);
            throw new IOException("the TypeScript reader ended while answering " + method + ": " + Files.readString(errors.toPath(), StandardCharsets.UTF_8), err);
        }
        if (answer.has("error")) {
            throw new IOException("the TypeScript reader could not answer " + method + ": " + answer.get("error").asString());
        }
        return answer.get("result");
    }
    /** takes no lock a question holds, so closing ends the one still asked */
    @Override
    public void close() throws IOException {
        Process last;
        synchronized (command) {
            closed = true;
            last = process;
        }
        try {
            end(last);
        } finally {
            FileUtils.deleteDirectory(directory.toFile());
        }
    }
    private static void end(Process process) {
        process.destroy();
        NodeDistributions.exitCode(process);
    }
    /** with a Node and a TypeScript of its own */
    public static Sidecar start(LogFactory logFactory, Fetch fetch) throws IOException {
        Path directory = Files.createTempDirectory("codiqo-typescript");
        try {
            return new Sidecar(directory, node(directory, logFactory, fetch), typescript(directory, logFactory, fetch), logFactory.getLogger(Sidecar.class));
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
