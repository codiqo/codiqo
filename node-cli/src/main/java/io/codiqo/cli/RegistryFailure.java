package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.io.Files;

import io.codiqo.util.DownloadFailedException;
import lombok.experimental.UtilityClass;

/**
 * What stops the run when an install failed on the package registry and not on the commit: scored anyway, the commit
 * would stay without tests for good. An outage heals on its own, so it is a {@link DownloadFailedException} and the next
 * run tries again. A refused or missing login does not: every commit fails alike until somebody renews it, so it is an
 * ordinary failure, which halts the project and shows the reason. A package the registry no longer has (404) stays the
 * commit's, since no later run will find it either.
 *
 * <p>Why it failed, a package manager says only in what it prints. The tables hold these lines as they are printed:
 * {@code *} is any text, {@code ?} is one character, {@code {status}} is what the registry answered, and
 * {@code &thinsp;} is the thin space pnpm puts on both sides of a failure's code, where brackets stand since its release
 * 11.1. A {@code ?} right behind a {@code *} does not work: {@link FilenameUtils#wildcardMatch} reads the two as one
 * character. The warning about a request that is tried once more is in no table, since the install can still fail on
 * something else.
 *
 * <p>An install script may run another package manager, as the common {@code npx only-allow yarn} does, and pnpm can write
 * the script's name in front of what it prints. So once a script failed, every line counts, whichever package manager
 * printed it and with any text in front. When none failed, only the lines count that the installing package manager prints
 * for itself: a script that went on after a failure of its own is not why the install failed. In two cases such a script
 * still makes a mistake of the commit look like the registry's failure: when it ran the same package manager, whose lines
 * look alike, and when another script then fails.
 */
@UtilityClass
public class RegistryFailure {
    /** an install script can print without end until the time limit stops it, and the reason an install failed is printed last */
    private static final int OUTPUT_READ_BYTES = 1024 * 1024;
    /** a failure is named in a far shorter line, and the time to compare one can grow with the square of its length */
    private static final int MAX_LINE_LENGTH = 4_000;

    private static final List<String> LOGIN_REFUSED = List.of("401", "403");
    private static final List<String> ASKED_TOO_OFTEN = List.of("429");
    /** a proxy wants a login, the request took too long, or the server failed */
    private static final List<String> OUT_OF_SERVICE = List.of("407", "408", "5??");

    /** the registry answered; pnpm 12 draws a branch in front of every cause of a failure, which tells it from what a script prints */
    private static final String ANSWERED = """
            *ERR_PNPM_FETCH_{status}? *
            *&thinsp; GET http* - {status}
            *&thinsp; {status} *: http*
            *ERR_PNPM_NODE_SHASUMS_FETCH_FAIL? * (status: {status})
            [ERROR] GET http* - {status}
            *─▶ Tarball server returned HTTP {status} for http*
            *─▶ ERR_PNPM_RESOLVING_NPM_RESOLVER_NETWORK_ERROR: * error ({status} *
            *error Error: Request failed "{status} *
            *error An unexpected error occurred: "Request failed ?"{status} *
            *error Error: Request "http*" returned a {status}
            *error An unexpected error occurred: "Request ?"http*" returned a {status}".
            *npm error code E{status}
            """;
    /** a variable that .npmrc names is not set, as a rule the login's; the releases that do not end there ask the registry without it */
    private static final String NO_LOGIN = """
            *Error: Failed to replace env in config: *
            *error An unexpected error occurred: "Failed to replace env in config: *
            """;
    /**
     * Why Yarn 1 got no answer; {@code {error}} is how the line begins, which differs between its releases. The last two
     * rows are an error without a text: none of the host's addresses answers.
     */
    private static final String UNANSWERED_BY_YARN = """
            {error}connect E*
            {error}read E*
            {error}write E*
            {error}getaddrinfo E*
            {error}E*TIMEDOUT*
            {error}socket hang up*
            {error}Client network socket disconnected*
            {error}tunneling socket could not be established*
            {error}aborted*
            {error}unexpected end of file*
            {error}Parse Error*
            {error}self?signed certificate*
            {error}certificate *
            {error}unable to get *issuer certificate*
            {error}unable to verify the first certificate*
            {error}Hostname/IP *match certificate*
            {error}*:SSL routines:*
            {error}
            {error}".
            """;
    /**
     * The registry could not be reached, its certificate was refused, or its answer took too long, was cut off or was no
     * HTTP. Two rows name a place instead of a reason: pnpm 6.15 to 6.35.0 and 7.0 to 7.14.1 fail in their function
     * {@code err} or {@code errorHandler} on giving such an error another name, and nothing else tells it from the error of
     * a script.
     */
    private static final String UNANSWERED = """
            *ERR_PNPM_FETCH_TIMEOUT? *
            *ERR_PNPM_META_FETCH_FAIL? *
            *ERR_PNPM_BINARY_FETCH_FAIL? *
            *ERR_PNPM_BROKEN_METADATA_JSON? *
            *&thinsp; request to http*
            *&thinsp; network timeout at: http*
            *&thinsp; Response timeout while trying to fetch http*
            *&thinsp; Invalid response body while trying to fetch http*
            *&thinsp; Actual size * of tarball *
            *&thinsp; Unexpected end of data
            *&thinsp; unexpected end of file
            *&thinsp; Premature close
            *&thinsp; aborted
            *&thinsp; terminated
            *&thinsp; fetch failed
            *&thinsp; The operation was aborted due to timeout
            *    at err (*pnpm.cjs:*
            *    at errorHandler (*pnpm.cjs:*
            *─▶ ERR_PNPM_RESOLVING_NPM_RESOLVER_NETWORK_ERROR: *: error sending request*
            *─▶ ERR_PNPM_RESOLVING_NPM_RESOLVER_BODY_READ_ERROR: *
            *─▶ ERR_PNPM_RESOLVING_NPM_RESOLVER_DECODE_ERROR: *
            *─▶ Failed to fetch http*: error sending request*
            *─▶ Failed to fetch http*: error decoding response body*
            *error Received malformed response from registry for undefined. *
            *npm error code FETCH_ERROR
            *npm error code ENOTFOUND
            *npm error code EAI_AGAIN
            *npm error code ECONN*
            *npm error code E*TIMEDOUT
            *npm error code E*TIMEOUT
            *npm error code E*UNREACH
            *npm error code EPIPE
            *npm error code EPROTO
            *npm error code HPE_*
            *npm error code ERR_STREAM_PREMATURE_CLOSE
            *npm error code ERR_SSL_*
            *npm error code *CERT*
            *npm error code UNABLE_TO_VERIFY_LEAF_SIGNATURE
            """ + UNANSWERED_BY_YARN.replace("{error}", "*error An unexpected error occurred: \"");
    /** the same in words that an install script prints as well when it cannot reach a service of its own, so these count only when no script failed */
    private static final String UNANSWERED_IN_PLAIN_WORDS = """
            [ERROR] fetch failed
            [ERROR] terminated
            [23] The operation was aborted due to timeout
            error AggregateError*
            """ + UNANSWERED_BY_YARN.replace("{error}", "error Error: ");
    /** an install script failed, or pnpm could not prepare a dependency from git, in which it runs a package manager */
    private static final String SCRIPT_FAILED = """
            [ELIFECYCLE] Command failed*
            *&thinsp; Command failed*
            *ERR_PNPM_EXECUTOR_LIFECYCLE_SCRIPT_FAILED
            *ERR_PNPM_PREPARE_PACKAGE*
            error Command failed with *
            error *: Command failed.
            npm error command failed
            npm error code ELIFECYCLE
            """;
    /** how the lines begin that each package manager prints for itself; npm 12 can print one right behind a script's text that ends without a line break */
    private static final Map<String, String> OWN_LINES = Map.of(
            "pnpm", """
                    [ERR*
                    [23] *
                    &thinsp;*
                    ERR*&thinsp; *
                      ?─▶ *
                        at err*
                    """,
            "yarn", "error *",
            "npm", """
                    *npm error *
                    Error: *
                    """);

