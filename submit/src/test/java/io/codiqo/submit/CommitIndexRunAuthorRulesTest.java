package io.codiqo.submit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.model.AnalysisExcludeModel;

/**
 * A single-parent commit of an excluded author is indexed, so Codiqo knows it and a finding it fixed can be marked fixed
 * by it, and the commit index stores its exclusion at once: it never reaches the per-commit loop, whose setup and build
 * it would start only to be excluded there.
 */
class CommitIndexRunAuthorRulesTest {
    private static final String MAIN = "main";
    private static final String DEVOPS = "devops.team@example.com";
    private static final String EXCLUDED_AUTHOR = "author excluded by codiqo.excludeAuthorEmails";

    @TempDir
    Path tempDir;

    @TempDir
    Path outputDir;

    private Git git;
    private RevCommit feature;
    private RevCommit release;
    private RevCommit fix;
    private InMemoryCodiqoServer codiqo;

    @BeforeEach
    void initRepo() throws Exception {
        git = Git.init().setInitialBranch(MAIN).setDirectory(tempDir.toFile()).call();
        feature = commitAs("a.txt", "feature", "alice@example.com");
        release = commitAs("pom.xml", "Release 1.0", DEVOPS);
        fix = commitAs("b.txt", "fix", "alice@example.com");

        codiqo = new InMemoryCodiqoServer();
        codiqo.missing.addAll(List.of(fix.getName(), release.getName(), feature.getName()));
    }
    @AfterEach
    void closeRepo() {
        git.close();
    }
    @Test
    void theIndexExcludesACommitOfAnExcludedAuthorAndListsTheRestForAnalysis() throws Exception {
        assertEquals(List.of(fix.getName(), feature.getName()), run(excludingDevops()));
        assertEquals(Map.of(release.getName(), "FILTERED_BY_RULES:" + EXCLUDED_AUTHOR), excluded(), "the exclusion the per-commit gate gives the commit");
        assertEquals(2, codiqo.listings.size(), "read again after the exclusion, so the limit is filled with commits to analyse");
    }
    /** a stored exclusion is final, so the include rules' verdict stays with the gate, as the index never keeps such a commit */
    @Test
    void aCommitTheIncludeRulesRejectIsLeftToThePerCommitGate() throws Exception {
        RunArgs args = new RunArgs();
        args.setIncludeAuthorEmails("alice@example.com");

        assertEquals(List.of(fix.getName(), release.getName(), feature.getName()), run(args));
        assertEquals(Map.of(), excluded());
        assertEquals(1, codiqo.listings.size());
    }
    @Test
    void withNoCommitOfAnExcludedAuthorTheListIsReadOnceAndNothingIsExcluded() throws Exception {
        RunArgs args = new RunArgs();
        args.setExcludeAuthorEmails("someone.else@example.com");

        assertEquals(List.of(fix.getName(), release.getName(), feature.getName()), run(args));
        assertEquals(Map.of(), excluded());
        assertEquals(1, codiqo.listings.size());
    }
    /**
     * the server accepts an exclusion by organization and commit but lists missing analyses by project, so a commit two
     * projects of one organization index stays listed for the second: each commit is tried once, so the reads end
     */
    @Test
    void theReadsEndWhenTheServerKeepsListingACommitItExcluded() throws Exception {
        codiqo.keepsListingExcluded = true;

        assertEquals(List.of(fix.getName(), feature.getName()), run(excludingDevops()), "the excluded commit is not built");
        assertEquals(1, codiqo.exclusionCalls);
        assertEquals(2, codiqo.listings.size());
    }
    /** a refused exclusion does not fail the index: the commit stays listed and the per-commit gate excludes it */
    @Test
    void aCommitWhoseExclusionTheServerRefusesIsLeftToThePerCommitGate() throws Exception {
        codiqo.unknown.add(release.getName());

        assertEquals(List.of(fix.getName(), release.getName(), feature.getName()), run(excludingDevops()));
        assertEquals(1, codiqo.exclusionCalls);
        assertEquals(1, codiqo.listings.size(), "nothing was excluded, so the list is not read again");
    }
    private List<String> run(RunArgs args) throws Exception {
        return CommitIndexRun.builder()
                .repository(git.getRepository())
                .args(args)
                .projectCode("com.example:app")
                .projectName("app")
                .server(Optional.of(codiqo))
                .outputFile(outputDir.resolve("missing-analyses.txt"))
                .metadataFile(outputDir.resolve("index-metadata.properties"))
                .log(new NoopLog())
                .build()
                .run();
    }
    private Map<String, String> excluded() {
        return codiqo.exclusions.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> exclusionOf(entry.getValue())));
    }
    private static String exclusionOf(AnalysisExcludeModel exclusion) {
        return exclusion.getCategory() + ":" + exclusion.getReason();
    }
    private static RunArgs excludingDevops() {
        RunArgs toReturn = new RunArgs();
        toReturn.setExcludeAuthorEmails(DEVOPS);
        return toReturn;
    }
    private RevCommit commitAs(String path, String message, String email) throws Exception {
        Files.writeString(tempDir.resolve(path), message, StandardCharsets.UTF_8);
        git.add().addFilepattern(path).call();
        return git.commit().setMessage(message).setAuthor("Author", email).setCommitter("Author", email).call();
    }

    private static final class NoopLog implements Log {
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
