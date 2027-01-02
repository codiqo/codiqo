package io.codiqo.cli;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Repository;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.Iterables;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.submit.CodiqoAccess;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.CommitIndexRun;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.ProjectHalts;
import io.codiqo.submit.auth.CodiqoCredentials;
import io.codiqo.submit.outcome.AnalysedProject;
import io.codiqo.submit.outcome.CommitOutcome;
import io.codiqo.submit.outcome.CommitRun;
import io.codiqo.submit.outcome.LanguageStarter;
import io.codiqo.submit.outcome.ReviewStarter;
import io.codiqo.util.Env;
import io.codiqo.util.Fetch;
import io.codiqo.util.JGit;
import io.codiqo.util.RepositoryUrls;
import lombok.experimental.UtilityClass;

/**
 * Codiqo for a repository of Node packages, started in its root as {@code <command> [codiqo.name=value ...]}. The
 * commands are the Maven plugin's goals a CI runs, by the same names and with the same settings: {@code index-commits}
 * lists the commits to analyse, {@code submit-commit-analysis} analyses one of them and sends the result, and
 * {@code halt-project} halts the project for a run that was killed before it could. A command that fails throws.
 */
@UtilityClass
public class NodeCli {
    /** names a script of a package that its tests need run before them, such as one generating the configuration they import */
    public static final String PREPARE_SCRIPT = "codiqo.prepareScript";
    private static final String ERR_NO_CREDENTIAL = "no codiqo.apiKey given and no browser login stored; "
            + "pass codiqo.apiKey=env:CODIQO_API_KEY, or run the Codiqo Maven plugin's login goal once on this machine";

