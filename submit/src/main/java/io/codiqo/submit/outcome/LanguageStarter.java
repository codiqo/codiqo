package io.codiqo.submit.outcome;

import java.io.Closeable;
import java.io.IOException;
import java.util.function.Supplier;

import com.google.common.base.Suppliers;

import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.util.Fetch;

/** Starts the language processors that analyse the checked-out commit, and downloads their language servers. */
@FunctionalInterface
public interface LanguageStarter {
    /**
     * Codiqo's registered languages. Their language servers download through one {@link Fetch}, which stays open until
     * the run has closed the language processors: a server they start later downloads through it too.
     */
    LanguageStarter LOCAL = (args, logFactory) -> {
        Fetch fetch = new Fetch(args);
        /**
         * Made on the first call, inside the run's own try block, so a registry that fails to start still has the Fetch
         * closed, as it was when the run created both itself.
         */
        Supplier<LanguageProcessors> processors = Suppliers.memoize(() -> new DefaultLanguageProcessors(logFactory, args, fetch));
        return new Languages() {
            @Override
            public LanguageProcessors processors() {
                return processors.get();
            }
            @Override
            public void download() throws IOException {
                DefaultLanguageProcessors.downloadRuntime(logFactory, args, fetch);
            }
            @Override
            public void close() throws IOException {
                fetch.close();
            }
        };
    };

    Languages start(RunArgs args, LogFactory logFactory) throws IOException;

    /** What a run makes its language processors with, closed once the run has closed them. */
    interface Languages extends Closeable {
        /** the one registry of this run, the same on every call: a second registry would start servers nothing closes */
        LanguageProcessors processors();
        /** the language servers, downloaded before the review starts, so a download that fails costs no review */
        void download() throws IOException;
    }
}
