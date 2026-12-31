package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.cli.ToolPins.Pin;

class ToolPinsTest {
    @TempDir
    private Path root;

    @Test
    void aVersionFileComesBeforeTheRangeOfEngines() throws IOException {
        write("package.json", "{\"engines\": {\"node\": \">=18\"}, \"packageManager\": \"pnpm@9.1.0+sha512.abc\"}");
        write("mise.toml", "[tools]\nnode = \"22.19.0\"\n\"npm:pnpm\" = \"8.0.0\"\n");

        ToolPins pins = ToolPins.read(root.toFile());

        assertEquals(Optional.of(new Pin("node", "22.19.0", "mise.toml")), pins.getNode());
        assertEquals(new Pin("pnpm", "9.1.0", "package.json packageManager"), pins.getPackageManager());
        assertEquals(Optional.of("sha512.abc"), pins.getPackageManagerDigest());
    }
    /** an ordinary failure to set up the tools, which the run survives, rather than a parser's own exception, which ends it */
    @Test
    void aManifestTheCommitBrokeIsAFailureToSetUpTheTools() throws IOException {
        write("package.json", "{\"packageManager\": \"pnpm@11.1.0\",}");

        assertThrows(IllegalArgumentException.class, () -> ToolPins.read(root.toFile()));
    }
    @Test
    void anArchiveIsToldFromThePinnedOne() throws IOException {
        write("pnpm.tgz", "abc");

        assertTrue(Toolchain.hasDigest(root.resolve("pnpm.tgz"), "sha256.ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
        assertFalse(Toolchain.hasDigest(root.resolve("pnpm.tgz"), "sha512.abc"));
        assertThrows(IllegalArgumentException.class, () -> Toolchain.hasDigest(root.resolve("pnpm.tgz"), "sha7.abc"));
    }
    @Test
    void aVersionFileThatIsNotUtf8IsTheCommitsMistake() throws IOException {
        /** a byte order mark first, as PowerShell writes it */
        Files.write(root.resolve(".nvmrc"), "v22.1.0".getBytes(StandardCharsets.UTF_16));
        assertThrows(IllegalArgumentException.class, () -> ToolPins.read(root.toFile()));

        Files.write(root.resolve(".nvmrc"), "v22.1.0".getBytes(StandardCharsets.UTF_16LE));
        assertThrows(IllegalArgumentException.class, () -> ToolPins.read(root.toFile()));
    }
    @Test
    void misePinsThePackageManagerWhenTheManifestDoesNot() throws IOException {
        write("package.json", "{}");
        write("pnpm-lock.yaml", "lockfileVersion: '9.0'\n");
        write("mise.toml", "[tools]\nnode = \"22.19.0\"\n\"npm:pnpm\" = \"10.2.1\"\n");

        assertEquals(new Pin("pnpm", "10.2.1", "mise.toml"), ToolPins.read(root.toFile()).getPackageManager());

        write("mise.toml", "[tools]\npnpm = \"latest\"\n");
        assertEquals(new Pin("pnpm", ">=9", "pnpm-lock.yaml"), ToolPins.read(root.toFile()).getPackageManager(), "latest is no version, and only the lockfile says which one reads it");
    }
    /** a frozen install refuses a lockfile of another major, so the lockfile's version says which pnpm wrote it */
    @Test
    void anUnpinnedManagerIsTheOneThatWroteTheLockfile() throws IOException {
        write("package.json", "{\"engines\": {\"node\": \"^16.13\"}}");
        write("pnpm-lock.yaml", "lockfileVersion: 5.4\n");

        ToolPins pins = ToolPins.read(root.toFile());

        assertEquals(Optional.of(new Pin("node", "^16.13", "package.json engines")), pins.getNode());
        assertEquals(new Pin("pnpm", "<8", "pnpm-lock.yaml"), pins.getPackageManager());
    }
    @Test
    void aManagerTheManifestPinsIsNotGuessedFromTheLockfile() throws IOException {
        write("pnpm-lock.yaml", "lockfileVersion: '9.0'\n");
        write("package.json", "{\"volta\": {\"node\": \"20.11.1\", \"pnpm\": \"9.3.0\"}}");
        assertEquals(new Pin("pnpm", "9.3.0", "package.json volta"), ToolPins.read(root.toFile()).getPackageManager());

        write("package.json", """
                {"devEngines": {
                  "runtime": [{"name": "bun", "version": "^1.1"}, {"name": "node", "version": "^22"}],
                  "packageManager": {"name": "pnpm", "version": "^10.2"}
                }}
                """);
        ToolPins pins = ToolPins.read(root.toFile());
        assertEquals(new Pin("pnpm", "^10.2", "package.json devEngines"), pins.getPackageManager());
        assertEquals(Optional.of(new Pin("node", "^22", "package.json devEngines")), pins.getNode());
    }
    @Test
    void aProjectThatPinsNothingUsesTheNpmOfItsNode() throws IOException {
        write("package.json", "{}");
        write(".nvmrc", "lts/iron\n");

        ToolPins pins = ToolPins.read(root.toFile());

        assertEquals(Optional.of(new Pin("node", "lts/iron", ".nvmrc")), pins.getNode());
        assertEquals("npm", pins.getPackageManager().getTool());
    }
    private void write(String name, String text) throws IOException {
        Files.writeString(root.resolve(name), text);
    }
}
