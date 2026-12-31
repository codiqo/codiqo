package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AnalyzeCommitTest {
    /** as whoever stands in it names it, through a link too, while the clone is made from another directory */
    @ParameterizedTest
    @CsvSource({ "shop/., shop", "shop/../1234, 1234" })
    void aRepositoryIsFoundByARelativePath(String written, String name, @TempDir File directory) throws Exception {
        File repository = new File(directory, "checkouts/1234");
        String commit;
        try (Git git = Git.init().setDirectory(repository).call()) {
            FileUtils.writeStringToFile(new File(repository, "package.json"), "{\"name\": \"shop\"}", StandardCharsets.UTF_8);
            FileUtils.writeStringToFile(new File(repository, "price.ts"), "export const price = (n: number) => n * 2\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            commit = git.commit().setSign(false).setMessage("add").setAuthor("jane", "jane@example.com").setCommitter("jane", "jane@example.com").call().name();
        }
        File output = new File(directory, "output");
        Files.createSymbolicLink(directory.toPath().resolve("shop"), repository.toPath());
        String relative = Path.of("").toAbsolutePath().relativize(directory.toPath()) + "/" + written;

        AnalyzeCommit.main(new String[] { relative, "HEAD", output.getPath(), "tools=false" });

        JsonNode submission = JsonMapper.shared().readTree(new File(output, "submitted-" + commit + ".json"));
        assertEquals(name, submission.at("/project/name").asString());
        assertEquals("price(n: number)", submission.at("/files/1/codeUnits/0/name").asString());
    }
}
