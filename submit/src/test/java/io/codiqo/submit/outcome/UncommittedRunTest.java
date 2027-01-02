package io.codiqo.submit.outcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.StoredConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;

import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.client.model.AnalysisResultModel;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.llm.review.LocalReview;
import io.codiqo.llm.review.LocalReviewModels;
import io.codiqo.llm.review.LocalReviewer;
import io.codiqo.llm.review.ReviewVerdict;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.InMemoryCodiqoServer;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.ScriptedLanguages;
import io.codiqo.submit.review.BackgroundReview;
import io.codiqo.submit.review.LocalReviewRun;
import io.codiqo.util.DownloadFailedException;

/**
 * An uncommitted run through its interface, against Codiqo kept in memory and language processors that start no language
 * server: what it does with the developer's changes, and in which order it does what costs something.
 */
class UncommittedRunTest {
    private static final LogFactory LOGS = new SlfLogFactory();
    private static final String FOO = "src/main/java/a/Foo.java";

    @TempDir
    Path tempDir;

    /** what the server, the build tool, the language processors and the review were asked to do, in that order */
    private final List<String> steps = Lists.newArrayList();
    private final InMemoryCodiqoServer server = new InMemoryCodiqoServer(steps);
    private Optional<IOException> downloadFailure = Optional.empty();
    private Git git;

