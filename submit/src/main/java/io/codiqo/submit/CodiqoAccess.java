package io.codiqo.submit;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;

import org.apache.commons.lang3.BooleanUtils;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.api.CommitIndexApi;
import io.codiqo.submit.auth.CodiqoApiClients;
import io.codiqo.submit.auth.CodiqoCredential;

/**
 * Where a run finds Codiqo, as whom, and whether its source may leave: the one way a Maven goal, a Gradle task and a Node
 * command reach it. Each of them keeps how it reads its own settings and how it logs in, since only a Maven goal may open a
 * browser, and hands over {@code codiqo.sourceHidden} as the text it was given. Read by each on its own, Maven's
 * {@code Boolean} parameter took {@code yes}, a misspelt {@code ture} and the blank a CI passes for a variable it lost for
 * false, and the run sent the source code of a project that hides it, without a word.
 */
public final class CodiqoAccess {
    private final String apiUrl;
    private final String resourceUrl;
    private final Callable<CodiqoCredential> credentialSource;
    private final Optional<String> sourceHidden;
    private final Optional<String> sourceHashKey;
    private final Log log;

    /**
     * @param credentialSource asked when the first call to Codiqo needs it, not before
     * @param sourceHidden the switch as it was written, empty only when nobody gave it
     * @param sourceHashKey the key itself, which only a run that hides its source needs. The caller reads an {@code env:VAR},
     *        since Gradle's daemon has done it by now: read a second time here, a key that starts with {@code env:} would
     *        be taken for a variable
     */
    public CodiqoAccess(
            String apiUrl,
            String resourceUrl,
            Callable<CodiqoCredential> credentialSource,
            Optional<String> sourceHidden,
            Optional<String> sourceHashKey,
            Log log) {
        this.apiUrl = Objects.requireNonNull(apiUrl);
        this.resourceUrl = Objects.requireNonNull(resourceUrl);
        this.credentialSource = Objects.requireNonNull(credentialSource);
        this.sourceHidden = Objects.requireNonNull(sourceHidden);
        this.sourceHashKey = Objects.requireNonNull(sourceHashKey);
        this.log = Objects.requireNonNull(log);
    }
    /**
     * Codiqo for one project. A {@code codiqo.sourceHidden} that says neither true nor false is refused here, as is a run
     * that hides its source without a key, so make the server before anything is sent or paid for.
     */
    public CodiqoServer server(RunArgs args, String projectCode) {
        boolean hidden = hidesSource().orElseThrow(() -> new IllegalArgumentException(
                String.format("codiqo.sourceHidden='%s' is not true or false: give it one of them, or leave it out", sourceHidden.orElseThrow())));
        return new HttpCodiqoServer(
                apiUrl,
                resourceUrl,
                credentialSource,
                args.getConnectTimeout().toSeconds(),
                args.getReadTimeout().toSeconds(),
                projectCode,
                SourceHiding.of(hidden, sourceHashKey),
                log);
    }
    /**
     * Halts the project for a run that died without doing it ({@link ProjectHalts#halt}). It needs no hash key, and it takes
     * a switch it cannot read for a hidden project's: refused, the halt would be lost and the next scheduled run would pay
     * for the same commit's review again, while a hidden halt only lacks the log behind its reason.
     */
    public boolean halt(RunArgs args, String projectCode, String commitSha, String reason, String detail) throws Exception {
        Optional<Boolean> hidden = hidesSource();
        if (hidden.isEmpty()) {
            log.warn("codiqo.sourceHidden='%s' is not true or false: the project is halted as one that hides its source, without the run's log", sourceHidden.orElseThrow());
        }

        CommitIndexApi client = new CommitIndexApi(CodiqoApiClients.newApiClient(
                apiUrl,
                credentialSource.call(),
                args.getConnectTimeout().toSeconds(),
                args.getReadTimeout().toSeconds()));
        return ProjectHalts.halt(log, client, apiUrl, projectCode, commitSha, reason, detail, hidden.orElse(true));
    }
    /** empty for a text that says neither, a blank one included; commons-lang3 reads yes/no and on/off too, as for every setting */
    private Optional<Boolean> hidesSource() {
        return Optional.ofNullable(BooleanUtils.toBooleanObject(sourceHidden.orElse(Boolean.FALSE.toString()).strip()));
    }
}
