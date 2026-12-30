package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.io.Files;

import io.codiqo.util.DownloadFailedException;
import lombok.experimental.UtilityClass;

/**
 * What stops the run when an install failed on the package registry and not on the commit: scored anyway, the commit
 * would stay without tests for good. An outage heals on its own, so it is a {@link DownloadFailedException} and the next
 * run tries again. A refused login does not: every commit fails alike until somebody renews it, so it is an ordinary
 * failure, which halts the project and shows the reason. A package the registry no longer has (404) stays the commit's,
 * since no later run will find it either.
 *
 * <p>Only the lines a package manager ends an install on are read, each in its own words. A retried request is reported
 * too, and the install can still fail on something else; an install script of the commit's that cannot reach a database
 * prints the same codes.
 */
@UtilityClass
public class RegistryFailure {
    /** an install script can print without end until the time limit stops it, and the reason an install failed is printed last */
    private static final int OUTPUT_READ_BYTES = 1024 * 1024;
    /** a package manager told to use colours puts a sequence of letters and digits before every error */
    private static final Pattern COLOUR = Pattern.compile("\\x1B\\[[;\\d]*m");

    private static final String LOGIN_STATUS = "40[13]\\b";
    private static final String OUTAGE_STATUS = "(?:407|408|429|5\\d\\d)\\b";
    /** the codes Node gives a request that did not reach the registry, or whose certificate it refused */
    private static final String NO_CONNECTION = "(?:" + Joiner.on('|').join(List.of(
            "ENOTFOUND", "EAI_AGAIN", "ECONNRESET", "ECONNREFUSED", "ECONNABORTED", "EHOSTUNREACH", "ENETUNREACH",
            "ETIMEDOUT", "ESOCKETTIMEDOUT", "ERR_SOCKET_TIMEOUT", "EPIPE", "EPROTO",
            "CERT_HAS_EXPIRED", "DEPTH_ZERO_SELF_SIGNED_CERT", "SELF_SIGNED_CERT_IN_CHAIN",
            "UNABLE_TO_GET_ISSUER_CERT_LOCALLY", "UNABLE_TO_VERIFY_LEAF_SIGNATURE", "ERR_TLS_CERT_ALTNAME_INVALID")) + ")";
    /** Yarn 1 prints a refused certificate in OpenSSL's words and leaves the code out */
    private static final String REFUSED_CERTIFICATE = "(?:" + Joiner.on('|').join(List.of(
            "self[- ]signed certificate", "unable to get local issuer certificate", "unable to verify the first certificate",
            "certificate has expired", "Hostname/IP ")) + ")";

    private static final Map<String, List<Pattern>> REFUSED_LOGIN = Map.of(
            "pnpm", List.of(
                    /** [ERR_PNPM_FETCH_401] GET https://registry.example.com/a.tgz: Unauthorized - 401 */
                    line("\\W*ERR_PNPM_FETCH_" + LOGIN_STATUS)),
            "yarn", List.of(
                    /** error An unexpected error occurred: "https://registry.example.com/a.tgz: Request failed \"401 Unauthorized\"". */
                    line("error An unexpected error occurred: \"http.*Request failed \\W*" + LOGIN_STATUS)),
            "npm", List.of(
                    /** npm error code E401 */
                    line("npm (?:ERR!|error) code E" + LOGIN_STATUS)));
    private static final Map<String, List<Pattern>> OUTAGE = Map.of(
            "pnpm", List.of(
                    /** [ERR_PNPM_FETCH_503] GET https://registry.example.com/a.tgz: Service Unavailable - 503 */
                    line("\\W*ERR_PNPM_FETCH_" + OUTAGE_STATUS),
                    /** [ERR_PNPM_META_FETCH_FAIL] GET https://registry.example.com/a: request to https://registry.example.com/a failed */
                    line("\\W*ERR_PNPM_META_FETCH_FAIL\\b"),
                    /** ECONNREFUSED  request to http://127.0.0.1:9/a.tgz failed (pnpm 9 and 10) */
                    line("\\W*" + NO_CONNECTION + "\\W+request to http"),
                    /** [ERROR] fetch failed (pnpm 11, which gives no reason) */
                    line("\\W*ERROR\\W+fetch failed$")),
            "yarn", List.of(
                    /** error An unexpected error occurred: "https://registry.example.com/a.tgz: Request failed \"503 Service Unavailable\"". */
                    line("error An unexpected error occurred: \"http.*Request failed \\W*" + OUTAGE_STATUS),
                    /** error An unexpected error occurred: "https://registry.example.com/a.tgz: ESOCKETTIMEDOUT". */
                    line("error An unexpected error occurred: \"http.*" + NO_CONNECTION),
                    /** error Error: connect ECONNREFUSED 127.0.0.1:9 */
                    line("error Error(?: \\[\\w+])?: (?:connect|read|getaddrinfo) " + NO_CONNECTION + "\\b"),
                    /** error Error [ERR_TLS_CERT_ALTNAME_INVALID]: Hostname/IP does not match certificate's altnames */
                    line("error Error(?: \\[\\w+])?: " + REFUSED_CERTIFICATE)),
            "npm", List.of(
                    /** npm error code E503 */
                    line("npm (?:ERR!|error) code E" + OUTAGE_STATUS),
                    /** npm error code ENOTFOUND */
                    line("npm (?:ERR!|error) code " + NO_CONNECTION + "\\b")));

    /** @param output where the install's output was written */
    public Optional<IOException> find(String packageManager, File output) throws IOException {
        long unread = Math.max(0, output.length() - OUTPUT_READ_BYTES);
        return find(packageManager, Files.asByteSource(output).slice(unread, OUTPUT_READ_BYTES).asCharSource(StandardCharsets.UTF_8).read());
    }
    @VisibleForTesting
    public Optional<IOException> find(String packageManager, String output) {
        String plain = COLOUR.matcher(output).replaceAll(StringUtils.EMPTY);
        if (REFUSED_LOGIN.get(packageManager).stream().anyMatch(line -> line.matcher(plain).find())) {
            return Optional.of(new IOException("a package registry refused the install's credentials (401 or 403);"
                    + " the login to the project's private registry is missing, has expired or may not read the package"));
        }
        if (OUTAGE.get(packageManager).stream().anyMatch(line -> line.matcher(plain).find())) {
            return Optional.of(new DownloadFailedException("a package registry did not serve the install"));
        }
        return Optional.empty();
    }
    private static Pattern line(String beginning) {
        return Pattern.compile("^" + beginning, Pattern.MULTILINE);
    }
}