    @BeforeEach
    void initRepo() throws Exception {
        git = Git.init().setInitialBranch("main").setDirectory(tempDir.resolve("repo").toFile()).call();
        configure("name", "dev");
        configure("email", "dev@example.test");
        write(FOO, "class Foo {}\n");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("first").setSign(false).call();
    }
    @AfterEach
    void closeRepo() {
        git.close();
    }
    /** the review is paid for once it starts, so the login and the download, which can fail, come before it */
    @Test
    void theReviewStartsOnlyOnceNothingCheapCanFailAnyMore() throws Exception {
        write(FOO, "class Foo { int x; }\n");

        assertInstanceOf(UncommittedOutcome.Scored.class, run(true, succeeded()));

        assertEquals(List.of("modules", "login", "download", "review", "load", "index", "identify", "capture", "close languages", "close downloads", "submit"), steps);
        assertEquals(List.of(FOO), server.uncommitted.iterator().next().getFiles().stream().map(FileChangeModel::getPath).toList());
        assertTrue(Objects.nonNull(server.uncommitted.iterator().next().getLocalReview()), "the submission carries its review");
    }
    @Test
    void aFailedDownloadCostsNoReview() throws Exception {
        write(FOO, "class Foo { int x; }\n");
        downloadFailure = Optional.of(new DownloadFailedException("the language server could not be downloaded", new IOException("connection reset")));

        assertThrows(DownloadFailedException.class, () -> run(true, succeeded()));

        assertEquals(List.of("modules", "login", "download", "close languages", "close downloads"), steps);
    }
    @Test
    void changesTheAnalysisDoesNotReadEndTheRunBeforeTheLogin() throws Exception {
        write("README.md", "# Foo\n");

        UncommittedOutcome.NothingToSubmit nothing = assertInstanceOf(UncommittedOutcome.NothingToSubmit.class, run(true, succeeded()));

        assertTrue(Strings.CS.contains(nothing.getReason(), "README.md"), nothing.getReason());
        assertEquals(List.of(), steps);
    }
    @Test
    void aCleanWorkingTreeEndsTheRunBeforeTheLogin() throws Exception {
        UncommittedOutcome.NothingToSubmit nothing = assertInstanceOf(UncommittedOutcome.NothingToSubmit.class, run(true, succeeded()));

        assertEquals("the working tree has no uncommitted changes", nothing.getReason());
        assertEquals(List.of(), steps);
    }
    /** a run that submits nothing needs no login and spends nothing on a review */
    @Test
    void aLocalRunOnlyAnalyses() throws Exception {
        write(FOO, "class Foo { int x; }\n");

        assertInstanceOf(UncommittedOutcome.KeptLocal.class, run(false, succeeded()));

        assertEquals(List.of("modules", "download", "load", "index", "identify", "capture", "close languages", "close downloads"), steps);
    }
    @Test
    void aFailedReviewSendsNothing() throws Exception {
        write(FOO, "class Foo { int x; }\n");

        UncommittedOutcome.ReviewFailed failed = assertInstanceOf(UncommittedOutcome.ReviewFailed.class,
                run(true, new ReviewVerdict.CommitFailure(new IOException("the coordinator started no reviewer"))));

        assertTrue(Strings.CS.contains(failed.getVerdict().getReason(), "the coordinator started no reviewer"), failed.getVerdict().getReason());
        assertEquals(List.of(), server.uncommitted);
        assertEquals(List.of(), server.halts, "an uncommitted run halts nothing");
        assertTrue(server.exclusions.isEmpty());
    }
    @Test
    void changesTheServerCouldNotScoreAreAFailedScoring() throws Exception {
        write(FOO, "class Foo { int x; }\n");
        server.scoring = AnalysisResultModel.StatusEnum.FAILED;

        assertInstanceOf(UncommittedOutcome.ScoringFailed.class, run(true, succeeded()));
    }
    @Test
    void changesNotScoredWithinTheWaitAreStillScoring() throws Exception {
        write(FOO, "class Foo { int x; }\n");
        server.scoring = AnalysisResultModel.StatusEnum.PROCESSING;

        assertInstanceOf(UncommittedOutcome.StillScoring.class, run(true, succeeded()));
    }
    /** git refuses an identity whose name is set to nothing, whatever the machine's own configuration says */
    @Test
    void changesNobodyCanBeCreditedWithAreAnalysedOnlyLocally() throws Exception {
        assumeTrue(Objects.isNull(System.getenv("GIT_AUTHOR_NAME")), "git takes the author from the environment here");
        write(FOO, "class Foo { int x; }\n");
        configure("name", StringUtils.EMPTY);

        IllegalStateException err = assertThrows(IllegalStateException.class, () -> run(true, succeeded()));
        assertTrue(Strings.CS.contains(err.getMessage(), "git config user.email"), err.getMessage());
        assertEquals(List.of(), steps);

        assertInstanceOf(UncommittedOutcome.KeptLocal.class, run(false, succeeded()));
    }
    private UncommittedOutcome run(boolean submit, ReviewVerdict verdict) throws Exception {
        RunArgs args = new RunArgs();
        args.setGit(git.getRepository());
        args.setIncludeUntracked(true);
        args.setOutputDirectory(tempDir.resolve("output").toFile());

        return UncommittedRun.builder()
                .args(args)
                .server(Optional.<CodiqoServer> of(server).filter(_ -> submit))
                .scoringTimeout(Duration.ofSeconds(1))
                .modules(() -> {
                    steps.add("modules");
                    return ModuleSet.of();
                })
                .project(new AnalysedProject("com.example:app", "app", new ClientInfoModel()))
                .reviews((_, _, _, logFactory) -> {
                    steps.add("review");
                    return LocalReviewRun.of(BackgroundReview.start(() -> verdict), List.of(), logFactory);
                })
                .languages((_, _) -> new Languages())
                .dependencies(_ -> List.of())
                .summary(_ -> { })
                .output(new OutputSerializer(true, LOGS.getLogger(OutputSerializer.class)))
                .logFactory(LOGS)
                .build()
                .run();
    }
    private void configure(String key, String value) throws IOException {
        StoredConfig config = git.getRepository().getConfig();
        config.setString("user", null, key, value);
        config.save();
    }
    private void write(String path, String content) throws IOException {
        Path file = git.getRepository().getWorkTree().toPath().resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
    private static ReviewVerdict succeeded() {
        LocalReviewModels.Task area = new LocalReviewModels.Task();
        area.setPaths(List.of(FOO));
        LocalReview review = new LocalReview("1a2b3c4d", new LlmScoringResponse.Bugs(), List.of(), Duration.ofSeconds(1), "{}", new LlmScoringResponse(), 1, List.of(), List.of(), List.of(area));
        return new ReviewVerdict.Succeeded(new LocalReviewer.ReviewOutcome(review, Optional.empty(), Optional.empty(), Optional.empty()));
    }

    /** the scripted language processors, with a download that never reaches the network */
    private final class Languages implements LanguageStarter.Languages {
        private final LanguageProcessors processors = new ScriptedLanguages(steps, DefaultLanguageProcessors.supportedExtensions(new RunArgs()));

        @Override
        public LanguageProcessors processors() {
            return processors;
        }
        @Override
        public void download() throws IOException {
            steps.add("download");
            if (downloadFailure.isPresent()) {
                throw downloadFailure.get();
            }
        }
        @Override
        public void close() {
            steps.add("close downloads");
        }
    }
}
