package io.codiqo.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.util.DownloadFailedException;

class NodeDistributionsTest {
    @TempDir
    private Path root;

    @Test
    void aPageServedInsteadOfAnArchiveIsAnOutageAndNotKept() throws IOException {
        Path page = Files.writeString(root.resolve("pnpm.tgz"), "<html>Temporary shutdown</html>");
        Path archive = Files.write(root.resolve("yarn.tgz"), new byte[] { 0x1f, (byte) 0x8b, 8 });

        assertThrows(DownloadFailedException.class, () -> NodeDistributions.requireArchive(page));
        assertFalse(Files.exists(page));
        assertEquals(archive, NodeDistributions.requireArchive(archive));
    }
}