    /** @param output where the install's output was written */
    public Optional<IOException> find(String packageManager, File output) throws IOException {
        long unread = Math.max(0, output.length() - OUTPUT_READ_BYTES);
        return find(packageManager, Files.asByteSource(output).slice(unread, OUTPUT_READ_BYTES).asCharSource(StandardCharsets.UTF_8).read());
    }
    @VisibleForTesting
    public Optional<IOException> find(String packageManager, String output) {
        List<String> lines = comparableLines(output);
        if (isPrinted(SCRIPT_FAILED, lines)) {
            return reason(lines, UNANSWERED);
        }
        return reason(printed(OWN_LINES.get(packageManager), lines), UNANSWERED + UNANSWERED_IN_PLAIN_WORDS);
    }
    private static Optional<IOException> reason(List<String> lines, String unanswered) {
        if (isPrinted(withStatus(LOGIN_REFUSED) + NO_LOGIN, lines)) {
            return Optional.of(new IOException("the login to a package registry is missing, has expired or may not read a package:"
                    + " the registry answered 401 or 403, or a variable that an .npmrc names is not set"));
        }
        if (isPrinted(withStatus(ASKED_TOO_OFTEN), lines)) {
            /**
             * The status in the words of Maven's resolver, which the GitHub Action searches a failed commit's log for: it then
             * waits and tries the commit once more. Worded otherwise, the commit fails at once, and so do those after it for as
             * long as the registry limits the runner.
             */
            return Optional.of(new DownloadFailedException("a package registry was asked too often, status code: 429"));
        }
        if (isPrinted(withStatus(OUT_OF_SERVICE) + unanswered, lines)) {
            return Optional.of(new DownloadFailedException("a package registry did not serve the install"));
        }
        return Optional.empty();
    }
    /**
     * The lines without what only a terminal reads, the cause that a release of pnpm 12 wrote over several of them as one,
     * the sign of npm as its last releases write it, and Yarn's reasons without the address or the code that stands in
     * front of some.
     */
    private static List<String> comparableLines(String output) {
        return Command.printable(output)
                .replace("\n  │   ", StringUtils.SPACE)
                .replace("\n      ", StringUtils.SPACE)
                .replace("npm ERR!", "npm error")
                .replaceAll("(error Error: |error An unexpected error occurred: \")http\\S+: ", "$1")
                .replaceAll("error (http\\S+|Error \\[\\w+]): ", "error Error: ")
                .lines()
                .filter(line -> line.length() <= MAX_LINE_LENGTH)
                .distinct()
                .toList();
    }
    private static String withStatus(List<String> statuses) {
        return statuses.stream().map(status -> ANSWERED.replace("{status}", status)).collect(Collectors.joining());
    }
    private static boolean isPrinted(String table, List<String> lines) {
        return CollectionUtils.isNotEmpty(printed(table, lines));
    }
    /** the lines that the table holds */
    private static List<String> printed(String table, List<String> lines) {
        List<String> rows = StringEscapeUtils.unescapeHtml4(table).lines().toList();
        return lines.stream().filter(line -> rows.stream().anyMatch(row -> FilenameUtils.wildcardMatch(line, row))).toList();
    }
}
