package io.codiqo.submit;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.ApiException;
import io.codiqo.client.model.AnalysisExcludeModel;
import io.codiqo.client.model.CommitIndexBatchModel;
import io.codiqo.client.model.CommitIndexBatchResultModel;
import io.codiqo.client.model.CommitModel;
import io.codiqo.client.model.ProjectModel;
import io.codiqo.submit.CommitExclusions.Exclusion;
import io.codiqo.submit.CommitExclusions.MergeExclusion;
import io.codiqo.util.JGit;
import io.codiqo.util.RepositoryUrls;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;

/**
 * The commit index of a project, the step before its per-commit runs, for both build tools: it walks the branch's
 * history over the commit window ({@link CommitIndexer}), publishes it, stores the exclusion of each listed commit of an
 * excluded author, and writes the commits this clone can analyse that still lack an analysis. Each plugin passes only
 * what its build knows: the project's code and name, the repository URLs its build declares, and where the files go.
 *
 * <p>Without a server there is nothing to publish and nobody to say which analyses exist, so every commit of the window
 * is written instead, which is what a local dump loop wants.
 */
@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public final class CommitIndexRun {
    private static final int UNKNOWN_PARENTS_SAMPLE_LIMIT = 10;

    private final Repository repository;
    private final RunArgs args;
    private final String projectCode;
    private final String projectName;
    private final Path outputFile;
    private final Path metadataFile;
    private final Log log;

    /**
     * The repository URLs the build declares, by where it declares them, used only when the clone has no git remote: a
     * Jenkins detached checkout of a mirror has none, and Maven's SCM entries still name the project's repository.
     */
    @Builder.Default
    private final Map<String, String> fallbackRepositoryUrls = Maps.newLinkedHashMap();

    @Builder.Default
    private final Optional<CodiqoServer> server = Optional.empty();

    /** writes both files, and gives back the commits it listed for the per-commit runs */
    public List<String> run() throws Exception {
        String branch = branch();
        Date cutoff = Date.from(LocalDate.now(ZoneOffset.UTC).minus(Period.parse(args.getCommitWindow())).atStartOfDay(ZoneOffset.UTC).toInstant());
        List<CommitModel> commits = CommitIndexer.extractCommits(repository, args, args.getIndexRef(), cutoff, branch);

        long merges = commits.stream().filter(commit -> Boolean.TRUE.equals(commit.getIsMerge())).count();
        long reverts = commits.stream().filter(commit -> Boolean.TRUE.equals(commit.getIsRevert())).count();
        log.info(String.format(Locale.ROOT, "extracted %d commits since %s (window=%s, branch=%s, selection=%s; %d merges, %d reverts)",
                commits.size(), cutoff, args.getCommitWindow(), branch, args.isFirstParentOnly() ? "first-parent/mainline" : "all-commits", merges, reverts));

        List<String> toReturn;
        if (server.isPresent()) {
            toReturn = publish(server.get(), branch, commits);
        } else {
            log.info("no API key configured and no browser login stored — writing every extracted commit instead of the server's missing-analysis list");
            /**
             * the index keeps an excluded author's commit only for the server to store its exclusion; with no server the
             * analysis would build it just to exclude it
             */
            toReturn = commits.stream()
                    .filter(commit -> BooleanUtils.negate(args.isExcludedAuthor(commit.getAuthorEmail())))
                    .map(CommitModel::getSha)
                    .toList();
        }

        FileUtils.forceMkdir(outputFile.toFile().getParentFile());
        FileUtils.writeLines(outputFile.toFile(), StandardCharsets.UTF_8.name(), toReturn);
        log.info("wrote " + toReturn.size() + " commits to analyse to " + outputFile.toAbsolutePath());

        args.writeIndexMetadata(metadataFile);
        return toReturn;
    }
    /** the missing analyses this clone can run, once the walked commits are indexed */
    private List<String> publish(CodiqoServer codiqo, String branch, List<CommitModel> commits) throws Exception {
        log.info("indexing " + commits.size() + " commits for " + projectCode);
        index(codiqo, Optional.of(project()), commits);

        MissingAnalysesSelection selection = selectMissingAnalyses(codiqo, branch);
        if (BooleanUtils.or(new boolean[] {
                selection.getSkippedMissingCommitCount() > 0,
                selection.getSkippedMissingParentCount() > 0 })) {
            log.warn("skipped " + selection.getSkippedMissingCommitCount() + " commits not present locally and "
                    + selection.getSkippedMissingParentCount() + " commits whose first parent is not present locally (deepen the clone to analyse these)");
        }
        return selection.getAnalyzableShas();
    }
    private ProjectModel project() {
        ProjectModel toReturn = new ProjectModel();
        toReturn.setCode(projectCode);
        toReturn.setName(projectName);

        List<URI> repositoryUrls = Lists.newArrayList();
        JGit.detectRemoteUrls(repository).forEach(rawUrl -> addRepositoryUri(repositoryUrls, rawUrl, "git remote"));
        if (CollectionUtils.isEmpty(repositoryUrls)) {
            fallbackRepositoryUrls.forEach((source, rawUrl) -> addRepositoryUri(repositoryUrls, rawUrl, source));
        }
        if (CollectionUtils.isNotEmpty(repositoryUrls)) {
            toReturn.setRepositoryUrls(repositoryUrls);
        }

        try {
            JGit.detectDefaultBranch(repository).ifPresent(toReturn::setDefaultBranch);
        } catch (IOException err) {
            log.warn("failed to detect default branch: " + err.getMessage());
        }
        return toReturn;
    }
    /** sends the commits in batches of {@code codiqo.indexBatchSize}, in the order given; without a project for a merged line's commits */
    private void index(CodiqoServer codiqo, Optional<ProjectModel> project, List<CommitModel> commits) throws Exception {
        int accepted = 0;
        Set<String> unknownParents = Sets.newLinkedHashSet();

        for (List<CommitModel> chunk : ListUtils.partition(commits, args.getIndexBatchSize())) {
            CommitIndexBatchModel batch = new CommitIndexBatchModel().commits(chunk);
            project.ifPresent(batch::project);
            CommitIndexBatchResultModel result = codiqo.indexCommits(batch);
            accepted += Optional.ofNullable(result.getAccepted()).orElse(0);
            if (CollectionUtils.isNotEmpty(result.getUnknownParents())) {
                unknownParents.addAll(result.getUnknownParents());
            }
        }
        log.info("indexed " + accepted + "/" + commits.size() + " commits");

        if (CollectionUtils.isNotEmpty(unknownParents)) {
            String sample = Joiner.on(", ").join(unknownParents.stream().limit(UNKNOWN_PARENTS_SAMPLE_LIMIT).toList());
            String suffix = unknownParents.size() > UNKNOWN_PARENTS_SAMPLE_LIMIT ? " ..." : StringUtils.EMPTY;
            log.warn("server reported " + unknownParents.size() + " unknown parent SHAs (re-run with a wider commit window): " + sample + suffix);
        }
    }
    /**
     * The missing analyses this clone can run, once the commits of missing merges' lines that no index run reached are
     * indexed ({@link #indexUnseenLines}). The list is read again when any were, so they are analysed in this run. A
     * listed commit of an excluded author is excluded here instead ({@link ExcludedAuthorCommits}).
     */
    private MissingAnalysesSelection selectMissingAnalyses(CodiqoServer codiqo, String branch) throws Exception {
        ExcludedAuthorCommits excludedAuthors = new ExcludedAuthorCommits(codiqo);
        MissingAnalysesSelection toReturn = selectAnalyzable(repository, listMissingToAnalyse(codiqo, branch, excludedAuthors));
        if (indexUnseenLines(codiqo, toReturn.getAnalyzableShas()) > 0) {
            toReturn = selectAnalyzable(repository, listMissingToAnalyse(codiqo, branch, excludedAuthors));
        }
        return toReturn;
    }
    /**
     * The missing analyses less the commits of excluded authors, whose exclusion is stored here: listed for the
     * per-commit loop, such a commit would start the loop's setup and a run of its own, only for
     * {@link CommitExclusions#beforeAnalysis} to exclude it there. The list is read again while a pass stores a new
     * exclusion, so the limit is filled with commits to analyse. Each commit is tried once, so the reads end even when
     * the server keeps listing a commit whose exclusion it accepted.
     */
    private List<String> listMissingToAnalyse(CodiqoServer codiqo, String branch, ExcludedAuthorCommits excludedAuthors) throws Exception {
        List<String> listed = codiqo.missingAnalyses(branch, args.getMissingAnalysesLimit());
        while (excludedAuthors.exclude(listed) > 0) {
            listed = codiqo.missingAnalyses(branch, args.getMissingAnalysesLimit());
        }
        return excludedAuthors.withoutExcluded(listed);
    }
    /**
     * Indexes the commits of each merge's merged-in line that no index run reached ({@link CommitExclusions#mergeExclusion})
     * under the walk's rules, and says how many it indexed. They go oldest first: the gate stops at a line's newest
     * indexed commit, so had a later batch failed after the newest ones were indexed, the older ones would never be
     * looked at again.
     */
    private int indexUnseenLines(CodiqoServer codiqo, List<String> shas) throws Exception {
        IndexedCommits indexed = codiqo.indexedCommits();
        List<RevCommit> unseen = Lists.newArrayList();
        for (String sha : shas) {
            if (JGit.isMerge(repository, sha)) {
                Optional<MergeExclusion> exclusion = CommitExclusions.mergeExclusion(repository, sha, args.isFirstParentOnly(), indexed);
                if (exclusion.isPresent()) {
                    unseen.addAll(Lists.reverse(exclusion.get().getUnseen()));
                }
            }
        }

        int toReturn = 0;
        if (CollectionUtils.isNotEmpty(unseen)) {
            List<CommitModel> commits = CommitIndexer.toCommitModels(repository, args, unseen);
            log.info(String.format(Locale.ROOT, "%d commits of lines merged onto the branch were never indexed; indexing the %d the index rules admit",
                    unseen.size(), commits.size()));
            index(codiqo, Optional.empty(), commits);
            toReturn = commits.size();
        }
        return toReturn;
    }
    private String branch() throws IOException {
        if (StringUtils.isNotBlank(args.getBranch())) {
            return args.getBranch().trim();
        }
        return JGit.currentBranchOrDefault(repository).orElseThrow(() -> new IllegalStateException(
                "cannot resolve branch: HEAD is detached and no default branch is available; set codiqo.branch explicitly"));
    }
    private void addRepositoryUri(List<URI> repositoryUrls, String rawUrl, String source) {
        if (StringUtils.isNotBlank(rawUrl)) {
            try {
                URI repositoryUri = RepositoryUrls.toUri(rawUrl);
                if (BooleanUtils.negate(repositoryUrls.contains(repositoryUri))) {
                    repositoryUrls.add(repositoryUri);
                }
            } catch (URISyntaxException err) {
                log.warn("failed to parse repository URL from " + source + ": " + RepositoryUrls.withoutCredentials(rawUrl) + " (" + err.getReason() + ")");
            }
        }
    }
    /**
     * Drops the SHAs this clone cannot analyze. The server answers from the full indexed history, but a shallow or
     * partial clone may not hold the commit itself, and a commit whose first parent is absent has no diff to compute.
     */
    @VisibleForTesting
    public static MissingAnalysesSelection selectAnalyzable(Repository repo, List<String> shas) throws IOException {
        List<String> analyzable = Lists.newArrayListWithCapacity(shas.size());
        int skippedMissingCommit = 0;
        int skippedMissingParent = 0;

        try (RevWalk walk = new RevWalk(repo)) {
            ObjectReader reader = walk.getObjectReader();
            for (String sha : shas) {
                ObjectId commitId = repo.resolve(sha);
                if (Objects.isNull(commitId) || BooleanUtils.negate(reader.has(commitId))) {
                    skippedMissingCommit++;
                    continue;
                }
                RevCommit commit = walk.parseCommit(commitId);
                if (commit.getParentCount() > 0 && BooleanUtils.negate(reader.has(commit.getParent(0)))) {
                    skippedMissingParent++;
                    continue;
                }
                analyzable.add(sha);
            }
        }

        return new MissingAnalysesSelection(analyzable, skippedMissingCommit, skippedMissingParent);
    }

    public static final class MissingAnalysesSelection extends ImmutableTriple<List<String>, Integer, Integer> {
        public MissingAnalysesSelection(List<String> analyzableShas, int skippedMissingCommitCount, int skippedMissingParentCount) {
            super(analyzableShas, skippedMissingCommitCount, skippedMissingParentCount);
        }
        public List<String> getAnalyzableShas() {
            return getLeft();
        }
        public int getSkippedMissingCommitCount() {
            return getMiddle();
        }
        public int getSkippedMissingParentCount() {
            return getRight();
        }
    }

    /**
     * Stores the exclusion of each listed single-parent commit whose credited author {@code codiqo.excludeAuthorEmails}
     * names ({@link CommitExclusions#excludedAuthor}), through the run's server, which hides it as the per-commit gate's
     * is hidden. A merge is left to that gate, which asks the merge rule first. Each commit is tried once per index run;
     * one whose exclusion the server refuses stays listed, and the gate excludes it as before.
     */
    private final class ExcludedAuthorCommits {
        private final CodiqoServer codiqo;
        private final Set<String> tried = Sets.newHashSet();
        private final Set<String> excluded = Sets.newHashSet();

        private ExcludedAuthorCommits(CodiqoServer codiqo) {
            this.codiqo = codiqo;
        }
        /** stores the exclusion of each such commit not tried yet, and says how many it stored */
        private int exclude(List<String> shas) throws Exception {
            int toReturn = 0;
            try (RevWalk walk = new RevWalk(repository)) {
                ObjectReader reader = walk.getObjectReader();
                for (String sha : shas) {
                    if (BooleanUtils.negate(tried.add(sha))) {
                        continue;
                    }
                    ObjectId commitId = repository.resolve(sha);
                    if (Objects.isNull(commitId) || BooleanUtils.negate(reader.has(commitId))) {
                        continue;
                    }
                    RevCommit commit = walk.parseCommit(commitId);
                    if (JGit.isMerge(commit) || BooleanUtils.negate(args.isExcludedAuthor(JGit.creditedAuthor(repository, commit).getEmailAddress()))) {
                        continue;
                    }
                    if (store(sha)) {
                        excluded.add(sha);
                        toReturn++;
                    }
                }
            }
            return toReturn;
        }
        private boolean store(String sha) throws Exception {
            Exclusion exclusion = CommitExclusions.excludedAuthor();
            AnalysisExcludeModel body = new AnalysisExcludeModel().reason(exclusion.getReason()).category(exclusion.getCategory()).files(List.of());
            try {
                codiqo.exclude(sha, body);
                return true;
            } catch (ApiException err) {
                log.warn("could not exclude commit " + sha + " at index time, so the per-commit gate excludes it instead: " + ApiRetry.summarize(err));
                return false;
            }
        }
        private List<String> withoutExcluded(List<String> shas) {
            return shas.stream().filter(sha -> BooleanUtils.negate(excluded.contains(sha))).toList();
        }
    }
}
