package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.codiqo.util.DownloadFailedException;

/** The outputs are what the package managers print, with {@code &thinsp;} for the thin space that pnpm does. */
class RegistryFailureTest {
    private static final List<String> FAILED_SCRIPT_OF_PNPM = List.of(
            "[ELIFECYCLE] Command failed with exit code 1.", "&thinsp;ELIFECYCLE&thinsp; Command failed with exit code 1.", "&thinsp;ERROR&thinsp; Command failed with exit code 1.",
            "Error: ERR_PNPM_EXECUTOR_LIFECYCLE_SCRIPT_FAILED");

    @Test
    void aRegistryThatDidNotAnswerIsTriedAgain() {
        eachIsAnOutage("pnpm", """
                [ERR_PNPM_FETCH_503] GET https://registry.example.com/a.tgz: Service Unavailable - 503
                [ERR_PNPM_META_FETCH_FAIL] GET https://registry.example.com/a: fetch failed
                [ERROR] GET https://registry.example.com/a.tgz: Service Unavailable - 503
                [ERROR] fetch failed
                [23] The operation was aborted due to timeout
                &thinsp;ERR_PNPM_FETCH_503&thinsp; GET https://registry.example.com/a.tgz: Service Unavailable - 503
                &thinsp;ERR_PNPM_FETCH_TIMEOUT&thinsp; Tarball download timed out after 60000ms without data
                &thinsp;ERR_PNPM_BINARY_FETCH_FAIL&thinsp; Failed to download the runtime
                &thinsp;ERR_PNPM_NODE_SHASUMS_FETCH_FAIL&thinsp; Failed to fetch SHASUMS256.txt (https://nodejs.org/SHASUMS256.txt) to verify the Node.js download (status: 503)
                &thinsp;ECONNREFUSED&thinsp; request to http://127.0.0.1:9/a/-/a-1.3.0.tgz failed, reason: connect ECONNREFUSED 127.0.0.1:9
                &thinsp;ERROR&thinsp; Response timeout while trying to fetch https://registry.example.com/a (over 60000ms)
                &thinsp;ERROR&thinsp; fetch failed
                &thinsp;23&thinsp; The operation was aborted due to timeout
                """);
        eachIsAnOutage("yarn", """
                error Error: connect ECONNREFUSED 127.0.0.1:9
                error Error: read ECONNRESET
                error Error: write EPIPE
                error Error: getaddrinfo ENOTFOUND registry.example.com
                error Error: write EPROTO 80E287F601000000:error:0A00010B:SSL routines:tls_validate_record_header:wrong version number
                error Error: Client network socket disconnected before secure TLS connection was established
                error Error: https://registry.example.com/a.tgz: socket hang up
                error Error: https://registry.example.com/a.tgz: Request failed "503 Service Unavailable"
                error Error: https://registry.example.com/a.tgz: tunneling socket could not be established, statusCode=503
                error An unexpected error occurred: "https://registry.example.com/a.tgz: ESOCKETTIMEDOUT".
                error An unexpected error occurred: "https://registry.example.com/a.tgz: connect ECONNREFUSED 127.0.0.1:9".
                error An unexpected error occurred: "https://registry.example.com/a.tgz: Request failed \\"503 Service Unavailable\\"".
                error An unexpected error occurred: "https://registry.example.com/a.tgz: tunneling socket could not be established, cause=connect ECONNREFUSED 127.0.0.1:9".
                error Received malformed response from registry for undefined. The registry may be down.
                """);
        eachIsAnOutage("npm", """
                npm error code E407
                npm error code E408
                npm error code E429
                npm error code E503
                npm error code ENOTFOUND
                npm error code EAI_AGAIN
                npm error code EPIPE
                npm error code EPROTO
                npm error code FETCH_ERROR
                npm error code EIDLETIMEOUT
                npm ERR! code ETIMEOUT
                npm ERR! code ESOCKETTIMEDOUT
                npm ERR! code EHOSTUNREACH
                """);
    }
    /** the GitHub Action looks for the status in these words, waits and tries the commit once more */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "pnpm | [ERR_PNPM_FETCH_429] GET https://registry.example.com/a.tgz: Too Many Requests - 429",
            "yarn | error Error: https://registry.example.com/a.tgz: Request failed \"429 Too Many Requests\"",
            "yarn | error Error: https://registry.example.com/a: Request \"https://registry.example.com/a\" returned a 429",
            "npm  | npm error code E429" })
    void aRegistryThatWasAskedTooOftenIsNamedAsSuch(String packageManager, String output) {
        IOException failure = RegistryFailure.find(packageManager, output).orElseThrow();

        assertInstanceOf(DownloadFailedException.class, failure);
        assertTrue(failure.getMessage().contains("status code: 429"), failure.getMessage());
    }
    /** Node 20 and newer try every address and then fail with an error that has no message of its own */
    @Test
    void aHostOfWhichNoAddressAnswersIsNotTheCommits() {
        eachIsAnOutage("yarn", """
                error AggregateError
                error AggregateError [ECONNREFUSED]:
                error An unexpected error occurred: "https://registry.example.com/a.tgz: ".
                """);
        assertCommits("yarn", """
                error AggregateError [ECONNREFUSED]:
                    at internalConnectMultiple (node:net:1139:18)
                error Command failed with exit code 1.
                """);
    }
    @Test
    void anArchiveThatWasCutOffIsAskedForAgain() {
        eachIsAnOutage("pnpm", """
                [ERROR] terminated
                &thinsp;ERROR&thinsp; terminated
                [ERR_PNPM_BROKEN_METADATA_JSON] terminated
                &thinsp;ECONNRESET&thinsp; aborted
                &thinsp;ERR_STREAM_PREMATURE_CLOSE&thinsp; Premature close
                &thinsp;ERR_STREAM_PREMATURE_CLOSE&thinsp; Invalid response body while trying to fetch https://registry.example.com/a: Premature close
                &thinsp;ERROR&thinsp; unexpected end of file
                ERROR&thinsp; Unexpected end of data
                ERROR&thinsp; Actual size (3) of tarball (https://registry.example.com/a.tgz) did not match the one specified in 'Content-Length' header (100000)
                """);
        eachIsAnOutage("yarn", """
                error Error: aborted
                error Error: https://registry.example.com/a.tgz: unexpected end of file
                error An unexpected error occurred: "https://registry.example.com/a.tgz: aborted".
                """);
        eachIsAnOutage("npm", """
                npm error code ECONNRESET
                npm error code ERR_STREAM_PREMATURE_CLOSE
                """);
    }
    /** a proxy or a server in trouble can send something else */
    @Test
    void anAnswerThatIsNoHttpIsNotTheCommits() {
        eachIsAnOutage("pnpm", "&thinsp;HPE_INVALID_CONSTANT&thinsp; request to https://registry.example.com/a.tgz failed, reason: Parse Error: Expected HTTP/, RTSP/ or ICE/");
        eachIsAnOutage("yarn", """
                error Error: https://registry.example.com/a.tgz: Parse Error: Expected HTTP/, RTSP/ or ICE/
                error Error: https://registry.example.com/a.tgz: Parse Error: Invalid header token
                """);
        eachIsAnOutage("npm", "npm error code HPE_INVALID_CONSTANT");
    }
    @Test
    void theReleasesOfPnpmThatPrintNoCodeAreUnderstood() {
        eachIsAnOutage("pnpm", """
                &thinsp;ERROR&thinsp; request to https://registry.example.com/a.tgz failed, reason: connect ECONNREFUSED 127.0.0.1:9
                &thinsp;ERROR&thinsp; network timeout at: https://registry.example.com/a.tgz
                &thinsp;ERROR&thinsp; GET https://registry.example.com/a.tgz: Service Unavailable - 503
                &thinsp;ERROR&thinsp; 503 Service Unavailable: https://registry.example.com/a.tgz
                &thinsp;ERROR&thinsp; 504 Gateway Time-out: https://registry.example.com/a.tgz
                """);
        eachIsARefusedLogin("pnpm", """
                &thinsp;ERROR&thinsp; GET https://registry.example.com/a.tgz: Unauthorized - 401
                &thinsp;ERROR&thinsp; 403 Forbidden: https://registry.example.com/a.tgz
                """);
        eachIsTheCommits("pnpm", """
                &thinsp;ERROR&thinsp; GET https://registry.example.com/a.tgz: Not Found - 404
                &thinsp;ERROR&thinsp; 404 Not Found: https://registry.example.com/a.tgz
                &thinsp;ERROR&thinsp; Cannot install with "frozen-lockfile" because pnpm-lock.yaml is not up-to-date with package.json
                """);
    }
    /** pnpm 6.15 to 6.35.0 and 7.0 to 7.14.1 fail on giving the error of an unanswered request another name, and print that instead */
    @Test
    void theReleasesOfPnpmThatFailOnPrintingAnUnansweredRequestAreUnderstood() {
        for (String function : List.of("err", "errorHandler")) {
            assertOutage("pnpm", """
                    TypeError: Cannot set property name of  which has only a getter
                        at %s (/tools/pnpm/dist/pnpm.cjs:12455:20)
                        at runPnpm (/tools/pnpm/dist/pnpm.cjs:206623:5)
                    """.formatted(function));
        }
        assertCommits("pnpm", """
                TypeError: Cannot set property name of #<Shop> which has only a getter
                    at Object.<anonymous> (/shop/scripts/setup.cjs:3:9)
                """);
    }
    /** each under the same first line, whatever the registry answered */
    @Test
    void theCauseOfAFailureOfPnpm12IsReadAndNotItsName() {
        String metadata = """
                Error: ERR_PNPM_META_FETCH_FAIL

                  × installing dependencies
                  ╰─▶ ERR_PNPM_RESOLVING_NPM_RESOLVER_""";
        assertOutage("pnpm", metadata + "NETWORK_ERROR: Failed to fetch metadata from https://registry.example.com/a: HTTP status server error (503 Service Unavailable)");
        assertOutage("pnpm", metadata + "NETWORK_ERROR: Failed to fetch metadata from https://registry.example.com/a: error sending request: operation timed out");
        assertOutage("pnpm", metadata + "DECODE_ERROR: Failed to decode metadata from https://registry.example.com/a: expected value at line 1 column 1");
        assertOutage("pnpm", metadata + "BODY_READ_ERROR: Failed to read metadata response body from https://registry.example.com/a: error decoding response body");
        assertLoginRefused("pnpm", metadata + "NETWORK_ERROR: Failed to fetch metadata from https://registry.example.com/a: HTTP status client error (401 Unauthorized)");
        assertCommits("pnpm", metadata + "NETWORK_ERROR: Failed to fetch metadata from https://registry.example.com/a: HTTP status client error (404 Not Found)");

        String archive = """
                Error: ERR_PNPM_TARBALL_HTTP_STATUS

                  × installing dependencies
                """;
        assertOutage("pnpm", archive + "  ╰─▶ Tarball server returned HTTP 503 for https://registry.example.com/a.tgz");
        assertOutage("pnpm", archive + "  ├─▶ Failed to fetch https://registry.example.com/a.tgz: error decoding response body: request or response body error");
        assertLoginRefused("pnpm", archive + "  ╰─▶ Tarball server returned HTTP 403 for https://registry.example.com/a.tgz");
        assertCommits("pnpm", archive + "  ╰─▶ Tarball server returned HTTP 404 for https://registry.example.com/a.tgz");
    }
    @Test
    void aCauseWrittenOverSeveralLinesIsReadAsOne() {
        assertLoginRefused("pnpm", """
                Error: ERR_PNPM_META_FETCH_FAIL
                  × installing dependencies
                  ╰─▶ ERR_PNPM_RESOLVING_NPM_RESOLVER_NETWORK_ERROR: Failed to fetch metadata
                      from https://registry.example.com/is-number: HTTP status client error (401
                      Unauthorized) for url (https://registry.example.com/is-number)
                """);
        assertOutage("pnpm", """
                Error: ERR_PNPM_TARBALL_FETCH_TARBALL
                  × installing dependencies
                  ├─▶ Failed to fetch https://registry.example.com/is-odd/-/is-odd-3.0.1.tgz: error
                  │   sending request for url (https://registry.example.com/is-odd/-/is-odd-3.0.1.tgz):
                  │   client error (Connect): tcp connect error: Connection refused (os error
                  │   61)
                  ├─▶ client error (Connect)
                  ╰─▶ Connection refused (os error 61)
                """);
    }
    /** Yarn 1 prints OpenSSL's words, npm the code */
    @Test
    void aRegistryWhoseCertificateIsRefusedIsNotTheCommits() {
        eachIsAnOutage("yarn", """
                error Error: self signed certificate
                error Error: certificate is not yet valid
                error Error: unable to get local issuer certificate
                error Error: unable to verify the first certificate
                error Error [ERR_TLS_CERT_ALTNAME_INVALID]: Hostname/IP does not match certificate's altnames: Host: localhost.
                error Error: Hostname/IP doesn't match certificate's altnames: "Host: localhost."
                error Error: 80E287F601000000:error:0A00045C:SSL routines:ssl3_read_bytes:tlsv13 alert certificate required:../deps/openssl/openssl/ssl/record/rec_layer_s3.c:918:SSL alert number 116
                error An unexpected error occurred: "https://registry.example.com/a.tgz: self-signed certificate".
                """);
        eachIsAnOutage("npm", """
                npm error code CERT_HAS_EXPIRED
                npm error code CERT_NOT_YET_VALID
                npm error code UNABLE_TO_GET_ISSUER_CERT
                npm error code UNABLE_TO_VERIFY_LEAF_SIGNATURE
                npm error code ERR_TLS_CERT_ALTNAME_INVALID
                npm error code ERR_SSL_WRONG_VERSION_NUMBER
                """);
    }
    @Test
    void aRefusedLoginHaltsTheProject() {
        eachIsARefusedLogin("pnpm", """
                [ERR_PNPM_FETCH_403] GET https://registry.example.com/a.tgz: Forbidden - 403
                [ERROR] GET https://registry.example.com/a.tgz: Unauthorized - 401
                &thinsp;ERR_PNPM_FETCH_401&thinsp; GET https://registry.example.com/a.tgz: Unauthorized - 401
                """);
        eachIsARefusedLogin("yarn", """
                error Error: https://registry.example.com/a.tgz: Request failed "401 Unauthorized"
                error An unexpected error occurred: "https://registry.example.com/a.tgz: Request failed \\"401 Unauthorized\\"".
                error Error: https://registry.example.com/a: Request "https://registry.example.com/a" returned a 403
                error An unexpected error occurred: "https://registry.example.com/a: Request \\"https://registry.example.com/a\\" returned a 403".
                """);
        eachIsARefusedLogin("npm", """
                npm error code E401
                npm ERR! code E403
                """);
    }
    @Test
    void aLoginThatIsNotSetHaltsTheProject() {
        eachIsARefusedLogin("yarn", """
                error Error: Failed to replace env in config: ${NPM_TOKEN}
                error An unexpected error occurred: "Failed to replace env in config: ${NPM_TOKEN}".
                """);
        eachIsARefusedLogin("npm", "Error: Failed to replace env in config: ${NPM_TOKEN}");
    }
    /** Yarn 1 goes on without it and ends on the file that is missing then */
    @Test
    void anOptionalDependencyThatYarnCouldNotFetchIsNotTheCommits() {
        String missing = "\nerror Error: ENOENT: no such file or directory, open '/cache/v6/npm-a-1.3.0-integrity/node_modules/a/.yarn-metadata.json'";

        assertOutage("yarn", "error https://registry.example.com/a.tgz: connect ECONNREFUSED 127.0.0.1:9" + missing);
        assertOutage("yarn", "error https://registry.example.com/a.tgz: " + missing);
        assertOutage("yarn", "error https://registry.example.com/a.tgz: Request failed \"503 Service Unavailable\"" + missing);
        assertLoginRefused("yarn", "error https://registry.example.com/a.tgz: Request failed \"401 Unauthorized\"" + missing);
        assertCommits("yarn", "error https://registry.example.com/a.tgz: Request failed \"404 Not Found\"" + missing);
    }
    /** the second clears the line first */
    @Test
    void anErrorPrintedForATerminalIsRead() {
        String escape = Character.toString(Character.codePointOf("ESCAPE"));
        String pnpm = "<esc>[41m<esc>[30m&thinsp;ERR_PNPM_FETCH_401&thinsp;<esc>[39m<esc>[49m <esc>[31mGET https://registry.example.com/a.tgz: Unauthorized - 401<esc>[39m";
        String yarn = "<esc>[2K<esc>[1G<esc>[31merror<esc>[39m Error: connect ECONNREFUSED 127.0.0.1:9";

        assertLoginRefused("pnpm", pnpm.replace("<esc>", escape));
        assertOutage("yarn", yarn.replace("<esc>", escape));
    }
    /** npm 12 runs the project's own script before it asks the registry */
    @Test
    void anErrorBehindAnUnfinishedLineOfAScriptIsRead() {
        assertOutage("npm", "Checking the Node version... oknpm error code E503");
    }
    @Test
    void anInstallThatFailsOnTheCommitsOwnFilesIsTheCommits() {
        eachIsTheCommits("pnpm", """
                [ERR_PNPM_OUTDATED_LOCKFILE] Cannot install with "frozen-lockfile"
                [ERR_PNPM_FETCH_404] GET https://registry.example.com/a.tgz: Not Found - 404
                """);
        eachIsTheCommits("yarn", "error Error: https://registry.example.com/a.tgz: Request failed \"404 Not Found\"");
        eachIsTheCommits("npm", "npm error code EUSAGE");
    }
    @Test
    void aRequestThatIsTriedOnceMoreIsNoFailure() {
        assertCommits("pnpm", """
                &thinsp;WARN&thinsp; GET https://registry.example.com/a error (ECONNRESET). Will retry in 10 seconds. 2 retries left.
                &thinsp;ERR_PNPM_OUTDATED_LOCKFILE&thinsp; Cannot install with "frozen-lockfile"
                """);
        assertCommits("pnpm", """
                [WARN] GET https://registry.example.com/a.tgz error (error sending request). Will retry in 10 seconds. 2 retries left.
                Error: ERR_PNPM_OUTDATED_LOCKFILE
                """);
        assertCommits("pnpm", """
                [WARN] GET https://registry.example.com/a.tgz error (ERR_PNPM_FETCH_429). Will retry in 10 seconds. 2 retries left.
                [ERR_PNPM_OUTDATED_LOCKFILE] Cannot install with "frozen-lockfile"
                """);
    }
    /** pnpm and Yarn print what the project's own install script writes as it is */
    @Test
    void anInstallScriptThatFailsInTheWordsOfARequestIsTheCommits() {
        List<String> printed = """
                ERROR: 403 Forbidden: https://api.example.com/schema.json
                [ERROR] 403 Forbidden: https://api.example.com/schema.json
                ERROR: GET https://api.example.com/schema.json: Service Unavailable - 503
                ERROR: request to http://127.0.0.1:9/schema.json failed
                Failed to fetch https://example.com/tool.tgz: error sending request for url (https://example.com/tool.tgz)
                ECONNRESET aborted
                [ERROR] fetch failed
                [23] The operation was aborted due to timeout
                error connect ECONNREFUSED 127.0.0.1:5432
                error Error: connect ECONNREFUSED 127.0.0.1:5432
                """.lines().toList();
        for (String line : printed) {
            FAILED_SCRIPT_OF_PNPM.forEach(failed -> assertCommits("pnpm", line + StringUtils.LF + failed));
            assertCommits("yarn", line + "\nerror Command failed with exit code 1.");
            assertCommits("yarn", "error /shop/node_modules/a: Command failed.\nExit code: 1\nCommand: node setup.js\nOutput:\n" + line);
            assertCommits("npm", "npm error code 1\nnpm error " + line);
        }
    }
    /** one that goes on after a failure of its own prints it in front of the reason the install failed */
    @Test
    void whatAnInstallScriptThatPassesPrintsIsNotTheReason() {
        String lockfileOfPnpm = "[ERR_PNPM_OUTDATED_LOCKFILE] Cannot install with \"frozen-lockfile\" because pnpm-lock.yaml is not up to date with package.json";
        assertCommits("pnpm", "[telemetry] fetch failed\n" + lockfileOfPnpm);
        assertCommits("pnpm", "[worker] terminated\n" + lockfileOfPnpm);
        assertCommits("pnpm", "[worker] [ERROR] terminated\n" + lockfileOfPnpm);
        assertCommits("pnpm", "[setup] The operation was aborted due to timeout\n" + lockfileOfPnpm);

        String lockfileOfYarn = "error Your lockfile needs to be updated, but yarn was run with `--frozen-lockfile`.";
        assertCommits("yarn", "error Error connecting to the database: connect ECONNREFUSED 127.0.0.1:5432, going on without it\n" + lockfileOfYarn);
        assertCommits("yarn", "error Error reading the licence: certificate store not found\n" + lockfileOfYarn);
        assertCommits("yarn", "[worker] error Error: aborted\n" + lockfileOfYarn);

        for (String code : List.of("E401", "E503", "ECONNREFUSED")) {
            assertCommits("pnpm", "npm error code " + code + "\ngoing on without it\n" + lockfileOfPnpm);
            assertCommits("pnpm", ". preinstall: npm error code " + code + "\n. preinstall: going on without it\n" + lockfileOfPnpm);
            assertCommits("yarn", "npm error code " + code + "\ngoing on without it\n" + lockfileOfYarn);
        }
        assertCommits("npm", "error An unexpected error occurred: \"https://registry.example.com/a.tgz: connect ECONNREFUSED 127.0.0.1:9\".\nnpm error code EUSAGE");

        assertOutage("pnpm", "[setup] Command failed, using the default\n[ui] npm error code E401\n[ERROR] fetch failed");
        assertOutage("yarn", "[setup] error Command failed with exit code 1.\n[ui] npm error code E401\nerror Error: aborted");
    }
    /** the same package manager or another: {@code npx only-allow yarn}, or a project inside the project */
    @Test
    void anInstallInsideAnInstallScriptIsReadToo() {
        assertOutage("yarn", """
                $ npx only-allow yarn
                npm ERR! code ENOTFOUND
                npm ERR! network request to https://registry.example.com/only-allow failed, reason: getaddrinfo ENOTFOUND registry.example.com
                error Command failed with exit code 1.
                """);
        assertLoginRefused("yarn", """
                error Error: https://registry.example.com/a.tgz: Request failed "401 Unauthorized"
                error Command failed with exit code 1.
                """);
        assertOutage("npm", """
                [ERR_PNPM_FETCH_503] GET https://registry.example.com/a.tgz: Service Unavailable - 503
                npm error code 1
                npm error command failed
                """);
        assertOutage("npm", """
                error An unexpected error occurred: "https://registry.example.com/a.tgz: connect ECONNREFUSED 127.0.0.1:9".
                npm error code 1
                npm error command failed
                """);
        assertOutage("npm", """
                &thinsp;ERR_PNPM_FETCH_503&thinsp; GET https://registry.example.com/a.tgz: Service Unavailable - 503
                npm ERR! code ELIFECYCLE
                """);
        assertLoginRefused("npm", """
                npm error code 1
                npm error git dep preparation failed
                npm error npm error code E401
                """);
        FAILED_SCRIPT_OF_PNPM.forEach(failed -> assertLoginRefused("pnpm", "npm error code E401\n" + failed));
        assertOutage("pnpm", """
                .../T/.tmpfuAPJy npm-install: npm error code ECONNREFUSED
                [ERR_PNPM_PREPARE_PACKAGE] Failed to prepare git-hosted package fetched from "https://git.example.com/a.git"
                """);
        assertOutage("pnpm", """
                &thinsp;ECONNREFUSED&thinsp; request to http://127.0.0.1:9/a.tgz failed
                &thinsp;ELIFECYCLE&thinsp; Command failed with exit code 1.
                """);
        assertOutage("pnpm", """
                TypeError: Cannot set property name of  which has only a getter
                    at err (/tools/pnpm/dist/pnpm.cjs:12455:20)
                &thinsp;ELIFECYCLE&thinsp; Command failed with exit code 1.
                """);
    }
    /** pnpm can write the name of a script in front of what it prints */
    @Test
    void aLineIsReadBehindTheNameOfWhatPrintedIt() {
        String failed = "\n[ELIFECYCLE] Command failed with exit code 1.";

        String outages = """
                . postinstall: [ERR_PNPM_FETCH_503] GET https://registry.example.com/a.tgz: Service Unavailable - 503
                . postinstall: [ERR_PNPM_META_FETCH_FAIL] GET https://registry.example.com/a: fetch failed
                . postinstall:   ╰─▶ Failed to fetch https://registry.example.com/a.tgz: error sending request for url (https://registry.example.com/a.tgz)
                . postinstall:     at err (/tools/pnpm/dist/pnpm.cjs:12455:20)
                . postinstall:     at errorHandler (/tools/pnpm/dist/pnpm.cjs:12455:20)
                . postinstall: npm error code E503
                . postinstall: error An unexpected error occurred: "https://registry.example.com/a.tgz: connect ECONNREFUSED 127.0.0.1:9".
                . postinstall: error An unexpected error occurred: "https://registry.example.com/a.tgz: ".
                . postinstall: error An unexpected error occurred: "https://registry.example.com/a.tgz: Request failed \\"503 Service Unavailable\\"".
                """;
        outages.lines().forEach(line -> assertOutage("pnpm", line + failed));

        String refusedLogins = """
                . postinstall: error https://registry.example.com/a.tgz: Request failed "401 Unauthorized"
                . postinstall: error An unexpected error occurred: "Failed to replace env in config: ${NPM_TOKEN}".
                . postinstall: Error: Failed to replace env in config: ${NPM_TOKEN}
                """;
        refusedLogins.lines().forEach(line -> assertLoginRefused("pnpm", line + failed));

        for (String code : List.of("FETCH_ERROR", "ENOTFOUND", "EAI_AGAIN", "ETIMEDOUT", "ERR_SOCKET_TIMEOUT", "ENETUNREACH", "EPIPE", "EPROTO", "HPE_INVALID_CONSTANT",
                "ERR_STREAM_PREMATURE_CLOSE", "ERR_SSL_WRONG_VERSION_NUMBER", "CERT_HAS_EXPIRED", "UNABLE_TO_VERIFY_LEAF_SIGNATURE")) {
            assertOutage("pnpm", ". postinstall: npm error code " + code + failed);
        }
    }
    /** a script that never ends fills the output with as many lines as it likes, each as long as it likes */
    @Test
    void aLongOutputIsReadAtOnce() {
        assertReadAtOnce(StringUtils.repeat(StringUtils.LF, 1_000_000));
        for (int length : List.of(3_900, 60_000, 1_000_000)) {
            String line = StringUtils.repeat("─▶ Failed to fetch http", length / 23);
            assertReadAtOnce(IntStream.range(0, 1_000_000 / length).mapToObj(number -> line + number).collect(Collectors.joining(StringUtils.LF)));
        }
    }
    @Test
    void onlyTheEndOfAnInstallsOutputIsRead(@TempDir Path directory) throws Exception {
        Path output = directory.resolve("install.log");

        Files.writeString(output, "npm error code E401\n" + StringUtils.repeat("progress\n", 1000) + "npm error code E503\n");
        assertEquals(IOException.class, RegistryFailure.find("npm", output.toFile()).orElseThrow().getClass());

        Files.writeString(output, "npm error code E401\n" + StringUtils.repeat("progress\n", 200_000) + "npm error code E503\n");
        assertInstanceOf(DownloadFailedException.class, RegistryFailure.find("npm", output.toFile()).orElseThrow());
    }
    private static void assertReadAtOnce(String output) {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertCommits("pnpm", output + "\n[ELIFECYCLE] Command failed with exit code 1."));
    }
    /** @param outputs one to a line */
    private static void eachIsAnOutage(String packageManager, String outputs) {
        outputs.lines().forEach(output -> assertOutage(packageManager, output));
    }
    private static void eachIsARefusedLogin(String packageManager, String outputs) {
        outputs.lines().forEach(output -> assertLoginRefused(packageManager, output));
    }
    private static void eachIsTheCommits(String packageManager, String outputs) {
        outputs.lines().forEach(output -> assertCommits(packageManager, output));
    }
    private static void assertOutage(String packageManager, String output) {
        assertEquals(Optional.of(DownloadFailedException.class), failure(packageManager, output), output);
    }
    private static void assertLoginRefused(String packageManager, String output) {
        assertEquals(Optional.of(IOException.class), failure(packageManager, output), output);
    }
    private static void assertCommits(String packageManager, String output) {
        assertEquals(Optional.empty(), failure(packageManager, output), output);
    }
    private static Optional<Class<?>> failure(String packageManager, String output) {
        return RegistryFailure.find(packageManager, StringEscapeUtils.unescapeHtml4(output)).map(Object::getClass);
    }
}
