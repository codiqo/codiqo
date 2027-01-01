package io.codiqo.util;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ListBranchCommand.ListMode;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.lib.AbbreviatedObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.util.io.DisabledOutputStream;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import lombok.experimental.UtilityClass;

@UtilityClass
public class JGit {
    private static final Pattern REVERT_PATTERN = Pattern.compile("This reverts commit ([a-f0-9]{40})\\.");
    /** git writes the full hash, but a hand-edited revert message often carries an abbreviated one */
    private static final Pattern ABBREVIATED_REVERT_PATTERN = Pattern.compile("This reverts commit ([a-f0-9]{7,39})\\.");
    private static final Pattern AUTO_GENERATED_BRANCH_PATTERN = Pattern.compile("^[^/]+/[^/]+(?:-[^/]+){2,}-\\d{12,}$");
    private static final Pattern DETACHED_HEAD_SHA = Pattern.compile("^[a-f0-9]{40}$");
    private static final Set<String> NOISY_BRANCH_EXACT = Set.of(Constants.HEAD, "tmp", "tmp-skip");
    private static final Set<String> NOISY_BRANCH_PREFIXES = Set.of("bot/", "copilot/", "dependabot/", "renovate/");

    /** an octopus merge has no single side branch to read, so merge-side attribution only applies to two parents */
    private static final int MERGE_PARENT_COUNT = 2;
    /** the changes that take a file from a path: a deletion, and a rename's old place */
    private static final EnumSet<DiffEntry.ChangeType> OLD_PATH_CHANGES = EnumSet.of(DiffEntry.ChangeType.DELETE, DiffEntry.ChangeType.RENAME);
    private static final EnumSet<DiffEntry.ChangeType> NEW_PATH_CHANGES = EnumSet.of(
            DiffEntry.ChangeType.ADD, DiffEntry.ChangeType.MODIFY, DiffEntry.ChangeType.RENAME, DiffEntry.ChangeType.COPY);

