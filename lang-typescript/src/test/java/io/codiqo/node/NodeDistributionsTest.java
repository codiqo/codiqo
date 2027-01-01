package io.codiqo.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.UndeclaredThrowableException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;
import com.google.common.collect.Queues;
import com.google.common.hash.HashCode;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.DownloadFailedException;
import io.codiqo.util.Fetch;

class NodeDistributionsTest {
    private static final String VERSION = "22.2.0";
    private static final String ARCHIVE = "node-v" + VERSION + "-" + NodeDistributions.platform(VERSION) + ".tar.gz";
    private static final String DIGEST = StringUtils.repeat('a', 64);
    private static final String DIGESTS = StringUtils.repeat('b', 64) + "  node-v22.2.0.tar.gz\n" + DIGEST + "  " + ARCHIVE + "\n";

    private static final LogFactory UNUSED = type -> {
        throw new AssertionError(type);
    };

    @TempDir
    private Path root;

    @Test
    void aReleaseIsCheckedAgainstTheDigestOfItsOwnArchive() throws IOException {
        try (Served served = new Served(DIGESTS)) {
            NodeDistributions.download(VERSION, UNUSED, served);

            assertEquals(List.of(DIGEST), served.checked);
        }
    }
    /** a copy cut in the middle of the line has the archive's name on no line, and kept, it would fail every run on that runner */
    @Test
    void aDamagedCopyOfTheDigestsIsReadAnew() throws IOException {
        try (Served served = new Served(DIGESTS.substring(0, DIGESTS.length() - 12), DIGESTS)) {
            NodeDistributions.download(VERSION, UNUSED, served);

            assertEquals(List.of(DIGEST), served.checked);
        }
    }
    @Test
    void aReleaseThatWasNotPublishedForThisMachineIsTheCommitsMistake() throws IOException {
        String others = StringUtils.repeat('b', 64) + "  node-v22.2.0-aix-ppc64.tar.gz\n";
        try (Served served = new Served(others, others)) {
            assertThrows(IllegalArgumentException.class, () -> NodeDistributions.download(VERSION, UNUSED, served));
        }
    }
    @Test
    void aPageServedInsteadOfTheDigestsIsAnOutage() throws IOException {
        String page = "<html>Temporary shutdown</html>";
        try (Served served = new Served(page, page)) {
            assertThrows(DownloadFailedException.class, () -> NodeDistributions.download(VERSION, UNUSED, served));
        }
    }
    /**
     * The threads of a parallel stream, which are those of the common pool, all wait for the sidecar while one thread
     * unpacks the Node it runs on. Waiting for tar through anything that needs a thread of that pool never ends.
     */
    @Test
    void anArchiveIsUnpackedWhileTheWholeCommonPoolWaits() throws Exception {
        Path packed = Files.createDirectories(root.resolve("packed/release"));
        Files.writeString(packed.resolve("node"), "a program");
        Path archive = root.resolve("release.tgz");
        assertEquals(0, new ProcessBuilder("tar", "-czf", archive.toString(), "-C", packed.getParent().toString(), "release").start().waitFor());

        Object sidecar = new Object();
        CountDownLatch waiting = new CountDownLatch(ForkJoinPool.getCommonPoolParallelism());
        synchronized (sidecar) {
            for (int thread = 0; thread < ForkJoinPool.getCommonPoolParallelism(); thread++) {
                ForkJoinPool.commonPool().execute(() -> {
                    waiting.countDown();
                    synchronized (sidecar) {
                        waiting.countDown();
                    }
                });
            }
            waiting.await();

            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> NodeDistributions.unpack(archive, root.resolve("unpacked")));
        }

        assertEquals("a program", Files.readString(root.resolve("unpacked/node")));
    }
    @Test
    void aReleaseThatDoesNotStartOnThisMachineIsRefused() throws Exception {
        publish("echo libatomic.so.1: cannot open shared object file\nexit 127");

        try (Served served = new Served(DIGESTS)) {
            NodeDistributions distributions = new NodeDistributions(UNUSED, served, root);

            IOException refused = assertThrows(IOException.class, () -> distributions.install(VERSION));
            assertEquals("[" + root.resolve("node-" + VERSION + "/bin/node") + ", --version] exited with 127: libatomic.so.1: cannot open shared object file\n", refused.getMessage());
        }
    }
    /** the build's surefire configuration sets an option no Node knows, as a CI's option can be unknown to the Node of an older commit */
    @Test
    void anOptionACiSetForTheProjectsToolsDoesNotKeepAReleaseFromStarting() throws Exception {
        assertEquals("--no-such-option", System.getenv("NODE_OPTIONS"));
        publish("echo \"$NODE_OPTIONS is not allowed in NODE_OPTIONS\"\ntest -z \"$NODE_OPTIONS\"");

        try (Served served = new Served(DIGESTS)) {
            assertEquals(root.resolve("node-" + VERSION), new NodeDistributions(UNUSED, served, root).install(VERSION));
        }
    }
    /** what waits here can be closing after a failure, which its own exception would only be suppressed by */
    @Test
    void anInterruptIsStillSeenOnceTheWaitForAProcessEnded() throws IOException {
        Process process = new ProcessBuilder("sleep", "60").start();
        try {
            Thread.currentThread().interrupt();

            assertThrows(UndeclaredThrowableException.class, () -> NodeDistributions.exitCode(process));
        } finally {
            process.destroyForcibly();
            assertTrue(Thread.interrupted());
        }
    }
    @Test
    void aListOfReleasesIsReadAnewEachTime() throws IOException {
        try (Served served = new Served("[]", "[{\"version\": \"v22.2.0\"}]")) {
            NodeDistributions distributions = new NodeDistributions(UNUSED, served, root);

            assertFalse(distributions.isReleased(VERSION));
            assertTrue(distributions.isReleased(VERSION));
            assertEquals(0, FileUtils.sizeOfDirectory(root.toFile()), "and no copy is kept");
        }
    }
    /** the release's archive, with a shell script in Node's place */
    private void publish(String script) throws Exception {
        Path node = Files.createDirectories(root.resolve("packed/release/bin")).resolve("node");
        Files.writeString(node, "#!/bin/sh\n" + script + "\n");
        assertTrue(node.toFile().setExecutable(true));
        assertEquals(0, new ProcessBuilder("tar", "-czf", root.resolve(ARCHIVE).toString(), "-C", root.resolve("packed").toString(), "release").start().waitFor());
    }

    /** nodejs.org, which answers with the next list each time it is asked for one that is not in the cache */
    private final class Served extends Fetch {
        private final Queue<String> lists;
        private final List<String> checked = Lists.newArrayList();

        private Served(String... lists) {
            super(new RunArgs());
            this.lists = Queues.newArrayDeque(List.of(lists));
        }
        @Override
        public Path download(LogFactory logFactory, URL url) throws IOException {
            Path cached = root.resolve("SHASUMS256.txt");
            return Files.exists(cached) ? cached : Files.writeString(cached, lists.remove());
        }
        @Override
        public Path download(LogFactory logFactory, URL url, HashCode digest) throws IOException {
            assertEquals("https://nodejs.org/dist/v" + VERSION + "/" + ARCHIVE, url.toString());
            checked.add(digest.toString());
            return root.resolve(ARCHIVE);
        }
    }
}
