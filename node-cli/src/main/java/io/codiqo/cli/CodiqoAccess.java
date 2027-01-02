package io.codiqo.cli;

import java.io.IOException;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.api.CommitIndexApi;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.HttpCodiqoServer;
import io.codiqo.submit.ProjectHalts;
import io.codiqo.submit.SourceHiding;
import io.codiqo.submit.auth.CodiqoApiClients;
import io.codiqo.submit.auth.CodiqoCredential;
import io.codiqo.submit.auth.CodiqoCredentials;
import io.codiqo.util.Env;

/** Where a command finds Codiqo, as whom, and whether source may leave: what both plugins take beside the run's settings. */
public final class CodiqoAccess {
    private static final String ERR_NO_CREDENTIAL = "no codiqo.apiKey given and no browser login stored; "
            + "pass codiqo.apiKey=env:CODIQO_API_KEY, or run the Codiqo Maven plugin's login goal once on this machine";

    private final String apiUrl;
    private final String authUrl;
    private final String resourceUrl;
    private final String apiKey;
    private final boolean sourceHidden;
    private final Optional<String> sourceHashKey;

    public CodiqoAccess(Arguments arguments) {
        apiUrl = arguments.take("codiqo.apiUrl").orElse(RunArgs.DEFAULT_API_URL);
        authUrl = arguments.take("codiqo.authUrl").orElse(RunArgs.DEFAULT_AUTH_URL);
        resourceUrl = arguments.take("codiqo.resourceUrl").orElse(RunArgs.DEFAULT_RESOURCE_URL);
        apiKey = arguments.take("codiqo.apiKey").orElse(StringUtils.EMPTY);
        sourceHidden = arguments.flag("codiqo.sourceHidden");
        sourceHashKey = arguments.take("codiqo.sourceHashKey");
    }
    public CodiqoServer server(RunArgs args, String projectCode, Log log) {
        return new HttpCodiqoServer(
                apiUrl,
                resourceUrl,
                () -> credential(log),
                args.getConnectTimeout().toSeconds(),
                args.getReadTimeout().toSeconds(),
                projectCode,
                SourceHiding.of(sourceHidden, sourceHashKey.flatMap(Env::resolve)),
                log);
    }
    /** needs no hash key, so a hidden-source run whose key could not be read is halted too ({@link ProjectHalts#halt}) */
    public boolean halt(RunArgs args, String projectCode, String commit, String reason, String detail, Log log) throws IOException {
        CommitIndexApi client = new CommitIndexApi(CodiqoApiClients.newApiClient(apiUrl, credential(log), args.getConnectTimeout().toSeconds(), args.getReadTimeout().toSeconds()));
        return ProjectHalts.halt(log, client, apiUrl, projectCode, commit, reason, detail, sourceHidden);
    }
    /** never the browser itself: a CI has nobody at its terminal */
    private CodiqoCredential credential(Log log) throws IOException {
        return CodiqoCredentials.resolve(apiKey, authUrl, resourceUrl, false, log).orElseThrow(() -> new IOException(ERR_NO_CREDENTIAL));
    }
}
