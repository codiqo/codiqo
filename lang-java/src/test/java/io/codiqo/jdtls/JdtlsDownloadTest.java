package io.codiqo.jdtls;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.Fetch;

class JdtlsDownloadTest {
    private static final String PINNED_VERSION = "1.62.0";
    private static final String PINNED_ARCHIVE = "jdt-language-server-1.62.0-202610131109.tar.gz";

    /**
     * A version other than codiqo's mirrored build has no digest, so the archive the run resolved is taken from the cache
     * by its name: a runner whose download cache holds it (the action caches that directory) asks nothing of
     * download.eclipse.org.
     */
    @Test
    void aPinnedArchiveInTheCacheIsTheOneTheRunUses(@TempDir Path cache) throws Exception {
        RunArgs args = new RunArgs();
        args.setJdtlsVersion(PINNED_VERSION);
        args.setJdtlsArchiveName(PINNED_ARCHIVE);
        Path cached = Files.createFile(cache.resolve(PINNED_ARCHIVE));

        try (Fetch fetch = new Fetch(args, cache)) {
            assertEquals(cached, JdtlsDownload.archive(NoopLog.FACTORY, args, fetch));
        }
    }

    private static final class NoopLog implements Log {
        private static final LogFactory FACTORY = _ -> new NoopLog();

        @Override
        public boolean isLoggable(Level level) {
            return false;
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
        }
        @Override
        public int numErrors() {
            return 0;
        }
    }
}
