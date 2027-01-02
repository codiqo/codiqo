package io.codiqo.cli;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.hash.Hashing;

import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.testing.TestRun;
import io.codiqo.api.testing.TestRuns;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.outcome.BuildVerdict;
import io.codiqo.submit.outcome.CommitBuild;
import io.codiqo.util.Fetch;
import io.codiqo.util.JGit;
import io.codiqo.util.ProgressStage;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

/**
 * The commit's build as a Node workspace has it: the toolchain pinned at the commit, a frozen install, and the tests and
 * linter of the packages the commit changed. Nothing is compiled, and nothing here breaks a commit: the analysis reads
 * sources, so a commit whose install no longer works, because a registry dropped a package or a native module does not
 * build on this machine, is analysed without coverage, tests and lint findings instead of not at all. An install the
 * registry refused or could not serve says nothing of the commit and stops the run ({@link RegistryFailure}).
 */
public final class NodeCommitBuild implements CommitBuild {
    private static final String MANIFEST = "package.json";
    private static final int HASH_LENGTH = 8;
    private static final Map<String, List<String>> FROZEN_INSTALL = Map.of(
            "pnpm", List.of("install", "--frozen-lockfile"),
            "yarn", List.of("install", "--frozen-lockfile"),
            "npm", List.of("ci"));
    /**
     * Git never asks for a password, which nobody would type, and a file kept in Git LFS stays the pointer its commit
     * holds. With git-lfs installed, as on GitHub's runners, a checkout fetches such a file's content from the clone's
     * origin, the directory it was cloned from, which serves none: every commit of such a repository would fail.
     */
    private static final Map<String, String> GIT_ENVIRONMENT = Map.of("GIT_TERMINAL_PROMPT", "0", "GIT_LFS_SKIP_SMUDGE", "1");

    private final RunArgs args;
    private final LogFactory logFactory;
    private final Log log;
    private final Fetch fetch;
    /** the script a package's tests need run before them, such as one generating the configuration they import */
    private final Optional<String> prepare;
    private final List<WorkspacePackage> packages = Lists.newArrayList();
    private Optional<Toolchain> installed = Optional.empty();
    /** what the toolchain and the install took of the build's time limit, which the tests and the linter share with them */
    private Duration compileTook = Duration.ZERO;
    private boolean installCut;
    private File temp;

