package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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

        write("package.json", "{}");
        write("mise.toml", "[tools\nnode = \"22.19.0\"\n");
        assertThrows(IllegalArgumentException.class, () -> ToolPins.read(root.toFile()));
    }
    @Test
    void anArchiveIsToldFromThePinnedOne() throws IOException {
        write("pnpm.tgz", "abc");

        assertTrue(Toolchain.hasDigest(root.resolve("pnpm.tgz"), "sha256.ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
        assertFalse(Toolchain.hasDigest(root.resolve("pnpm.tgz"), "sha512.abc"));
        assertThrows(IllegalArgumentException.class, () -> Toolchain.hasDigest(root.resolve("pnpm.tgz"), "sha7.abc"));
        assertThrows(IllegalArgumentException.class, () -> Toolchain.hasDigest(root.resolve("pnpm.tgz"), "sha512-q83v"));
    }
    /** Corepack refuses such a manifest; left out unnoticed, the archive would run unchecked */
    @Test
    void aDigestWrittenInAnotherFormIsStillThePinned() throws IOException {
        write("package.json", "{\"packageManager\": \"pnpm@9.1.0+sha512-q83v\"}");

        assertEquals(Optional.of("sha512-q83v"), ToolPins.read(root.toFile()).getPackageManagerDigest());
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
    void aVersionFileMayHoldComments() throws IOException {
        write("package.json", "{}");
        write(".nvmrc", "# as in production\r\n\r\n  v22.19.0 # and in the pipeline\r\n");
        write(".node-version", "20.11.0\n");
        assertEquals(Optional.of(new Pin("node", "v22.19.0", ".nvmrc")), ToolPins.read(root.toFile()).getNode());

        Files.writeString(root.resolve(".nvmrc"), "22.19.0 # für alle\n", StandardCharsets.ISO_8859_1);
        assertEquals(Optional.of(new Pin("node", "22.19.0", ".nvmrc")), ToolPins.read(root.toFile()).getNode(), "nvm reads past a comment in another encoding");

        write(".nvmrc", "# see .node-version\n");
        assertEquals(Optional.of(new Pin("node", "20.11.0", ".node-version")), ToolPins.read(root.toFile()).getNode());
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
    @Test
    void aVersionIsReadInEveryFormMiseAccepts() throws IOException {
        write("package.json", "{}");
        write("pnpm-lock.yaml", "lockfileVersion: '9.0'\n");
        for (String tools : List.of(
                "[tools]\nnode = [\"20.11.0\", \"18\"]\npnpm = ['9.1.0']\n",
                "[tools]\nnode = { version = \"20.11.0\", postinstall = \"corepack enable\" }\npnpm = [{ version = \"9.1.0\" }]\n",
                "[tools.node]\nversion = \"20.11.0\"\n[tools.pnpm]\nversion = \"9.1.0\"\n",
                "[tools]\n\"core:node\" = \"20.11.0\" # as in production\n\"npm:pnpm\" = \"9.1.0\"\n[tools.python]\nversion = \"3.14\"\n")) {
            write("mise.toml", "[env]\nnode = \"production\"\n" + tools);

            ToolPins pins = ToolPins.read(root.toFile());

            assertEquals(Optional.of(new Pin("node", "20.11.0", "mise.toml")), pins.getNode(), tools);
            assertEquals(new Pin("pnpm", "9.1.0", "mise.toml"), pins.getPackageManager(), tools);
        }

        write(".mise.toml", "[tools]\nnode = \"22.19.0\"\n");
        ToolPins pins = ToolPins.read(root.toFile());
        assertEquals(Optional.of(new Pin("node", "22.19.0", ".mise.toml")), pins.getNode(), "the hidden file overrides the other");
        assertEquals(new Pin("pnpm", "9.1.0", "mise.toml"), pins.getPackageManager(), "which still counts for what only it names");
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
    void theEnginesOfAManagerThatRefusesTheProjectOverThemAreRead() throws IOException {
        write("package.json", "{\"engines\": {\"pnpm\": \"^9\", \"npm\": \"please use pnpm\"}}");
        assertEquals("*", ToolPins.read(root.toFile()).getPackageManagerEngines(), "npm only warns");

        write("pnpm-lock.yaml", "lockfileVersion: '9.0'\n");
        assertEquals("^9", ToolPins.read(root.toFile()).getPackageManagerEngines());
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
        assertEquals(new Pin("npm", ">=5.7", "the Node release"), pins.getPackageManager());
    }
    @Test
    void theNpmOfAnOldNodeIsNotAskedToReadANewLockfile() throws IOException {
        write("package.json", "{}");
        write("package-lock.json", "{\n  \"name\": \"shop\",\n  \"lockfileVersion\": 3,\n  \"packages\": {}\n}\n");
        assertEquals(new Pin("npm", ">=7", "the Node release"), ToolPins.read(root.toFile()).getPackageManager());

        write("npm-shrinkwrap.json", "{\"name\": \"shop\", \"lockfileVersion\": 1}");
        Files.writeString(root.resolve("package-lock.json"), "{\"lockfileVersion\": 3}", StandardCharsets.UTF_16);
        assertEquals(new Pin("npm", ">=5.7", "the Node release"), ToolPins.read(root.toFile()).getPackageManager(),
                "npm installs from this one when both are there, and the other may be what it wants");
    }
    private void write(String name, String text) throws IOException {
        Files.writeString(root.resolve(name), text);
    }
}
