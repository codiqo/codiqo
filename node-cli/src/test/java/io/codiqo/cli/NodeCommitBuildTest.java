package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Maps;

import io.codiqo.api.RunArgs;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.util.Fetch;

class NodeCommitBuildTest {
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
    /** what still imports the deleted file fails nowhere but in the package's tests */
    @Test
    void aPackageThatOnlyLostAFileIsAChangedOne(@TempDir File directory) throws Exception {
        RunArgs args = new RunArgs();
        try (Git git = Git.init().setDirectory(directory).call(); Fetch fetch = new Fetch(args)) {
            write(directory, "package.json", "{}");
            write(directory, "group/package.json", "{}");
            for (String name : List.of("a", "b", "b/merged", "c", "removed", "group/kept")) {
                write(directory, name + "/package.json", "{}");
                write(directory, name + "/kept.ts", "export const kept = 1\n");
                write(directory, name + "/old.ts", "export const old = 1\n");
            }
            commit(git);
            FileUtils.delete(new File(directory, "a/old.ts"));
            FileUtils.deleteDirectory(new File(directory, "removed"));
            FileUtils.delete(new File(directory, "b/merged/package.json"));
            write(directory, "b/merged/kept.ts", "export const kept = 2\n");
            FileUtils.delete(new File(directory, "group/package.json"));
            FileUtils.delete(new File(directory, "group/kept/old.ts"));
            write(directory, "b/kept.ts", "export const kept = 2\n");
            args.setCommitId(commit(git));
            args.setGit(git.getRepository());

            NodeCommitBuild build = new NodeCommitBuild(args, false, Optional.empty(), fetch, new SlfLogFactory());
            build.modules();

            Map<String, Set<Path>> changed = Maps.newHashMap();
            build.changedSources().forEach((pkg, files) -> changed.put(pkg.getId(), files));
            assertEquals(Map.of("a", Set.of(), "b", Set.of(Path.of("kept.ts"), Path.of("merged/kept.ts")), "group/kept", Set.of()), changed, "and the root lost nothing of its own with a removed package");
        }
    }
    private static String commit(Git git) throws Exception {
        git.add().addFilepattern(".").call();
        return git.commit().setAll(true).setSign(false).setMessage("change").setAuthor("jane", "jane@example.com").setCommitter("jane", "jane@example.com").call().name();
    }
    private static void write(File directory, String name, String text) throws IOException {
        FileUtils.writeStringToFile(new File(directory, name), text, StandardCharsets.UTF_8);
    }
}
