package io.codiqo.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.io.filefilter.TrueFileFilter;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.submit.outcome.AnalysedProject;
import tools.jackson.databind.JsonNode;

class NodeCliTest {
    private static final String REMOTE = "https://x-access-token:job-token@github.com/acme/shop.git";

    /** the remote's token never leaves, and the listing the next step reads holds what the server lacks */
    @Test
    void theIndexSendsTheHistoryAndListsWhatIsMissing(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        Path listed = directory.toPath().resolve("missing.txt");
        try (Git git = repository(repository, REMOTE); CodiqoStub codiqo = new CodiqoStub()) {
            String first = commit(git, Map.of("price.ts", "export const price = 1\n"));
            String second = commit(git, Map.of("price.ts", "export const price = 2\n"));
            codiqo.lacks(second);

            run(repository, codiqo, "index-commits", "codiqo.missingAnalysesOutputFile=" + listed, "codiqo.indexMetadataFile=" + directory.toPath().resolve("index.properties"));

            JsonNode batch = codiqo.sent("POST /api/v1/projects/acme:shop/commits");
            assertEquals("shop", batch.at("/project/name").asString());
            assertEquals("[\"https://github.com/acme/shop.git\"]", batch.at("/project/repositoryUrls").toString());
            assertEquals(List.of(second, first), batch.at("/commits").valueStream().map(commit -> commit.get("sha").asString()).toList());
            assertEquals(List.of(second), Files.readAllLines(listed));
        }
    }
    @Test
    void aCommitWithNothingToAnalyseIsExcluded(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        try (Git git = repository(repository, REMOTE); CodiqoStub codiqo = new CodiqoStub()) {
            String commit = commit(git, Map.of("README.txt", "how to run the shop\n"));

            run(repository, codiqo, "submit-commit-analysis", "codiqo.commitId=" + commit, "codiqo.outputDirectory=" + new File(directory, "output"));

            assertEquals("NO_ANALYZABLE_DIFF", codiqo.sent("PATCH /api/v1/projects/acme:shop/commits/" + commit + "/exclude").get("category").asString());
        }
    }
    /** with the commit's own Node and a frozen install, which a workspace without dependencies needs no registry for */
    @Test
    void aCommitIsAnalysedAndSent(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        File output = new File(directory, "output");
        try (Git git = repository(repository, REMOTE); CodiqoStub codiqo = new CodiqoStub()) {
            commit(git, Map.of(
                    ".nvmrc", RunArgs.ANALYSIS_NODE_VERSION,
                    "package.json", "{\"name\": \"root\", \"version\": \"1.0.0\", \"scripts\": {\"generate\": \"echo prices generated\"}}",
                    "package-lock.json", "{\"name\": \"root\", \"version\": \"1.0.0\", \"lockfileVersion\": 3, \"packages\": {\"\": {\"name\": \"root\", \"version\": \"1.0.0\"}}}"));
            String commit = commit(git, Map.of("price.ts", "export const price = (n: number) => n * 2\n"));
            Path progress = directory.toPath().resolve("progress.tsv");

            run(repository, codiqo, "submit-commit-analysis", "codiqo.commitId=" + commit, "codiqo.outputDirectory=" + output, "codiqo.review=false", "codiqo.buildProgressFile=" + progress);

            JsonNode submission = codiqo.sent("POST /api/v1/analyses/uploads");
            assertEquals("acme:shop", submission.at("/project/code").asString(), submission.toPrettyString());
            assertEquals("codiqo-node-cli", submission.at("/client/name").asString());
            assertEquals("price(n: number)", codiqo.sent("PUT /api/v1/analyses/uploads/" + CodiqoStub.UPLOAD + "/files").at("/files/0/codeUnits/0/name").asString());
            assertTrue(FileUtils.readFileToString(new File(output, "install-" + commit + ".log"), StandardCharsets.UTF_8).contains("up to date"));
            File prepared = FileUtils.listFiles(new File(output, "reports-" + commit), FileFilterUtils.nameFileFilter("prepare.log"), TrueFileFilter.INSTANCE).iterator().next();
            assertTrue(FileUtils.readFileToString(prepared, StandardCharsets.UTF_8).contains("prices generated"));
            assertEquals(List.of("install", "tests"), Files.readAllLines(progress).stream().filter(line -> line.contains("STAGE_FINISHED")).map(line -> StringUtils.split(line, '\t')[2]).limit(2).toList());
        }
    }
    /** the switch is as strict as a setting, which reads "yes" too: read as false, it would send the source it was to hide */
    @Test
    void aProjectThatHidesItsSourceSendsNone(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        try (Git git = repository(repository, REMOTE); CodiqoStub codiqo = new CodiqoStub()) {
            String commit = commit(git, Map.of("price.ts", "export const price = (n: number) => n * 2\n"));
            List<String> sourcesOnly = List.of("codiqo.review=false", "codiqo.ignoreCoverage=true", "codiqo.ignoreDiagnostics=true");
            List<String> hidden = List.of("codiqo.sourceHidden=yes", "codiqo.sourceHashKey=" + StringUtils.repeat('k', 64));
            List<String> run = List.of("codiqo.commitId=" + commit, "codiqo.outputDirectory=" + new File(directory, "output"));

            run(repository, codiqo, "submit-commit-analysis", Stream.of(run, sourcesOnly, hidden).flatMap(List::stream).toArray(String[]::new));

            String files = codiqo.sent("PUT /api/v1/analyses/uploads/" + CodiqoStub.UPLOAD + "/files").toString();
            assertFalse(files.contains("price"), files);
        }
    }
    /** a CI passes a variable it lost as a blank value */
    @ParameterizedTest
    @ValueSource(strings = { "codiqo.sourceHidden=ture", "codiqo.sourceHidden=", "codiqo.sourceHidden", "codiqo.sourceHashKey= ", "codiqo.apiUrl=", "codiqo.apiKey=" })
    void whatNobodyCanReadIsRefused(String argument) {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> NodeCli.access(new Arguments(List.of(argument)), new SlfLogFactory().getLogger(NodeCli.class)).server(new RunArgs(), "acme:shop"));

