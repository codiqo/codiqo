package io.codiqo.jdtls;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.util.Fetch;
import lombok.experimental.UtilityClass;

@UtilityClass
public class JdtlsDownload {
    /**
     * The language-server archive the run resolved. Codiqo's mirrored build is checked against its digest before it
     * enters the cache: codiqo serves it from a release of its own, and a damaged or replaced file there must never run.
     */
    public Path archive(LogFactory logFactory, RunArgs args, Fetch fetch) throws IOException {
        Optional<String> sha256 = args.jdtlsArchiveSha256();
        if (sha256.isPresent()) {
            return fetch.download(logFactory, args.jdtlsArchiveUrl(), sha256.get());
        }
        return fetch.download(logFactory, args.jdtlsArchiveUrl());
    }
}
