package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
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
            commit = commit(git, Map.of("package.json", "{\"name\": \"shop\"}", "price.ts", "export const price = (n: number) => n * 2\n"));
        }
        File output = new File(directory, "output");
        Files.createSymbolicLink(directory.toPath().resolve("shop"), repository.toPath());
        String relative = Path.of("").toAbsolutePath().relativize(directory.toPath()) + "/" + written;

        analyze(relative, output);

        JsonNode submission = JsonMapper.shared().readTree(new File(output, "submitted-" + commit + ".json"));
        assertEquals(name, submission.at("/project/name").asString());
        assertEquals("price(n: number)", submission.at("/files/1/codeUnits/0/name").asString());
    }
    /** the offsets differ between the file and the text PMD makes of it, whose line ends it changes */
    @Test
    void aFunctionTheCommitCopiedIsReported(@TempDir File directory) throws Exception {
        String body = IntStream.range(0, 20).mapToObj(i -> "  price = price * rate + " + i + "\r\n").collect(Collectors.joining()) + "  return price\r\n}\r\n";
        File repository = new File(directory, "shop");
        String commit;
        try (Git git = Git.init().setDirectory(repository).call()) {
            commit(git, Map.of("package.json", "{\"name\": \"shop\"}", "tax.ts", "export const rate = () => 2\r\n\r\nexport function tax(price, rate) {\r\n" + body));
            commit = commit(git, Map.of("duty.ts", "export const free = () => 0\r\n\r\nexport function duty(price, rate) {\r\n" + body));
        }
        File output = new File(directory, "output");

        analyze(repository.getPath(), output);

        JsonNode duplication = JsonMapper.shared().readTree(new File(output, "submitted-" + commit + ".json")).at("/duplication");
        assertEquals("[{\"affectedSignature\":\"duty\",\"sourceSignatures\":[\"tax\"]}]", duplication.at("/clonesFromExisting").toString());
    }
    /** a generated file is not scored, and with its own lines unknown to the scorer a function in it would pass for one that was there before */
    @ParameterizedTest
    @CsvSource({ "true, 1", "false, 0" })
    void aGeneratedFileOfTheCommitIsNoSourceOfACopy(boolean generatedBefore, int copies, @TempDir File directory) throws Exception {
        String body = IntStream.range(0, 20).mapToObj(i -> "  total" + i + " += price * rate" + i + "\n").collect(Collectors.joining()) + "}\n";
        Map<String, String> generated = Map.of("client.ts", "// @generated\nexport function tax(price, rate) {\n" + body);
        Map<String, String> written = Map.of("duty.ts", "export function duty(price, rate) {\n" + body);
        File repository = new File(directory, "shop");
        String commit;
        try (Git git = Git.init().setDirectory(repository).call()) {
            commit(git, Map.of("package.json", "{\"name\": \"shop\"}"));
            if (generatedBefore) {
                commit(git, generated);
                commit = commit(git, written);
            } else {
                commit = commit(git, Map.of("client.ts", generated.get("client.ts"), "duty.ts", written.get("duty.ts")));
            }
        }
        File output = new File(directory, "output");

        analyze(repository.getPath(), output);

        JsonNode duplication = JsonMapper.shared().readTree(new File(output, "submitted-" + commit + ".json")).at("/duplication");
        assertEquals(copies, duplication.at("/clones").size(), duplication.toString());
    }
    /** wanting neither tests nor lint, the analysis installs nothing */
    private static void analyze(String repository, File output) throws Exception {
        AnalyzeCommit.main(new String[] { repository, "HEAD", output.getPath(), "codiqo.ignoreCoverage=true", "codiqo.ignoreDiagnostics=true" });
    }
    private static String commit(Git git, Map<String, String> files) throws Exception {
        for (Map.Entry<String, String> file : files.entrySet()) {
            FileUtils.writeStringToFile(new File(git.getRepository().getWorkTree(), file.getKey()), file.getValue(), StandardCharsets.UTF_8);
        }
        git.add().addFilepattern(".").call();
        return git.commit().setSign(false).setMessage("add").setAuthor("jane", "jane@example.com").setCommitter("jane", "jane@example.com").call().name();
    }
}
