package io.codiqo.submit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.model.CommitIndexBatchModel;
import io.codiqo.client.model.CommitModel;
import io.codiqo.client.model.ProjectModel;
import io.codiqo.util.RepositoryUrls;

/** The commit index both plugins run, against a git repository and Codiqo kept in memory. */
class CommitIndexRunTest {
    private static final String MAIN = "main";
    private static final String ALICE = "alice@example.com";
    private static final String BUILD_URL = "https://git.example.com/team/app.git";

    @TempDir
    Path tempDir;

    @TempDir
    Path outputDir;

    private Git git;
    private RevCommit first;
    private RevCommit second;
    private RevCommit third;
    private InMemoryCodiqoServer codiqo;

    @BeforeEach
    void initRepo() throws Exception {
        git = Git.init().setInitialBranch(MAIN).setDirectory(tempDir.toFile()).call();
        first = commitAs("a.txt", "first", ALICE);
        second = commitAs("b.txt", "second", ALICE);
        third = commitAs("c.txt", "third", ALICE);
        codiqo = new InMemoryCodiqoServer();
    }
    @AfterEach
    void closeRepo() {
        git.close();
    }
    @Test
    void theListingOfTheServerIsWrittenAndGivenBack() throws Exception {
        codiqo.missing.addAll(List.of(third.getName(), first.getName()));

        List<String> listed = run(new RunArgs(), Optional.of(codiqo));

        assertEquals(List.of(third.getName(), first.getName()), listed);
        assertEquals(listed, Files.readAllLines(outputDir.resolve("missing-analyses.txt"), StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(outputDir.resolve("index-metadata.properties")), "the GitHub Action reads it for its cache key");
        assertEquals(List.of(Pair.of(MAIN, new RunArgs().getMissingAnalysesLimit())), codiqo.listings);
    }
    @Test
    void theCommitsGoInBatchesOfTheSettingEachWithTheProject() throws Exception {
        RunArgs args = new RunArgs();
        args.setIndexBatchSize(2);

        run(args, Optional.of(codiqo));

        assertEquals(List.of(List.of(third.getName(), second.getName()), List.of(first.getName())), codiqo.batches.stream().map(CommitIndexRunTest::shas).toList());
        assertEquals(List.of("com.example:app", "com.example:app"), codiqo.batches.stream().map(batch -> batch.getProject().getCode()).toList());
    }
    @Test
    void theConfiguredBranchIsAskedAbout() throws Exception {
        git.branchCreate().setName("release").call();
        RunArgs args = new RunArgs();
        args.setBranch(" release ");

        run(args, Optional.of(codiqo));

        assertEquals("release", codiqo.listings.iterator().next().getLeft());
    }
    /** a CI checkout is a detached HEAD, where git names no branch: the repository's default one is asked about */
    @Test
    void aDetachedHeadIsAskedAboutAsTheDefaultBranch() throws Exception {
        detachWithOriginHead();

        run(new RunArgs(), Optional.of(codiqo));

        assertEquals(MAIN, codiqo.listings.iterator().next().getLeft());
    }
    @Test
    void aDetachedHeadWithNoDefaultBranchFailsNamingTheSetting() throws Exception {
        git.checkout().setName(second.getName()).call();

        IllegalStateException err = assertThrows(IllegalStateException.class, () -> run(new RunArgs(), Optional.of(codiqo)));

        assertTrue(Strings.CS.contains(err.getMessage(), "codiqo.branch"), err.getMessage());
        assertTrue(codiqo.batches.isEmpty());
    }
    @Test
    void onlyTheCommitsOfTheWindowAreIndexed() throws Exception {
        RevCommit old = commitAs("old.txt", "older than the window", ALICE, Instant.now().minus(Period.ofDays(800)));
        RunArgs args = new RunArgs();
        args.setCommitWindow("P1Y");

        run(args, Optional.of(codiqo));

        List<String> indexed = shas(codiqo.batches.iterator().next());
        assertEquals(List.of(third.getName(), second.getName(), first.getName()), indexed);
        assertFalse(indexed.contains(old.getName()));
    }
    /** a local dump loop has no server to ask, so it gets the whole window, less what the analysis would only exclude */
    @Test
    void withoutAServerEveryCommitOfTheWindowButAnExcludedAuthorsIsWritten() throws Exception {
        RevCommit bot = commitAs("d.txt", "bump a dependency", "dependabot[bot]@users.noreply.github.com");

        List<String> listed = run(new RunArgs(), Optional.empty());

        assertEquals(List.of(third.getName(), second.getName(), first.getName()), listed);
        assertFalse(listed.contains(bot.getName()));
        assertEquals(listed, Files.readAllLines(outputDir.resolve("missing-analyses.txt"), StandardCharsets.UTF_8));
    }
    /** a Jenkins detached checkout of a mirror has no git remote, so the build's own repository URLs name the project */
    @Test
    void theBuildsRepositoryUrlsNameTheProjectOnlyWhenTheCloneHasNoRemote() throws Exception {
        run(new RunArgs(), Optional.of(codiqo));
        ProjectModel withoutRemote = codiqo.batches.iterator().next().getProject();

        git.remoteAdd().setName(Constants.DEFAULT_REMOTE_NAME).setUri(new URIish("git@github.com:example/app.git")).call();
        codiqo.batches.clear();
        run(new RunArgs(), Optional.of(codiqo));
        ProjectModel withRemote = codiqo.batches.iterator().next().getProject();

        assertEquals(List.of(RepositoryUrls.toUri(BUILD_URL)), withoutRemote.getRepositoryUrls());
        assertEquals(List.of(RepositoryUrls.toUri("git@github.com:example/app.git")), withRemote.getRepositoryUrls());
        assertEquals(MAIN, withoutRemote.getDefaultBranch());
        assertEquals("app", withoutRemote.getName());
    }
    /** a build URL that cannot be parsed is not cleaned by the parse, so the log line cleans it itself */
    @Test
    void aRepositoryUrlThatCannotBeParsedIsLoggedWithoutItsCredentials() throws Exception {
        List<String> warnings = Lists.newArrayList();
        Log log = new NoopLog() {
            @Override
            public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
                warnings.add(ArrayUtils.isEmpty(formatArgs) ? message : String.format(message, formatArgs));
            }
            @Override
            public void log(Level level, String message, Object... formatArgs) {
                logEx(level, message, formatArgs, null);
            }
        };

        CommitIndexRun.builder()
                .repository(git.getRepository())
                .args(new RunArgs())
                .projectCode("com.example:app")
                .projectName("app")
                .fallbackRepositoryUrls(Map.of("project.scm.url", "https://ci-token:glcbt-secret@git.example.com/%zz"))
                .server(Optional.of(codiqo))
                .outputFile(outputDir.resolve("missing-analyses.txt"))
                .metadataFile(outputDir.resolve("index-metadata.properties"))
                .log(log)
                .build()
                .run();

        assertTrue(warnings.stream().anyMatch(warning -> warning.contains("https://git.example.com/%zz")), warnings.toString());
        assertTrue(warnings.stream().noneMatch(warning -> warning.contains("glcbt-secret")), warnings.toString());
    }
    @Test
    void aHaltedProjectFailsTheIndexBeforeAnythingIsWritten() {
        codiqo.halted = true;

        assertThrows(ProjectHaltedException.class, () -> run(new RunArgs(), Optional.of(codiqo)));
        assertFalse(Files.exists(outputDir.resolve("missing-analyses.txt")), "an old list would start the per-commit runs");
    }
    private List<String> run(RunArgs args, Optional<CodiqoServer> server) throws Exception {
        return CommitIndexRun.builder()
                .repository(git.getRepository())
                .args(args)
                .projectCode("com.example:app")
                .projectName("app")
                .fallbackRepositoryUrls(Map.of("project.scm.url", BUILD_URL))
                .server(server)
                .outputFile(outputDir.resolve("missing-analyses.txt"))
                .metadataFile(outputDir.resolve("index-metadata.properties"))
                .log(new NoopLog())
                .build()
                .run();
    }
    /** HEAD at a commit, with origin's HEAD naming main, as a CI checkout of a pushed commit leaves the clone */
    private void detachWithOriginHead() throws Exception {
        RefUpdate originMain = git.getRepository().updateRef(Constants.R_REMOTES + Constants.DEFAULT_REMOTE_NAME + "/" + MAIN);
        originMain.setNewObjectId(third);
        originMain.update();
        git.getRepository().updateRef(Constants.R_REMOTES + Constants.DEFAULT_REMOTE_NAME + "/" + Constants.HEAD)
                .link(Constants.R_REMOTES + Constants.DEFAULT_REMOTE_NAME + "/" + MAIN);
        git.checkout().setName(third.getName()).call();
    }
    private RevCommit commitAs(String path, String message, String email) throws Exception {
        return commitAs(path, message, email, Instant.now());
    }
    private RevCommit commitAs(String path, String message, String email, Instant when) throws Exception {
        Files.writeString(tempDir.resolve(path), message, StandardCharsets.UTF_8);
        git.add().addFilepattern(path).call();
        PersonIdent author = new PersonIdent("Author", email, when, ZoneOffset.UTC);
        return git.commit().setMessage(message).setAuthor(author).setCommitter(author).call();
    }
    private static List<String> shas(CommitIndexBatchModel batch) {
        return batch.getCommits().stream().map(CommitModel::getSha).toList();
    }

    private static class NoopLog implements Log {
        @Override
        public boolean isLoggable(Level level) {
            return false;
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
        }
        @Override
        public void log(Level level, String message, Object... formatArgs) {
        }
        @Override
        public int numErrors() {
            return 0;
        }
    }
}
