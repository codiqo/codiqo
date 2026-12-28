package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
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
    }
    /** an ordinary failure to set up the tools, which the run survives, rather than a parser's own exception, which ends it */
    @Test
    void aManifestTheCommitBrokeIsAFailureToSetUpTheTools() throws IOException {
        write("package.json", "{\"packageManager\": \"pnpm@11.1.0\",}");

        assertThrows(IOException.class, () -> ToolPins.read(root.toFile()));
    }
    @Test
    void misePinsThePackageManagerWhenTheManifestDoesNot() throws IOException {
        write("package.json", "{}");
        write("mise.toml", "[tools]\nnode = \"22.19.0\"\n\"npm:pnpm\" = \"10.2.1\"\n");

        assertEquals(new Pin("pnpm", "10.2.1", "mise.toml"), ToolPins.read(root.toFile()).getPackageManager());
    }
    /** a frozen install refuses a lockfile of another major, so the lockfile's version says which pnpm wrote it */
    @Test
    void anUnpinnedManagerIsTheOneThatWroteTheLockfile() throws IOException {
        write("package.json", "{\"engines\": {\"node\": \"^16.13\"}}");
        write("pnpm-lock.yaml", "lockfileVersion: 5.4\n");

        ToolPins pins = ToolPins.read(root.toFile());

        assertEquals(Optional.of(new Pin("node", "^16.13", "package.json engines")), pins.getNode());
        assertEquals(new Pin("pnpm", "^7", "pnpm-lock.yaml"), pins.getPackageManager());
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