        assertTrue(err.getMessage().startsWith(StringUtils.substringBefore(argument, "=")), err.getMessage());
    }
    /** taken for the key itself, the variable's name would hash every name of the project under something anybody can read */
    @Test
    void aKeyInAVariableNobodySetsIsNoKey() {
        Arguments arguments = new Arguments(List.of("codiqo.sourceHidden=true", "codiqo.sourceHashKey=env:CODIQO_TEST_VARIABLE_NOBODY_SETS"));

        assertThrows(IllegalArgumentException.class, () -> NodeCli.access(arguments, new SlfLogFactory().getLogger(NodeCli.class)).server(new RunArgs(), "acme:shop"));
    }
    /** a run killed from outside leaves its last words in the log, and no exception to halt the project with */
    @Test
    void aKilledRunHaltsTheProjectWithTheEndOfItsLog(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        Path log = Files.writeString(directory.toPath().resolve("submit.log"), StringUtils.repeat('x', 100_000) + "\ntests of the shop\nKilled: 9\n");
        try (Git git = repository(repository, REMOTE); CodiqoStub codiqo = new CodiqoStub()) {
            String commit = commit(git, Map.of("price.ts", "export const price = 1\n"));
            List<String> halt = List.of("codiqo.commitId=" + commit, "codiqo.haltReason=the step reached its deadline", "codiqo.haltLogFile=" + log);

            run(repository, codiqo, "halt-project", halt.toArray(String[]::new));

            JsonNode sent = codiqo.sent("POST /api/v1/projects/acme:shop/halt");
            assertEquals("the step reached its deadline", sent.get("reason").asString());
            assertEquals("tests of the shop\nKilled: 9\n", sent.get("detail").asString(), "a line cut in two may hold half a secret, which nothing recognises");

            Files.writeString(log, StringUtils.repeat('x', 100_000) + " jest price.test.ts\n");
            run(repository, codiqo, "halt-project", halt.toArray(String[]::new));
            assertEquals("jest price.test.ts\n", codiqo.sent("POST /api/v1/projects/acme:shop/halt").get("detail").asString(), "one long line, such as a command with hundreds of files, still tells what ran last");

            run(repository, codiqo, "halt-project", Stream.concat(halt.stream(), Stream.of("codiqo.sourceHidden=", "codiqo.sourceHashKey=")).toArray(String[]::new));
            assertTrue(codiqo.sent("POST /api/v1/projects/acme:shop/halt").path("detail").asString(StringUtils.EMPTY).isEmpty(), "a CI that lost both variables may belong to a project that hides its source");

            codiqo.refuses("/halt");
            assertThrows(IOException.class, () -> run(repository, codiqo, "halt-project", halt.toArray(String[]::new)), "a halt nobody recorded lets the next run pay for the review again");
        }
    }
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "https://github.com/acme/shop.git, acme:shop, shop",
            "https://github.com/acme/shop.git/, acme:shop, shop",
            "ssh://git.example.com/acme/shop/.git, acme:shop, shop",
            "git@github.com:acme/shop.js, acme:shop.js, shop.js",
            "ssh://git@gitlab.example.com:2222/acme/web/shop, acme:web:shop, shop",
            "https://gitlab.example.com/acme.web/shop.git, acme.web:shop, shop",
            "https://git.example.com/shop.git, shop, shop",
            "none, checkout, checkout" })
    void aProjectIsNamedByItsRepository(String remote, String code, String name, @TempDir File directory) throws Exception {
        try (Git git = repository(new File(directory, "checkout"), remote)) {
            AnalysedProject project = NodeCli.project(git.getRepository());

            assertEquals(code, project.getCode());
            assertEquals(name, project.getName());
        }
    }
    /** what a mirror or a fork is called differs between two clones, and their commits would become two projects */
    @Test
    void aProjectIsNamedByOriginWhateverElseIsDeclaredBeforeIt(@TempDir File directory) throws Exception {
        try (Git git = repository(new File(directory, "checkout"), StringUtils.EMPTY)) {
            git.remoteAdd().setName("backup").setUri(new URIish("https://git.example.com/mirrors/shop.git")).call();
            assertEquals("mirrors:shop", NodeCli.project(git.getRepository()).getCode());

            git.remoteAdd().setName("origin").setUri(new URIish(REMOTE)).call();
            assertEquals("acme:shop", NodeCli.project(git.getRepository()).getCode());
        }
    }
    @Test
    void aCommandNobodyKnowsIsAnsweredWithTheOnesThereAre(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        try (Git _ = repository(repository, REMOTE)) {
            for (List<String> given : List.of(List.of("index"), List.<String>of())) {
                IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> NodeCli.run(repository, given, new SlfLogFactory()));

                assertTrue(err.getMessage().endsWith("is none of index-commits, submit-commit-analysis and halt-project"), err.getMessage());
            }
        }
    }
    @Test
    void aCommandWithoutACredentialSaysHowToGiveOne(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        try (Git git = repository(repository, REMOTE)) {
            String commit = commit(git, Map.of("price.ts", "export const price = 1\n"));
            List<String> given = List.of("halt-project", "codiqo.commitId=" + commit, "codiqo.apiKey=env:NO_SUCH_VARIABLE_IS_SET", "codiqo.haltReason=stopped");

            IOException err = assertThrows(IOException.class, () -> NodeCli.run(repository, given, new SlfLogFactory()));

            assertTrue(err.getMessage().contains("codiqo.apiKey"), err.getMessage());
            assertFalse(err.getMessage().contains("job-token"), err.getMessage());
        }
    }
    /** a CI gives every build tool the same settings, and its default for this one is on */
    @Test
    void hotspotsStayOff() {
        assertFalse(new Arguments(List.of("codiqo.hotspots=true")).runArgs().isHotspotsEnabled());
    }
    /** its logs and reports would else be written into the checkout */
    @Test
    void aSubmissionNeedsAnOutputDirectory(@TempDir File directory) throws Exception {
        File repository = new File(directory, "checkout");
        try (Git git = repository(repository, REMOTE); CodiqoStub codiqo = new CodiqoStub()) {
            String commit = commit(git, Map.of("price.ts", "export const price = 1\n"));

            IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> run(repository, codiqo, "submit-commit-analysis", "codiqo.commitId=" + commit));

            assertEquals("codiqo.outputDirectory is required", err.getMessage());
        }
    }
    private static void run(File repository, CodiqoStub codiqo, String command, String... arguments) throws Exception {
        /** a CI gives every command the same settings, whether or not the command has a use for one */
        List<String> given = Lists.newArrayList(command, "codiqo.apiUrl=" + codiqo.url(), "codiqo.apiKey=" + CodiqoStub.API_KEY, "codiqo.prepareScript=generate");
        given.addAll(List.of(arguments));
        NodeCli.run(repository, given, new SlfLogFactory());
    }
    private static Git repository(File directory, String remote) throws Exception {
        Git toReturn = Git.init().setDirectory(directory).setInitialBranch("main").call();
        if (StringUtils.isNotEmpty(remote)) {
            toReturn.remoteAdd().setName("origin").setUri(new URIish(remote)).call();
        }
        return toReturn;
    }
    private static String commit(Git git, Map<String, String> files) throws Exception {
        for (Map.Entry<String, String> file : files.entrySet()) {
            FileUtils.writeStringToFile(new File(git.getRepository().getWorkTree(), file.getKey()), file.getValue(), StandardCharsets.UTF_8);
        }
        git.add().addFilepattern(".").call();
        return git.commit().setSign(false).setMessage("add").setAuthor("jane", "jane@example.com").setCommitter("jane", "jane@example.com").call().name();
    }
}
