package io.codiqo.util;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.io.input.ProxyInputStream;
import org.apache.commons.lang3.time.StopWatch;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.hash.HashCode;
import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class Fetch implements Closeable {
    public static final Path CACHE = FileSystems.getDefault().getPath(System.getProperty("user.home"), ".cache", "fetch");
    private static final String PART_PREFIX = "download";
    static {
        try {
            Files.createDirectories(CACHE);
        } catch (IOException err) {
            throw new ExceptionInInitializerError(err);
        }
    }

    private final OkHttpClient http;
    private final Path cacheDir;

    public Fetch(RunArgs args) {
        this(args, CACHE);
    }
    /** a cache of the test's own, so that a test neither reads nor fills the runner's */
    @VisibleForTesting
    public Fetch(RunArgs args, Path cacheDir) {
        this.cacheDir = Objects.requireNonNull(cacheDir);

        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(args.getMaxRequests());
        dispatcher.setMaxRequestsPerHost(args.getMaxRequestsPerHost());

        OkHttpClient.Builder ok = new OkHttpClient.Builder();
        ok.connectTimeout(args.getConnectTimeout());
        ok.readTimeout(args.getReadTimeout());
        ok.dispatcher(dispatcher);
        this.http = ok.build();
    }
    public Path download(LogFactory logFactory, URL url) throws IOException {
        return transfer(logFactory, url, Optional.empty());
    }
    public Path download(LogFactory logFactory, URL url, String sha256) throws IOException {
        return download(logFactory, url, HashCode.fromString(sha256));
    }
    /** @param digest the file's SHA-256 or SHA-512, which its length tells apart */
    public Path download(LogFactory logFactory, URL url, HashCode digest) throws IOException {
        return transfer(logFactory, url, Optional.of(digest));
    }
    @Override
    public void close() throws IOException {
        if (Objects.nonNull(http)) {
            try {
                ExecutorService service = http.dispatcher().executorService();
                service.shutdown();
            } finally {
                http.connectionPool().evictAll();
                if (Objects.nonNull(http.cache())) {
                    try (okhttp3.Cache _ = http.cache()) {

                    }
                }
            }
        }
    }
    private Path transfer(LogFactory logFactory, URL url, Optional<HashCode> digest) throws IOException {
        String external = url.toExternalForm();
        String fileName = external.substring(external.lastIndexOf('/') + 1);
        Path cached = cacheDir.resolve(fileName);
        Request request = new Request.Builder().url(url).build();

        if (Files.exists(cached)) {
            boolean intact = true;
            if (digest.isPresent()) {
                intact = digest.get().equals(digestOf(cached, digest.get()));
            }
            if (intact) {
                return cached;
            }
            /**
             * Only the digest's bytes run, wherever they came from: a cached copy that differs (replaced, or written by
             * something other than this class) is deleted and downloaded again, since the cache is only a copy of the
             * release, and keeping it would fail every run on that runner or run a file nobody checked.
             */
            logFactory.getLogger(Fetch.class).warn("cached %s does not match its digest %s; downloading it again from %s", cached, digest.get(), url);
            Files.delete(cached);
        }

        /**
         * Only what the download host can fix is a DownloadFailedException, which halts nothing: the request, its status
         * and reading the body. Writing the cache (a full or read-only disk) stays an IOException and halts the project,
         * since every later run on that runner would fail the same way and nobody would be told.
         */
        StopWatch stopWatch = StopWatch.createStarted();
        /** a killed run leaves its part behind, and nothing else would ever take it out of a cache that CI saves and restores */
        FileUtils.listFiles(cacheDir.toFile(), FileFilterUtils.and(
                FileFilterUtils.prefixFileFilter(PART_PREFIX),
                FileFilterUtils.ageFileFilter(Date.from(Instant.now().minus(Duration.ofDays(1))))), null).forEach(FileUtils::deleteQuietly);
        /** a name of its own: two runs on one machine fetch the same file at once, and sharing one they mix their bytes or move it from under each other */
        Path temp = Files.createTempFile(cacheDir, PART_PREFIX, ".tmp");
        try (Response response = execute(request)) {
            if (response.isSuccessful()) {
                try (InputStream in = new HostStream(response.body().byteStream(), url); OutputStream out = Files.newOutputStream(temp)) {
                    IOUtils.copy(in, out);
                }
                if (digest.isPresent()) {
                    requireDigest(temp, digest.get(), url);
                }
                Files.move(temp, cached, StandardCopyOption.ATOMIC_MOVE);
                stopWatch.stop();

                logFactory.getLogger(Fetch.class).info("download from: %s to: %s took: %s", url, cached, stopWatch);

                return cached;
            }

            /**
             * The status in the words of Maven's resolver, which the GitHub Action searches a failed commit's log for: it waits
             * out a 429 and tries the commit once more, where it fails at once on any other wording.
             */
            throw new DownloadFailedException("failed to download from: " + url + ", status code: " + response.code());
        } finally {
            Files.deleteIfExists(temp);
        }
    }
    private Response execute(Request request) throws DownloadFailedException {
        try {
            return http.newCall(request).execute();
        } catch (IOException err) {
            throw new DownloadFailedException("failed to download from: " + request.url(), err);
        }
    }
    /**
     * A file whose digest differs is a failed download: it never enters the cache, the run stops and stores nothing, and
     * the next run downloads it again. Whether the host served a damaged or a replaced file, running it is never right.
     */
    private static void requireDigest(Path file, HashCode digest, URL url) throws IOException {
        HashCode actual = digestOf(file, digest);
        if (digest.equals(actual)) {
            return;
        }
        Files.delete(file);
        throw new DownloadFailedException(url + " served a file whose digest is " + actual + ", not " + digest);
    }
    private static HashCode digestOf(Path file, HashCode expected) throws IOException {
        HashFunction function = expected.bits() == Hashing.sha512().bits() ? Hashing.sha512() : Hashing.sha256();
        return com.google.common.io.Files.asByteSource(file.toFile()).hash(function);
    }
    /** the response body: a read that fails is the download host's (a reset or cut stream), never the runner's */
    private static final class HostStream extends ProxyInputStream {
        private final URL url;

        private HostStream(InputStream in, URL url) {
            super(in);
            this.url = url;
        }
        @Override
        protected void handleIOException(IOException err) throws IOException {
            throw new DownloadFailedException("failed to download from: " + url, err);
        }
    }
}
