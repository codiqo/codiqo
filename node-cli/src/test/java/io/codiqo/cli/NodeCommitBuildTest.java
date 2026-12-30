package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.util.Optional;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
}