    public NodeCommitBuild(RunArgs args, Optional<String> prepare, Fetch fetch, LogFactory logFactory) {
        this.args = Objects.requireNonNull(args);
        this.prepare = Objects.requireNonNull(prepare);
        this.fetch = Objects.requireNonNull(fetch);
        this.logFactory = Objects.requireNonNull(logFactory);
        this.log = logFactory.getLogger(NodeCommitBuild.class);
    }
    /**
     * A clone that borrows the developer's objects and holds only the commit: a workspace's history and branches run to
     * gigabytes and thousands, and copying them for every commit would take longer than analysing it.
     */
    @Override
    public AutoCloseable checkout() throws Exception {
        temp = Files.createTempDirectory("codiqo-node").toRealPath().toFile();
        File clone = new File(temp, "work");
        Repository original = args.getGit();
        Repository checkedOut;
        try {
            git(temp, "clone", "--quiet", "--shared", "--no-checkout", "--no-tags", "--single-branch", original.getDirectory().getPath(), clone.getPath());
            git(clone, "-c", "core.hooksPath=/dev/null", "checkout", "--quiet", "--force", "--detach", args.getCommitId());
            checkedOut = JGit.openRepository(clone);
        } catch (Exception err) {
            /** the caller gets nothing to close, so a full disk would keep the partial work tree that filled it */
            FileUtils.deleteQuietly(temp);
            throw err;
        }
        args.setGit(checkedOut);
        log.info("checked out %s into %s", args.getCommitId(), clone);
        return () -> {
            args.setGit(original);
            checkedOut.close();
            /** the commit is settled and reported by now, so a clone that will not delete must not turn it into a failed run */
            try {
                FileUtils.deleteDirectory(temp);
            } catch (IOException err) {
                log.warn("could not delete the analysis checkout %s, leaving it behind: %s", temp, err);
            }
        };
    }
    @Override
    public BuildVerdict compile() throws Exception {
        StopWatch stopWatch = StopWatch.createStarted();
        /** what an earlier run of the commit left there would be read as this run's when a tool does not start */
        FileUtils.deleteDirectory(reports());
        /** only the tests and the linter are the project's own tools; without either, its sources are all that is read */
        if (BooleanUtils.or(new boolean[] { BooleanUtils.negate(args.isIgnoreCoverage()), BooleanUtils.negate(args.isIgnoreDiagnostics()) })) {
            try (ProgressStage stage = ProgressStage.start(args, "install")) {
                installed = setUp(stopWatch);
                if (installed.isPresent()) {
                    stage.succeeded();
                }
            }
        }
        compileTook = stopWatch.getDuration();
        return BuildVerdict.passed(Optional.of(compileTook));
    }
    private Optional<Toolchain> setUp(StopWatch stopWatch) throws IOException {
        try {
            ToolPins pins = ToolPins.read(args.getGit().getWorkTree());
            log.info("the commit pins %s and %s", pins.getNode().map(ToolPins.Pin::toString).orElse("no Node"), pins.getPackageManager());
            Toolchain toolchain = Toolchain.install(pins, commitDate(), new File(temp, "tools"), logFactory, fetch);
            log.info("using Node %s and %s %s", toolchain.getNodeVersion(), toolchain.getPackageManager(), toolchain.getPackageManagerVersion());
            return install(toolchain, args.getBuildTimeout().minus(stopWatch.getDuration()));
        } catch (IllegalArgumentException err) {
            /**
             * Only what the commit itself asks for in vain. An outage, a full disk or a Node that does not start here is an
             * IOException and ends the run: scored now, the commit would stay without tests and lint for good, and a later
             * run can do better.
             */
            log.warn("the commit's toolchain could not be set up, so it is analysed without tests and lint: %s", err);
            return Optional.empty();
        }
    }
    @Override
    public BuildVerdict modules() throws Exception {
        packages.clear();
        File workTree = args.getGit().getWorkTree();
        DirCache index = args.getGit().readDirCache();
        for (int i = 0; i < index.getEntryCount(); i++) {
            String path = index.getEntry(i).getPathString();
            if (MANIFEST.equals(FilenameUtils.getName(path))) {
                File manifest = new File(workTree, path);
                String directory = StringUtils.defaultIfEmpty(FilenameUtils.getPathNoEndSeparator(path), ".");
                /** ui/kit and ui-kit read alike once the separator is replaced, and one would overwrite the other's reports */
                String hash = Hashing.sha256().hashString(directory, StandardCharsets.UTF_8).toString().substring(0, HASH_LENGTH);
                File reports = new File(reports(), directory.replace('/', '-') + "-" + hash);
                packages.add(new WorkspacePackage(directory, manifest.getParentFile(), workTree, manifest(manifest), reports));
            }
        }
        /** a file belongs to its deepest package, and the module set gives it to the first one that contains it */
        packages.sort(Comparator.comparing((WorkspacePackage pkg) -> pkg.getBaseDirectory().toPath().getNameCount()).reversed().thenComparing(WorkspacePackage::getId));
        log.info("the workspace has %d packages", packages.size());
        return BuildVerdict.passed(Optional.empty());
    }
    @Override
    public AutoCloseable importable() {
        return () -> { };
    }
    @Override
    public BuildVerdict test() throws Exception {
        try (ProgressStage stage = ProgressStage.start(args, "tests")) {
            BuildVerdict toReturn = check();
            stage.succeeded();
            return toReturn;
        }
    }
    private BuildVerdict check() throws Exception {
        StopWatch stopWatch = StopWatch.createStarted();
        Map<WorkspacePackage, Set<Path>> changed = changedSources(_ -> true);
        /** the package around it can hold a file's tests: a manifest may only set an option for one directory, and some workspaces run all tests from their root */
        Map<WorkspacePackage, Set<Path>> tested = args.isIgnoreCoverage() ? Map.of() : changedSources(pkg -> pkg.testRunner().isPresent());
        log.info("the commit changed %d packages, and the tests of %d cover them", changed.size(), tested.size());
        int unfinished = installCut ? tested.size() : 0;
        if (installed.isPresent()) {
            PackageChecks checks = new PackageChecks(args.getGit().getWorkTree(), installed.get(), args.getBuildTimeout().minus(compileTook), log);
            Set<WorkspacePackage> needed = Sets.union(changed.keySet(), tested.keySet());
            /** the only package of a repository depends on no other one in it */
            if (BooleanUtils.and(new boolean[] { packages.size() > 1, CollectionUtils.isNotEmpty(needed) })) {
                checks.buildDependencies(needed, new File(args.getOutputDirectory(), "build-" + args.getCommitId() + ".log"));
            }
            if (prepare.isPresent()) {
                for (WorkspacePackage pkg : needed) {
                    checks.prepare(pkg, prepare.get());
                }
            }
            if (BooleanUtils.negate(args.isIgnoreDiagnostics())) {
                checks.lint(changed);
            }
            for (Map.Entry<WorkspacePackage, Set<Path>> entry : tested.entrySet()) {
                if (BooleanUtils.negate(checks.test(entry.getKey(), entry.getValue()))) {
                    unfinished++;
                }
            }
        }
        /** a package's build may rewrite tracked files, its manifest's exports among them, and the analysis reads the commit's own */
        git(args.getGit().getWorkTree(), "-c", "core.hooksPath=/dev/null", "checkout", "--quiet", "--force", "HEAD", "--", ".");
        /** without an install no test could run, and a run of no tests would read as if the commit had none */
        boolean testable = BooleanUtils.or(new boolean[] { installed.isPresent(), installCut });
        if (BooleanUtils.or(new boolean[] { args.isIgnoreCoverage(), BooleanUtils.negate(testable) })) {
            return BuildVerdict.passed(Optional.of(stopWatch.getDuration()));
        }

        TestRun run = JestResults.read(args.getGit().getWorkTree(), tested.keySet().stream().map(WorkspacePackage::testResults).filter(File::isFile).toList());
        if (unfinished > 0) {
            /** the packages are named in the log only: the reason is sent as it is for a project that hides its source */
            run = TestRuns.cutShort(run, String.format(Locale.ROOT, "the tests of %d of %d changed packages did not finish within the build's time limit (%s)",
                    unfinished, tested.size(), args.getBuildTimeout()));
        }
        return BuildVerdict.tested(run, Optional.of(stopWatch.getDuration()));
    }
    @Override
    public ModuleSet projects() {
        return new ModuleSet(List.copyOf(packages), List.of(), () -> { });
    }
    /** a Node build never fails the commit, so its source-only index is never asked for */
    @Override
    public ModuleSet sourceOnlyModules() {
        throw new UnsupportedOperationException("a Node commit has no failed build");
    }
    /** the lockfile is not read yet */
    @Override
    public ModuleDependencies dependencies() {
        return _ -> List.of();
    }
    @Override
    public void printSummary(SubmissionContext ctx) {
        ctx.getSubmissionModel().getFiles().forEach(file -> log.info("%s %s: %d units", file.getChangeType(), file.getPath(), file.getCodeUnits().size()));
    }
    private File reports() {
        return new File(args.getOutputDirectory(), "reports-" + args.getCommitId());
    }
    /** a manifest the commit broke still marks where its package lies, and the package goes by its directory's name */
    private JsonNode manifest(File file) {
        try {
            return JsonMapper.shared().readTree(file);
        } catch (JacksonException err) {
            log.warn("%s is not valid JSON, so its package has no name, scripts or exports: %s", file, err.getOriginalMessage());
            return MissingNode.getInstance();
        }
    }
    private Optional<Toolchain> install(Toolchain toolchain, Duration left) throws IOException {
        StopWatch stopWatch = StopWatch.createStarted();
        List<String> command = Lists.newArrayList(toolchain.getPackageManagerCommand());
        command.addAll(FROZEN_INSTALL.get(toolchain.getPackageManager()));

        File output = new File(args.getOutputDirectory(), "install-" + args.getCommitId() + ".log");
        int exit = Command.run(args.getGit().getWorkTree(), toolchain.getEnvironment(), left, output, command);
        installCut = exit == Command.TIMED_OUT;
        if (exit == 0) {
            log.info("installed the workspace in %s", stopWatch);
            return Optional.of(toolchain);
        }
        Optional<IOException> registry = RegistryFailure.find(toolchain.getPackageManager(), output);
        if (registry.isPresent()) {
            throw registry.get();
        }
        log.warn("the workspace could not be installed (exit %d after %s, see %s), so it is analysed without tests and lint", exit, stopWatch, output);
        return Optional.empty();
    }
    /**
     * The packages whose sources the commit changed, each with those still in the work tree, relative to it. One that
     * only lost files has none, but it has tests: an import left behind of what was deleted shows in nothing else. A file
     * that went with a whole package was never a source of the package around it.
     *
     * @param among which packages to choose from; a file belongs to the deepest of them that holds it
     */
    @VisibleForTesting
    public Map<WorkspacePackage, Set<Path>> changedSources(Predicate<WorkspacePackage> among) throws IOException {
        File workTree = args.getGit().getWorkTree();
        List<File> changed = JGit.changedPaths(args.getGit(), args.getCommitId()).stream().map(path -> new File(workTree, path)).toList();
        List<File> sources = changed.stream()
                .filter(file -> FilenameUtils.isExtension(file.getName(), FileKinds.TYPESCRIPT.getExtensions()))
                .filter(file -> BooleanUtils.negate(args.isExcludedTree(workTree, file)))
                .toList();
        List<Path> removedPackages = changed.stream()
                .filter(file -> MANIFEST.equals(file.getName()))
                .filter(not(File::isFile))
                .map(manifest -> manifest.getParentFile().toPath())
                .toList();

        Map<WorkspacePackage, Set<Path>> toReturn = Maps.newLinkedHashMap();
        ModuleSet modules = new ModuleSet(List.copyOf(packages.stream().filter(among).toList()), List.of(), () -> { });
        for (File source : sources) {
            modules.owner(source).map(WorkspacePackage.class::cast).ifPresent(pkg -> {
                if (source.isFile()) {
                    toReturn.computeIfAbsent(pkg, _ -> Sets.newLinkedHashSet()).add(pkg.getBaseDirectory().toPath().relativize(source.toPath()));
                } else if (removedPackages.stream().noneMatch(removed -> isBetween(pkg, removed, source))) {
                    toReturn.computeIfAbsent(pkg, _ -> Sets.newLinkedHashSet());
                }
            });
        }
        return toReturn;
    }
    private LocalDate commitDate() throws IOException {
        try (RevWalk walk = new RevWalk(args.getGit())) {
            int seconds = walk.parseCommit(args.getGit().resolve(args.getCommitId())).getCommitTime();
            return LocalDate.ofInstant(Instant.ofEpochSecond(seconds), ZoneOffset.UTC);
        }
    }
    private void git(File directory, String... arguments) throws IOException {
        List<String> command = Lists.asList("git", arguments);
        File output = new File(temp, "git.log");
        int exit = Command.run(directory, GIT_ENVIRONMENT, args.getBuildTimeout(), output, command);
        if (exit != 0) {
            throw new IOException(command + " exited with " + exit + ": " + FileUtils.readFileToString(output, StandardCharsets.UTF_8));
        }
    }
    /** whether the directory lies in the package and holds the file */
    private static boolean isBetween(WorkspacePackage outer, Path directory, File file) {
        return BooleanUtils.and(new boolean[] { directory.startsWith(outer.getBaseDirectory().toPath()), file.toPath().startsWith(directory) });
    }
}
