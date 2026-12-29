package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.util.DownloadFailedException;
import io.codiqo.util.Fetch;

class NodeCommitBuildTest {
    @Test
    void aRegistryThatDidNotAnswerIsTriedAgain() {
        assertUnavailable("pnpm", "+\n ECONNREFUSED  request to http://127.0.0.1:9/a/-/a-1.3.0.tgz failed, reason: connect ECONNREFUSED 127.0.0.1:9\n");
        assertUnavailable("pnpm", "+\n[ERROR] fetch failed\n\nTypeError: fetch failed\n");
        assertUnavailable("pnpm", "+\n[ERR_PNPM_FETCH_503] GET https://registry.example.com/a.tgz: Service Unavailable - 503\n");
        assertUnavailable("npm", "npm error code ENOTFOUND\nnpm error syscall getaddrinfo\n");
        assertUnavailable("npm", "npm error code E503\n");
        assertUnavailable("npm", "npm error code CERT_HAS_EXPIRED\n");
        assertUnavailable("yarn", "[2/4] Fetching packages...\nerror Error: connect ECONNREFUSED 127.0.0.1:9\n");
        assertUnavailable("yarn", "error An unexpected error occurred: \"https://registry.example.com/a.tgz: ESOCKETTIMEDOUT\".\n");
    }
    /** Yarn 1 prints OpenSSL's words, npm the code */
    @Test
    void aRegistryWhoseCertificateIsRefusedIsNotTheCommits() {
        assertUnavailable("yarn", "error Error: self-signed certificate\n    at TLSSocket.onConnectSecure (node:_tls_wrap:1679:34)\n");
        assertUnavailable("yarn", "error Error: unable to get local issuer certificate\n");
        assertUnavailable("yarn", "error Error [ERR_TLS_CERT_ALTNAME_INVALID]: Hostname/IP does not match certificate's altnames: Host: localhost.\n");
        assertUnavailable("npm", "npm error code ERR_TLS_CERT_ALTNAME_INVALID\n");
    }
    @Test
    void aRefusedLoginHaltsTheProject() {
        assertRefused("pnpm", "+\n[ERR_PNPM_FETCH_403] GET https://registry.example.com/a.tgz: Forbidden - 403\n");
        assertRefused("npm", "npm error code E401\n");
        assertRefused("pnpm", "\u001B[41m\u001B[30m ERR_PNPM_FETCH_401 \u001B[39m\u001B[49m \u001B[31mGET https://registry.example.com/a.tgz: Unauthorized - 401\u001B[39m\n");
        assertRefused("yarn", "error An unexpected error occurred: \"https://registry.example.com/a.tgz: Request failed \\\"401 Unauthorized\\\"\".\n");
    }
    @Test
    void anInstallThatFailsOnTheCommitsOwnFilesIsTheCommits() {
        assertEquals(Optional.empty(), NodeCommitBuild.registryFailure("pnpm", "[ERR_PNPM_OUTDATED_LOCKFILE] Cannot install with \"frozen-lockfile\"\n"));
        assertEquals(Optional.empty(), NodeCommitBuild.registryFailure("pnpm", "[ERR_PNPM_FETCH_404] GET https://registry.example.com/a.tgz: Not Found - 404\n"));
        assertEquals(Optional.empty(), NodeCommitBuild.registryFailure("pnpm", " WARN  GET https://registry.example.com/a error (ECONNRESET). Will retry in 10 seconds.\n ERR_PNPM_OUTDATED_LOCKFILE  Cannot install\n"));
        assertEquals(Optional.empty(), NodeCommitBuild.registryFailure("npm", "npm error code EUSAGE\n"));
    }
    @Test
    void anInstallScriptThatReachesNoServerIsTheCommits() {
        assertEquals(Optional.empty(), NodeCommitBuild.registryFailure("pnpm", "error connect ECONNREFUSED 127.0.0.1:5432\n ELIFECYCLE  Command failed with exit code 1.\n"));
        assertEquals(Optional.empty(), NodeCommitBuild.registryFailure("npm", "npm error code 1\nnpm error connect ECONNREFUSED 127.0.0.1:5432\n"));
        assertEquals(Optional.empty(), NodeCommitBuild.registryFailure("yarn", "error connect ECONNREFUSED 127.0.0.1:5432\nerror Command failed with exit code 1.\n"));
    }
    @Test
    void onlyTheEndOfAnInstallsOutputIsRead(@TempDir File directory) throws Exception {
        Path output = Files.writeString(directory.toPath().resolve("install.log"), StringUtils.repeat("progress\n", 1000) + "npm error code E503\n");

        assertEquals("npm error code E503\n", NodeCommitBuild.ending(output.toFile(), 20));
        assertEquals(Files.readString(output), NodeCommitBuild.ending(output.toFile(), 1024 * 1024));
    }
    /** the caller has nothing to close then, so nobody else would delete it */
    @Test
    void aCheckoutThatFailsLeavesNoWorkTreeBehind(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        try (Git git = Git.init().setDirectory(directory).call(); Fetch fetch = new Fetch(args)) {
            args.setGit(git.getRepository());
            FileUtils.deleteDirectory(git.getRepository().getDirectory());

            IOException err = assertThrows(IOException.class, new NodeCommitBuild(args, false, Optional.empty(), fetch, new SlfLogFactory())::checkout);
            File clone = new File(StringUtils.substringAfterLast(StringUtils.substringBefore(err.getMessage(), "] exited with"), ", "));
            assertEquals("work", clone.getName(), err.getMessage());
            assertFalse(clone.getParentFile().exists());
        }
    }
    private static void assertUnavailable(String packageManager, String output) {
        assertInstanceOf(DownloadFailedException.class, NodeCommitBuild.registryFailure(packageManager, output).orElseThrow());
    }
    private static void assertRefused(String packageManager, String output) {
        assertEquals(IOException.class, NodeCommitBuild.registryFailure(packageManager, output).orElseThrow().getClass());
    }
}
