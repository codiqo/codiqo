package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.regex.Pattern;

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
import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Multimap;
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
import io.codiqo.util.DownloadFailedException;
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
 * build on this machine, is analysed without coverage, tests and lint findings instead of not at all. An install the
 * registry refused or could not serve says nothing of the commit and stops the run ({@link #registryFailure}).
 */
public final class NodeCommitBuild implements CommitBuild {
    private static final String MANIFEST = "package.json";
    private static final int HASH_LENGTH = 8;
    /** an install script can print without end until the time limit stops it, and the reason an install failed is printed last */
    private static final int INSTALL_OUTPUT_READ_BYTES = 1024 * 1024;
    private static final String NO_CONNECTION = "(?:ENOTFOUND|EAI_AGAIN|ECONNRESET|ECONNREFUSED|ECONNABORTED|EHOSTUNREACH|ENETUNREACH|ETIMEDOUT|ESOCKETTIMEDOUT|ERR_SOCKET_TIMEOUT|EPIPE|EPROTO"
            + "|CERT_HAS_EXPIRED|DEPTH_ZERO_SELF_SIGNED_CERT|SELF_SIGNED_CERT_IN_CHAIN|UNABLE_TO_GET_ISSUER_CERT_LOCALLY|UNABLE_TO_VERIFY_LEAF_SIGNATURE|ERR_TLS_CERT_ALTNAME_INVALID)";
    /** Yarn 1 prints a refused certificate in OpenSSL's words and leaves the code out */
    private static final String REFUSED_CERTIFICATE = "(?:self[- ]signed certificate|unable to get local issuer certificate|unable to verify the first certificate|certificate has expired|Hostname/IP )";
    /** a runner that forces colours on would otherwise put a sequence of letters and digits before every error */
    private static final Pattern COLOUR = Pattern.compile("\\x1B\\[[;\\d]*m");
    /** a login the registry refused, as each package manager ends an install on it */
    private static final Map<String, Pattern> REFUSED = Map.of(
            "pnpm", Pattern.compile("(?m)^\\W*ERR_PNPM_FETCH_40[13]\\b"),
            "yarn", Pattern.compile("(?m)^error An unexpected error occurred: \"http.*Request failed \\W*40[13]\\b"),
            "npm", Pattern.compile("(?m)^npm (?:ERR!|error) code E40[13]\\b"));
    /**
     * A registry that did not serve the install, as each package manager ends it: pnpm 9 and 10 name the network's own
     * code before the request, pnpm 11 only says that the fetch failed. Each is read in its own words, since a commit's
     * install script that cannot reach a database prints the same codes.
     */
    private static final Map<String, Pattern> UNAVAILABLE = Map.of(
            "pnpm", Pattern.compile("(?m)^\\W*ERR_PNPM_(?:FETCH_(?:407|408|429|5\\d\\d)|META_FETCH_FAIL)\\b|^\\W*" + NO_CONNECTION + "\\W+request to http|^\\W*ERROR\\W+fetch failed$"),
            "yarn", Pattern.compile("(?m)^error (?:Error(?: \\[\\w+])?: (?:(?:connect|read|getaddrinfo) " + NO_CONNECTION + "\\b|" + REFUSED_CERTIFICATE + ")|An unexpected error occurred: \"http.*(?:Request failed \\W*(?:407|408|429|5\\d\\d)\\b|" + NO_CONNECTION + "))"),
            "npm", Pattern.compile("(?m)^npm (?:ERR!|error) code (?:E407|E408|E429|E5\\d\\d|" + NO_CONNECTION + ")\\b"));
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
    /** what the toolchain and the install took of the build's time limit, which the tests and the linter share with them */
    private Duration compileTook = Duration.ZERO;
    private boolean installCut;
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
            FileUtils.deleteDirectory(temp);
        };
    }
    @Override
    public BuildVerdict compile() throws Exception {
        StopWatch stopWatch = StopWatch.createStarted();
        /** what an earlier run of the commit left there would be read as this run's when a tool does not start */
        FileUtils.deleteDirectory(reports());
        if (tools) {
            try {
                ToolPins pins = ToolPins.read(args.getGit().getWorkTree());
                log.info("the commit pins %s and %s", pins.getNode().map(ToolPins.Pin::toString).orElse("no Node"), pins.getPackageManager());
                Toolchain toolchain = Toolchain.install(pins, commitDate(), temp, logFactory, fetch);
                log.info("using Node %s and %s %s", toolchain.getNodeVersion(), toolchain.getPackageManager(), toolchain.getPackageManagerVersion());
                installed = install(toolchain, args.getBuildTimeout().minus(stopWatch.getDuration()));
            } catch (IllegalArgumentException err) {
                /**
                 * Only what the commit itself asks for in vain. An outage or a full disk is an IOException and ends the
                 * run: scored now, the commit would stay without tests and lint for good, and a later run can do better.
                 */
                log.warn("the commit's toolchain could not be set up, so it is analysed without tests and lint: %s", err);
            }
        }
        compileTook = stopWatch.getDuration();
        return BuildVerdict.passed(Optional.of(compileTook));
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
                        /** ui/kit and ui-kit read alike once the separator is replaced, and one would overwrite the other's reports */
                        new File(reports(), directory.replace('/', '-') + "-" + Hashing.sha256().hashString(directory, StandardCharsets.UTF_8).toString().substring(0, HASH_LENGTH))));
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
        int unfinished = 0;
        if (installCut) {
            unfinished = changed.keySet().size();
        }
        if (installed.isPresent()) {
            PackageChecks checks = new PackageChecks(args.getGit().getWorkTree(), installed.get(), args.getBuildTimeout().minus(compileTook), log);
            if (CollectionUtils.isNotEmpty(changed.keySet())) {
                checks.buildDependencies(changed.keySet(), new File(args.getOutputDirectory(), "build-" + args.getCommitId() + ".log"));
            }
            for (WorkspacePackage pkg : changed.keySet()) {
                if (prepare.isPresent()) {
                    checks.prepare(pkg, prepare.get());
                }
                if (BooleanUtils.negate(checks.test(pkg, changed.get(pkg)))) {
                    unfinished++;
                }
                checks.lint(pkg, changed.get(pkg));
            }
        }
        /** a package's build may rewrite tracked files, its manifest's exports among them, and the analysis reads the commit's own */
        git(args.getGit().getWorkTree(), "-c", "core.hooksPath=/dev/null", "checkout", "--quiet", "--force", "HEAD", "--", ".");

        TestRun run = TestRuns.read(changed.keySet().stream().map(WorkspacePackage::getReports).toList(), log);
        if (unfinished > 0) {
            /** the packages are named in the log only: the reason is sent as it is for a project that hides its source */
            run = TestRuns.cutShort(run, String.format(Locale.ROOT, "the tests of %d of %d changed packages did not finish within the build's time limit (%s)",
                    unfinished, changed.keySet().size(), args.getBuildTimeout()));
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
        Optional<IOException> registry = registryFailure(toolchain.getPackageManager(), ending(output, INSTALL_OUTPUT_READ_BYTES));
        if (registry.isPresent()) {
            throw registry.get();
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
    /**
     * What stops the run when an install failed on the registry and not on the commit: scored anyway, the commit would
     * stay without tests for good. An outage heals on its own, so it is a {@link DownloadFailedException} and the next
     * run tries again. A refused login does not: every commit fails alike until somebody renews it, so it is an ordinary
     * failure, which halts the project and shows the reason. A package the registry no longer has (404) stays the
     * commit's, since no later run will find it either.
     *
     * @param output what the package manager printed, of which only the lines it ends on count: a retried request is
     *         reported too, and the install can still fail on something else
     */
    @VisibleForTesting
    public static Optional<IOException> registryFailure(String packageManager, String output) {
        String plain = COLOUR.matcher(output).replaceAll(StringUtils.EMPTY);
        if (REFUSED.get(packageManager).matcher(plain).find()) {
            return Optional.of(new IOException("a package registry refused the install's credentials (401 or 403); the login to the project's private registry is missing, has expired or may not read the package"));
        }
        if (UNAVAILABLE.get(packageManager).matcher(plain).find()) {
            return Optional.of(new DownloadFailedException("a package registry did not serve the install"));
        }
        return Optional.empty();
    }
    @VisibleForTesting
    public static String ending(File output, int bytes) throws IOException {
        try (InputStream in = Files.newInputStream(output.toPath())) {
            in.skipNBytes(Math.max(0, output.length() - bytes));
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