    public static String shortSha(String commitSha) {
        return ObjectId.fromString(commitSha).abbreviate(Constants.OBJECT_ID_ABBREV_STRING_LENGTH).name();
    }
    public static Repository openRepository(File baseDirectory) throws IOException {
        return new FileRepositoryBuilder()
                .setGitDir(new File(baseDirectory, ".git"))
                .readEnvironment()
                .findGitDir()
                .build();
    }
    /** the full SHA behind HEAD, a branch, a tag or an abbreviated SHA, so commit IDs compare as plain strings */
    public static String resolveCommit(Repository repo, String revision) throws IOException {
        ObjectId toReturn = repo.resolve(revision + "^{commit}");
        if (Objects.nonNull(toReturn)) {
            return toReturn.name();
        }
        throw new IllegalArgumentException("failed to resolve commit: " + revision);
    }
    /**
     * Copies the source repository's {@code shallow} file into a clone made by fetching from it. A fetch does not carry
     * the shallow boundary over, so without this file a history walk in the clone of a shallow checkout (a CI clone,
     * for one) runs past the boundary into parents whose objects were never fetched.
     */
    public static void copyShallowBoundary(Repository source, Repository clone) throws IOException {
        Set<ObjectId> shallow;
        try (ObjectReader reader = source.newObjectReader()) {
            shallow = reader.getShallowCommits();
        }
        if (CollectionUtils.isNotEmpty(shallow)) {
            FileUtils.writeLines(new File(clone.getDirectory(), Constants.SHALLOW), StandardCharsets.UTF_8.name(), shallow.stream().map(ObjectId::name).toList(), StringUtils.LF);
        }
    }
    public static String effectivePath(DiffEntry diff) {
        return effectivePath(diff.getChangeType(), diff.getOldPath(), diff.getNewPath());
    }
    public static String effectivePath(DiffEntry.ChangeType changeType, String oldPath, String newPath) {
        return switch (changeType) {
            case DELETE -> oldPath;
            case ADD, MODIFY, RENAME, COPY -> newPath;
        };
    }
    public static boolean hasContentBefore(DiffEntry.ChangeType changeType) {
        return switch (changeType) {
            case ADD -> false;
            case MODIFY, DELETE, RENAME, COPY -> true;
        };
    }
    public static boolean hasContentAfter(DiffEntry.ChangeType changeType) {
        return switch (changeType) {
            case DELETE -> false;
            case ADD, MODIFY, RENAME, COPY -> true;
        };
    }
    public static Optional<String> detectRevertedSha(String fullMessage) {
        Matcher matcher = REVERT_PATTERN.matcher(fullMessage);
        if (matcher.find()) {
            return Optional.of(matcher.group(1));
        }
        return Optional.empty();
    }
    /**
     * {@link #detectRevertedSha(String)}, also accepting an abbreviated hash, which is expanded against the
     * repository. an abbreviation counts only when it names exactly one commit there: a squash-merge message can
     * quote "This reverts commit …" for a commit of a branch that no longer exists, and that commit is not a revert.
     */
    public static Optional<String> detectRevertedSha(Repository repo, String fullMessage) throws IOException {
        Optional<String> full = detectRevertedSha(fullMessage);
        if (full.isPresent()) {
            return full;
        }
        Matcher matcher = ABBREVIATED_REVERT_PATTERN.matcher(fullMessage);
        if (matcher.find()) {
            try (ObjectReader reader = repo.newObjectReader()) {
                Collection<ObjectId> candidates = reader.resolve(AbbreviatedObjectId.fromString(matcher.group(1)));
                if (candidates.size() == 1) {
                    ObjectId id = candidates.iterator().next();
                    if (reader.has(id, Constants.OBJ_COMMIT)) {
                        return Optional.of(id.getName());
                    }
                }
            }
        }
        return Optional.empty();
    }
    public static String stripRefPrefix(String refName) {
        if (refName.startsWith(Constants.R_HEADS)) {
            return refName.substring(Constants.R_HEADS.length());
        }
        if (refName.startsWith(Constants.R_REMOTES)) {
            return refName.substring(Constants.R_REMOTES.length());
        }
        return refName;
    }
    public static List<String> parentShas(RevCommit commit) {
        List<String> toReturn = Lists.newArrayListWithCapacity(commit.getParentCount());
        for (int i = 0; i < commit.getParentCount(); i++) {
            toReturn.add(commit.getParent(i).getName());
        }
        return toReturn;
    }
    public static boolean isMerge(Repository repo, String rev) throws IOException {
        ObjectId objectId = repo.resolve(rev);
        try (RevWalk walk = new RevWalk(repo)) {
            return isMerge(walk.parseCommit(objectId));
        }
    }
    public static boolean isMerge(RevCommit commit) {
        return commit.getParentCount() > 1;
    }
    /**
     * the merged-in branch's own commits: reachable from the merge's second parent but not from the
     * first (main line) parent. for a PR merge node this is exactly the set of commits the PR brought in
     */
    public static List<RevCommit> mergeSideCommits(Repository repo, RevCommit merge) throws IOException {
        List<RevCommit> toReturn = Lists.newArrayList();

        try (RevWalk walk = new RevWalk(repo)) {
            walk.markStart(walk.parseCommit(merge.getParent(1)));
            walk.markUninteresting(walk.parseCommit(merge.getParent(0)));
            for (RevCommit commit : walk) {
                toReturn.add(commit);
            }
        }
        return toReturn;
    }
    /**
     * the merged-in line as its own branch recorded it: the second parent, then its first parents, newest first, for as
     * long as they are side-branch commits ({@link #mergeSideCommits}). For a pull request this is the branch's own
     * history; for a merge of a long-lived branch it is that branch's main line since the two last met. It ends where the
     * line joins the merge's first-parent history, at a root commit, and at a shallow-clone boundary, which JGit reports
     * without parents
     */
    public static List<RevCommit> mergeSideLine(Repository repo, RevCommit merge) throws IOException {
        Set<ObjectId> side = Sets.newHashSet(mergeSideCommits(repo, merge));
        List<RevCommit> toReturn = Lists.newArrayList();

        try (RevWalk walk = new RevWalk(repo)) {
            ObjectId next = merge.getParent(1);
            while (side.contains(next)) {
                RevCommit commit = walk.parseCommit(next);
                toReturn.add(commit);
                if (commit.getParentCount() == 0) {
                    break;
                }
                next = commit.getParent(0);
            }
        }
        return toReturn;
    }
    /**
     * derives who to credit for a merge node's parent[0] delta: the single author of every side-branch
     * commit. empty for octopus merges (ambiguous main line delta), empty side sets (nothing new merged
     * in) and mixed-author side branches (no sole owner of the net change)
     */
    public static Optional<PersonIdent> mergeSideSoleAuthor(Repository repo, RevCommit merge) throws IOException {
        if (merge.getParentCount() != MERGE_PARENT_COUNT) {
            return Optional.empty();
        }
        return soleAuthorOf(mergeSideCommits(repo, merge));
    }
    private static Optional<PersonIdent> soleAuthorOf(List<RevCommit> side) {
        PersonIdent soleAuthor = null;
        for (RevCommit commit : side) {
            PersonIdent author = commit.getAuthorIdent();
            if (Objects.isNull(soleAuthor)) {
                soleAuthor = author;
            } else if (BooleanUtils.negate(Strings.CI.equals(soleAuthor.getEmailAddress(), author.getEmailAddress()))) {
                return Optional.empty();
            }
        }
        return Optional.ofNullable(soleAuthor);
    }
    /**
     * who a commit is credited to. A plain commit, and an octopus merge (no single side branch to read), keep their own
     * author. A two-parent merge node's parent[0] delta is the side branch's net change, and its own author is an
     * integration identity — a merge queue, a release bot, whoever clicked the button — so it is credited to whoever
     * wrote most of the side branch instead.
     *
     * <p>The index, the author filters and the delta analyzer all read the credit from here, and the filters judge
     * exactly this identity and nothing else. When admission instead fell back to "any side author is admitted", a
     * bot-credited merge with one human commit on it was admitted and then scored under the bot, and the index (which
     * applies includeAuthorEmails) and the analysis (which re-checks the credited author) disagreed on the same commit.
     *
     * <p>Only the side branch's own non-merge commits count as authorship. A back-merge of the mainline into the branch
     * changes no line of its own, and when a bot performs it ("update branch"), counting it as a commit made the bot the
     * dominant author of a human pull request. Lines changed decide the credit, so a few one-line autofix commits do not
     * outweigh the change they tidy; commit counts break a tie in lines; and a genuine tie goes to the author of the
     * branch's earliest commit — whoever opened the pull request. The credit therefore never depends on the author
     * filter, which is what keeps every reader of it in agreement. A side branch with no commits of its own (everything
     * already merged) keeps the merge author.
     */
    public static PersonIdent creditedAuthor(Repository repo, RevCommit commit) throws IOException {
        if (commit.getParentCount() != MERGE_PARENT_COUNT) {
            return commit.getAuthorIdent();
        }

        /** the side walk runs newest first, so reversing it puts the branch's earliest commit first */
        List<RevCommit> authored = Lists.reverse(mergeSideCommits(repo, commit).stream().filter(not(JGit::isMerge)).toList());
        if (authored.isEmpty()) {
            return commit.getAuthorIdent();
        }

        Map<String, PersonIdent> byEmail = Maps.newLinkedHashMap();
        Map<String, Integer> commits = Maps.newHashMap();
        for (RevCommit sideCommit : authored) {
            PersonIdent author = sideCommit.getAuthorIdent();
            String key = StringUtils.lowerCase(author.getEmailAddress());
            byEmail.putIfAbsent(key, author);
            commits.merge(key, 1, Integer::sum);
        }

        /**
         * A single author needs no ranking, and the ranking diffs every side commit. The index resolves the credit for
         * every merge in the walked history before filtering it, so a long single-author branch would otherwise have
         * all of its patches read on every index run, and again by the analysis, to learn an answer already known.
         */
        if (byEmail.size() == 1) {
            return byEmail.values().iterator().next();
        }

        Map<String, Integer> lines = Maps.newHashMap();
        for (RevCommit sideCommit : authored) {
            lines.merge(StringUtils.lowerCase(sideCommit.getAuthorIdent().getEmailAddress()), changedLines(repo, sideCommit), Integer::sum);
        }

        Set<String> leaders = leadersOf(commits, leadersOf(lines, byEmail.keySet()));
        return byEmail.entrySet().stream()
                .filter(entry -> leaders.contains(entry.getKey()))
                .map(Map.Entry::getValue)
                .iterator().next();
    }
    /** the candidates that share the largest value, so a tie is left for the next rule rather than resolved by map order */
    private static Set<String> leadersOf(Map<String, Integer> counts, Set<String> candidates) {
        int max = candidates.stream().mapToInt(counts::get).max().orElseThrow();
        return candidates.stream().filter(candidate -> counts.get(candidate) == max).collect(Collectors.toSet());
    }
    /**
     * added plus deleted lines a non-merge side commit contributed. A true root commit — an unrelated history merged in —
     * is measured against the empty tree, because its whole tree lands in the merge delta: counting it as nothing let a
     * two-line follow-up outrank the author of the entire imported history. A shallow-clone boundary also reports no
     * parents (JGit grafts them away), but its parent exists and is merely absent locally, so its tree is mostly other
     * people's work and it counts as nothing; measuring it against the empty tree would credit the merge to whoever
     * authored the oldest fetched commit.
     */
    private static int changedLines(Repository repo, RevCommit commit) throws IOException {
        try (ObjectReader reader = repo.newObjectReader(); DiffFormatter formatter = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            formatter.setRepository(repo);

            List<DiffEntry> entries;
            if (commit.getParentCount() > 0) {
                entries = formatter.scan(commit.getParent(0), commit);
            } else if (reader.getShallowCommits().contains(commit.getId())) {
                entries = Collections.emptyList();
            } else {
                entries = formatter.scan(new EmptyTreeIterator(), new CanonicalTreeParser(null, reader, commit.getTree()));
            }

            int toReturn = 0;
            for (DiffEntry entry : entries) {
                for (Edit edit : formatter.toFileHeader(entry).toEditList()) {
                    toReturn += edit.getEndA() - edit.getBeginA() + edit.getEndB() - edit.getBeginB();
                }
            }
            return toReturn;
        }
    }
    public static List<String> branchesContaining(Repository repo, String commitSha) throws Exception {
        Set<String> toReturn = Sets.newLinkedHashSet();

        try (Git git = Git.wrap(repo)) {
            for (Ref ref : git.branchList().setListMode(ListMode.ALL).setContains(commitSha).call()) {
                String branchName = logicalBranchName(ref);
                if (StringUtils.isNotBlank(branchName)) {
                    toReturn.add(branchName);
                }
            }
        }
        return Lists.newArrayList(toReturn);
    }
    public static Optional<String> detectDefaultBranch(Repository repo) throws IOException {
        Ref originHead = repo.exactRef(Constants.R_REMOTES + Constants.DEFAULT_REMOTE_NAME + "/" + Constants.HEAD);
        if (Objects.nonNull(originHead) && originHead.isSymbolic()) {
            return Optional.of(stripRefPrefix(originHead.getTarget().getName()))
                    .map(name -> Strings.CS.removeStart(name, Constants.DEFAULT_REMOTE_NAME + "/"));
        }

        String branch = repo.getBranch();
        if (isDetachedHead(branch)) {
            return Optional.empty();
        }
        return Optional.of(branch);
    }
    /**
     * the checked-out branch, else the repository's default branch; empty on a detached HEAD with no default to fall
     * back on, where {@code Repository.getBranch()} answers with a SHA that names no branch
     */
    public static Optional<String> currentBranchOrDefault(Repository repo) throws IOException {
        String branch = repo.getBranch();
        if (isDetachedHead(branch)) {
            return detectDefaultBranch(repo);
        }
        return Optional.of(branch);
    }
    /**
     * the names of the files a commit changed against its first parent, or against the empty tree for a root commit;
     * empty on a shallow-clone boundary, whose parent is not present
     */
    public static List<String> changedFileNames(Repository repo, String commitId) throws IOException {
        List<String> toReturn = Lists.newArrayList();
        for (DiffEntry entry : changes(repo, commitId)) {
            String path = entry.getChangeType() == DiffEntry.ChangeType.DELETE ? entry.getOldPath() : entry.getNewPath();
            toReturn.add(FilenameUtils.getName(path));
        }
        return toReturn;
    }
    /**
     * the paths, relative to the work tree, of the files a commit changed against its first parent, or against the empty
     * tree for a root commit, a deleted file by the path it had and a renamed one by both (the repository's
     * {@code diff.renames} turns rename detection on); empty on a shallow-clone boundary, whose parent is not present
     */
    public static List<String> changedPaths(Repository repo, String commitId) throws IOException {
        List<String> toReturn = Lists.newArrayList();
        for (DiffEntry entry : changes(repo, commitId)) {
            if (OLD_PATH_CHANGES.contains(entry.getChangeType())) {
                toReturn.add(entry.getOldPath());
            }
            if (NEW_PATH_CHANGES.contains(entry.getChangeType())) {
                toReturn.add(entry.getNewPath());
            }
        }
        return toReturn;
    }
    private static List<DiffEntry> changes(Repository repo, String commitId) throws IOException {
        try (RevWalk walk = new RevWalk(repo);
                ObjectReader reader = repo.newObjectReader();
                DiffFormatter formatter = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            formatter.setRepository(repo);

            RevCommit commit = walk.parseCommit(repo.resolve(commitId));
            if (commit.getParentCount() > 0) {
                return formatter.scan(commit.getParent(0), commit);
            }
            if (reader.getShallowCommits().contains(commit.getId())) {
                return Collections.emptyList();
            }
            return formatter.scan(new EmptyTreeIterator(), new CanonicalTreeParser(null, reader, commit.getTree()));
        }
    }
    /**
     * whether {@code Repository.getBranch()} answered with a raw SHA rather than a branch name, which is what a
     * detached HEAD (a CI checkout of one commit, for one) reports.
     */
    public static boolean isDetachedHead(String branch) {
        return StringUtils.isBlank(branch) || DETACHED_HEAD_SHA.matcher(branch).matches();
    }
    /** of {@code origin}, as a clone and a CI's checkout call it, whatever mirror or fork is declared before it, else of the first remote */
    public static Optional<String> detectRemoteUrl(Repository repo) {
        return Optional.ofNullable(StringUtils.trimToNull(repo.getConfig().getString("remote", Constants.DEFAULT_REMOTE_NAME, "url")))
                .or(() -> detectRemoteUrls(repo).stream().findFirst());
    }
    public static Set<String> detectRemoteUrls(Repository repo) {
        StoredConfig config = repo.getConfig();
        Set<String> toReturn = Sets.newLinkedHashSet();
        for (String remote : config.getSubsections("remote")) {
            String url = StringUtils.trimToNull(config.getString("remote", remote, "url"));
            if (StringUtils.isNotBlank(url)) {
                toReturn.add(url);
            }
        }
        return toReturn;
    }
    public static Map<String, List<String>> buildBranchIndex(Repository repo) throws Exception {
        Map<String, List<String>> toReturn = Maps.newHashMap();

        try (Git git = Git.wrap(repo)) {
            for (Ref ref : git.branchList().setListMode(ListMode.ALL).call()) {
                String branchName = logicalBranchName(ref);
                if (StringUtils.isBlank(branchName)) {
                    continue;
                }
                try (RevWalk walk = new RevWalk(repo)) {
                    walk.markStart(walk.parseCommit(ref.getObjectId()));
                    for (RevCommit commit : walk) {
                        List<String> branches = toReturn.computeIfAbsent(commit.getName(), _ -> Lists.newArrayList());
                        if (BooleanUtils.negate(branches.contains(branchName))) {
                            branches.add(branchName);
                        }
                    }
                }
            }
        }
        return toReturn;
    }
    private static String logicalBranchName(Ref ref) {
        String name = ref.getName();
        if (name.startsWith(Constants.R_HEADS)) {
            return filterNoisyBranchName(name.substring(Constants.R_HEADS.length()));
        }
        if (name.startsWith(Constants.R_REMOTES)) {
            String remoteTracking = name.substring(Constants.R_REMOTES.length());
            int slash = remoteTracking.indexOf('/');
            String shortName = slash > 0 ? remoteTracking.substring(slash + 1) : remoteTracking;
            return filterNoisyBranchName(shortName);
        }
        return filterNoisyBranchName(name);
    }
    private static String filterNoisyBranchName(String shortName) {
        return isNoisyBranchName(shortName) ? null : shortName;
    }
    private static boolean isNoisyBranchName(String shortName) {
        return BooleanUtils.or(new boolean[]{
                NOISY_BRANCH_EXACT.contains(shortName),
                AUTO_GENERATED_BRANCH_PATTERN.matcher(shortName).matches(),
                NOISY_BRANCH_PREFIXES.stream().anyMatch(shortName::startsWith)});
    }
}