    public void main(String[] arguments) throws Exception {
        run(new File(StringUtils.EMPTY).getAbsoluteFile(), Arrays.asList(arguments), new SlfLogFactory());
    }
    @VisibleForTesting
    public void run(File directory, List<String> given, LogFactory logFactory) throws Exception {
        String command = Iterables.getFirst(given, StringUtils.EMPTY);
        Arguments arguments = new Arguments(given.stream().skip(1).toList());
        /** a CI gives every command the same settings, and only the analysis runs a package's tests */
        Optional<String> prepare = arguments.take(PREPARE_SCRIPT);
        try (Repository git = JGit.openRepository(directory)) {
            switch (command) {
                case "index-commits" -> indexCommits(git, arguments, logFactory.getLogger(CommitIndexRun.class));
                case "submit-commit-analysis" -> submitCommitAnalysis(git, arguments, prepare, logFactory);
                case "halt-project" -> haltProject(git, arguments, logFactory.getLogger(ProjectHalts.class));
                default -> throw new IllegalArgumentException("'" + command + "' is none of index-commits, submit-commit-analysis and halt-project");
            }
        }
    }
    private void indexCommits(Repository git, Arguments arguments, Log log) throws Exception {
        Path listed = Path.of(arguments.require("codiqo.missingAnalysesOutputFile"));
        Path metadata = Path.of(arguments.require("codiqo.indexMetadataFile"));
        CodiqoAccess access = access(arguments, log);
        RunArgs args = arguments.runArgs();
        AnalysedProject project = project(git);

        CommitIndexRun.builder()
                .repository(git)
                .args(args)
                .projectCode(project.getCode())
                .projectName(project.getName())
                .server(Optional.of(access.server(args, project.getCode())))
                .outputFile(listed)
                .metadataFile(metadata)
                .log(log)
                .build()
                .run();
    }
    private void submitCommitAnalysis(Repository git, Arguments arguments, Optional<String> prepare, LogFactory logFactory) throws Exception {
        String commit = arguments.require("codiqo.commitId");
        File output = new File(arguments.require("codiqo.outputDirectory")).getAbsoluteFile();
        CodiqoAccess access = access(arguments, logFactory.getLogger(CodiqoServer.class));
        RunArgs args = arguments.runArgs();
        args.setOutputDirectory(output);
        args.setReviewTraceDirectory(Optional.ofNullable(args.getReviewTraceDirectory()).orElse(output));
        CodiqoServer server = access.server(args, project(git).getCode());

        try (Fetch fetch = new Fetch(args)) {
            CommitRun run = commitRun(args, git, commit, server, new NodeCommitBuild(args, prepare, fetch, logFactory), logFactory);
            if (run.admit().isEmpty()) {
                DefaultLanguageProcessors.requireRuntime(args);
                if (run.run() instanceof CommitOutcome.Failed failed) {
                    throw failed.getCause();
                }
            }
        }
    }
    private void haltProject(Repository git, Arguments arguments, Log log) throws Exception {
        String commit = JGit.resolveCommit(git, arguments.require("codiqo.commitId"));
        String reason = arguments.require("codiqo.haltReason");
        Optional<File> logFile = arguments.take("codiqo.haltLogFile").map(File::new).filter(File::isFile);
        /** a halt needs no key, so a run that lost its secret is halted too: read by access, a blank one would be refused */
        arguments.written("codiqo.sourceHashKey");
        CodiqoAccess access = access(arguments, log);

        String detail = logFile.isPresent() ? ProjectHalts.tailOf(logFile.get()) : StringUtils.EMPTY;
        if (BooleanUtils.negate(access.halt(arguments.runArgs(), project(git).getCode(), commit, reason, detail))) {
            throw new IOException("the server did not record the halt, see the error above");
        }
    }
    /** the commit's run with its Node build, its repository's branch and URLs told to the server as both plugins tell them */
    public CommitRun commitRun(RunArgs args, Repository git, String commit, CodiqoServer server, NodeCommitBuild build, LogFactory logFactory) throws Exception {
        args.setGit(git);
        JGit.detectDefaultBranch(git).ifPresent(args::setDefaultBranch);
        args.setCommitId(JGit.resolveCommit(git, commit));
        args.setRemoteUrls(JGit.detectRemoteUrls(git));

        return new CommitRun(
                args,
                server,
                build,
                project(git),
                new OutputSerializer(true, logFactory.getLogger(OutputSerializer.class)),
                ReviewStarter.LOCAL,
                LanguageStarter.LOCAL,
                logFactory);
    }
    @VisibleForTesting
    public CodiqoAccess access(Arguments arguments, Log log) {
        String apiUrl = arguments.take("codiqo.apiUrl").orElse(RunArgs.DEFAULT_API_URL);
        String authUrl = arguments.take("codiqo.authUrl").orElse(RunArgs.DEFAULT_AUTH_URL);
        String resourceUrl = arguments.take("codiqo.resourceUrl").orElse(RunArgs.DEFAULT_RESOURCE_URL);
        String apiKey = arguments.take("codiqo.apiKey").orElse(StringUtils.EMPTY);

        return new CodiqoAccess(
                apiUrl,
                resourceUrl,
                /** never the browser itself: a CI has nobody at its terminal */
                () -> CodiqoCredentials.resolve(apiKey, authUrl, resourceUrl, false, log).orElseThrow(() -> new IOException(ERR_NO_CREDENTIAL)),
                arguments.written("codiqo.sourceHidden"),
                arguments.take("codiqo.sourceHashKey").flatMap(Env::resolve),
                log);
    }
    /**
     * The project a repository of Node packages is: the path of its remote, as {@code owner:name} or with every group of a
     * nested one ({@code group:team:name}), or its folder without a remote. The root manifest is not asked: its name is
     * optional, and two repositories may share it, whose commits would then become one project's.
     */
    @VisibleForTesting
    public AnalysedProject project(Repository git) throws URISyntaxException {
        String name = git.getWorkTree().toPath().normalize().getFileName().toString();
        String code = name;
        Optional<String> remote = JGit.detectRemoteUrl(git);
        if (remote.isPresent()) {
            String location = StringUtils.stripEnd(RepositoryUrls.toUri(remote.get()).getPath(), "/");
            List<String> path = Splitter.on('/').omitEmptyStrings().splitToList(Strings.CS.removeEnd(location, Constants.DOT_GIT_EXT));
            name = path.getLast();
            code = Joiner.on(':').join(path);
        }
        return new AnalysedProject(code, name, new ClientInfoModel().name("codiqo-node-cli").buildTool(ClientInfoModel.BuildToolEnum.OTHER));
    }
}
