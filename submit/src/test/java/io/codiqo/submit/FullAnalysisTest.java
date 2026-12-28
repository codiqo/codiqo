package io.codiqo.submit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;

import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.submit.outcome.AnalysedProject;
import io.codiqo.util.JGit;

/** The full analysis through its interface, over a real repository and language processors that start no server. */
class FullAnalysisTest {
    private static final PersonIdent AUTHOR = new PersonIdent("Author", "author@example.com");
    private static final String FILE = "src/main/java/a/A.java";

    @TempDir
    Path tempDir;

    /**
     * The uncommitted changes' commit object is referenced by no branch, so the branch checked out, which the goal hands
     * in, is the only branch the submission names.
     */
    @Test
    void theCheckedOutBranchNamesTheBranchOfACommitNoBranchReferences() throws Exception {
        try (Git git = Git.init().setInitialBranch("main").setDirectory(tempDir.resolve("repo").toFile()).call()) {
            commit(git, "class A {}");
            RevCommit changes = commit(git, "class A { int a; }");
            git.reset().setMode(ResetType.SOFT).setRef("HEAD~1").call();

            RunArgs args = new RunArgs();
            args.setGit(git.getRepository());
            args.setCommitId(changes.getName());
            args.setOutputDirectory(tempDir.resolve("output").toFile());
            assertEquals(List.of(), JGit.branchesContaining(git.getRepository(), changes.getName()), "git finds no branch for the commit");

            FullAnalysis.Result result = FullAnalysis.builder()
                    .args(args)
                    .modules(ModuleSet.of())
                    .languages(new ScriptedLanguages(Lists.newArrayList(), DefaultLanguageProcessors.supportedExtensions(new RunArgs())))
                    .logFactory(StubAnalysis.LOGS)
                    .project(new AnalysedProject("com.example:app", "app", new ClientInfoModel()))
                    .checkedOutBranch(Optional.of("main"))
                    .dependencies(_ -> List.of())
                    .summary(_ -> { })
                    .output(new OutputSerializer(true, StubAnalysis.LOGS.getLogger(OutputSerializer.class)))
                    .build()
                    .run();

            FullAnalysis.Analysed analysed = assertInstanceOf(FullAnalysis.Analysed.class, result);
            assertEquals(List.of("main"), analysed.getContext().getSubmissionModel().getCommit().getBranches());
        }
    }
    private RevCommit commit(Git git, String content) throws Exception {
        Path file = git.getRepository().getWorkTree().toPath().resolve(FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        git.add().addFilepattern(FILE).call();
        return git.commit().setMessage("change " + FILE).setAuthor(AUTHOR).setCommitter(AUTHOR).setSign(false).call();
    }
}
