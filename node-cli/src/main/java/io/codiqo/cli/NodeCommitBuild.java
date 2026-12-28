package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;

import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Multimap;

import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.testing.TestRuns;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.submit.SubmissionContext;
import io.codiqo.submit.outcome.BuildVerdict;
import io.codiqo.submit.outcome.CommitBuild;
import io.codiqo.util.Fetch;
import io.codiqo.util.JGit;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

/**
 * The commit's build as a Node workspace has it: the toolchain pinned at the commit, a frozen install, and the tests and
 * linter of the packages the commit changed. Nothing is compiled, and nothing here breaks a commit: the analysis reads
 * sources, so a commit whose install no longer works, because a registry dropped a package or a native module does not
 * build on this machine, is analysed without coverage, tests and lint findings instead of not at all.
 */
public final class NodeCommitBuild implements CommitBuild {
    private static final String MANIFEST = "package.json";
    private static final Map<String, List<String>> FROZEN_INSTALL = Map.of(
            "pnpm", List.of("install", "--frozen-lockfile"),
            "yarn", List.of("install", "--frozen-lockfile"),
            "npm", List.of("ci"));

    private final RunArgs args;
    private final LogFactory logFactory;
    private final Log log;
    private final Fetch fetch;
    /** off, the project's own tools are left alone and only its sources are read */
    private final boolean tools;
    /** the script a package's tests need run before them, such as one generating the configuration they import */
    private final Optional<String> prepare;
    private final List<WorkspacePackage> packages = Lists.newArrayList();
    private Optional<Toolchain> installed = Optional.empty();
    private File temp;

    public NodeCommitBuild(RunArgs args, boolean tools, Optional<String> prepare, Fetch fetch, LogFactory logFactory) {
        this.args = Objects.requireNonNull(args);
        this.tools = tools;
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
        git(temp, "clone", "--quiet", "--shared", "--no-checkout", "--no-tags", "--single-branch", original.getDirectory().getPath(), clone.getPath());
        git(clone, "-c", "core.hooksPath=/dev/null", "checkout", "--quiet", "--force", "--detach", args.getCommitId());
        Repository checkedOut = JGit.openRepository(clone);
        args.setGit(checkedOut);
        log.info("checked out %s into %s", args.getCommitId(), clone);
        return () -> {
            args.setGit(original);
            checkedOut.close();
            FileUtils.deleteDirectory(temp);
        };
    }
    @Override
    public BuildVerdict compile() throws Exception {
        StopWatch stopWatch = StopWatch.createStarted();
        if (tools) {
            try {
                ToolPins pins = ToolPins.read(args.getGit().getWorkTree());
                log.info("the commit pins %s and %s", pins.getNode().map(ToolPins.Pin::toString).orElse("no Node"), pins.getPackageManager());
                Toolchain toolchain = Toolchain.install(pins, commitDate(), temp, logFactory, fetch);
                log.info("using Node %s and %s %s", toolchain.getNodeVersion(), toolchain.getPackageManager(), toolchain.getPackageManagerVersion());
                installed = install(toolchain);
            } catch (IOException err) {
                log.warn("the commit's toolchain could not be set up, so it is analysed without tests and lint: %s", err);
            }
        }
        return BuildVerdict.passed(Optional.of(stopWatch.getDuration()));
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
                packages.add(new WorkspacePackage(
                        directory,
                        manifest.getParentFile(),
                        workTree,
                        manifest(manifest),
                        new File(new File(args.getOutputDirectory(), "reports-" + args.getCommitId()), directory.replace('/', '-'))));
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
        StopWatch stopWatch = StopWatch.createStarted();
        Multimap<WorkspacePackage, Path> changed = changedSources();
        if (installed.isPresent()) {
            PackageChecks checks = new PackageChecks(args.getGit().getWorkTree(), installed.get(), log);
            if (CollectionUtils.isNotEmpty(changed.keySet())) {
                checks.buildDependencies(changed.keySet(), new File(args.getOutputDirectory(), "build-" + args.getCommitId() + ".log"), args.getBuildTimeout());
            }
            for (WorkspacePackage pkg : changed.keySet()) {
                Duration left = args.getBuildTimeout().minus(stopWatch.getDuration());
                if (left.isPositive()) {
                    if (prepare.isPresent()) {
                        checks.prepare(pkg, prepare.get(), left);
                    }
                    checks.test(pkg, changed.get(pkg), left);
                    checks.lint(pkg, changed.get(pkg), left);
                } else {
                    log.warn("the build's time ran out before the tests of %s", pkg.getId());
                }
            }
        }
        /** a package's build may rewrite tracked files, its manifest's exports among them, and the analysis reads the commit's own */
        git(args.getGit().getWorkTree(), "-c", "core.hooksPath=/dev/null", "checkout", "--quiet", "--force", "HEAD", "--", ".");
        return BuildVerdict.tested(TestRuns.read(changed.keySet().stream().map(WorkspacePackage::getReports).toList(), log), Optional.of(stopWatch.getDuration()));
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
    /** a manifest the commit broke still marks where its package lies, and the package goes by its directory's name */
    private JsonNode manifest(File file) {
        try {
            return JsonMapper.shared().readTree(file);
        } catch (JacksonException err) {
            log.warn("%s is not valid JSON, so its package has no name, scripts or exports: %s", file, err.getOriginalMessage());
            return MissingNode.getInstance();
        }
    }
    private Optional<Toolchain> install(Toolchain toolchain) throws IOException {
        StopWatch stopWatch = StopWatch.createStarted();
        List<String> command = Lists.newArrayList(toolchain.getPackageManagerCommand());
        command.addAll(FROZEN_INSTALL.get(toolchain.getPackageManager()));

        File output = new File(args.getOutputDirectory(), "install-" + args.getCommitId() + ".log");
        int exit = Command.run(args.getGit().getWorkTree(), toolchain.getEnvironment(), args.getBuildTimeout(), output, command);
        if (exit == 0) {
            log.info("installed the workspace in %s", stopWatch);
            return Optional.of(toolchain);
        }
        log.warn("the workspace could not be installed (exit %d after %s, see %s), so it is analysed without tests and lint", exit, stopWatch, output);
        return Optional.empty();
    }
    /** the changed sources still in the work tree, each relative to its package */
    private Multimap<WorkspacePackage, Path> changedSources() throws IOException {
        Multimap<WorkspacePackage, Path> toReturn = LinkedHashMultimap.create();
        ModuleSet modules = projects();
        for (String path : JGit.changedPaths(args.getGit(), args.getCommitId())) {
            File file = new File(args.getGit().getWorkTree(), path);
            boolean read = BooleanUtils.and(new boolean[] { FilenameUtils.isExtension(path, FileKinds.TYPESCRIPT.getExtensions()), file.isFile(), BooleanUtils.negate(args.isExcludedPath(args.getGit().getWorkTree(), file)) });
            if (read) {
                modules.owner(file).map(WorkspacePackage.class::cast).ifPresent(pkg -> toReturn.put(pkg, pkg.getBaseDirectory().toPath().relativize(file.toPath())));
            }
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
        int exit = Command.run(directory, Map.of("GIT_TERMINAL_PROMPT", "0"), args.getBuildTimeout(), output, command);
        if (exit != 0) {
            throw new IOException(command + " exited with " + exit + ": " + FileUtils.readFileToString(output, "UTF-8"));
        }
    }
}
