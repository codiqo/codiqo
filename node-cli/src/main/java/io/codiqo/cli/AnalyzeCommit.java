package io.codiqo.cli;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.lib.Repository;

import com.google.common.collect.Maps;

import io.codiqo.api.BuildTool;
import io.codiqo.api.RunArgs;
import io.codiqo.api.Settings;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.llm.client.LocalAssessmentScorer;
import io.codiqo.submit.OutputSerializer;
import io.codiqo.submit.outcome.AnalysedProject;
import io.codiqo.submit.outcome.CommitOutcome;
import io.codiqo.submit.outcome.CommitRun;
import io.codiqo.submit.outcome.LanguageStarter;
import io.codiqo.submit.outcome.ReviewStarter;
import io.codiqo.util.Fetch;
import io.codiqo.util.JGit;
import lombok.experimental.UtilityClass;
import tools.jackson.databind.json.JsonMapper;

/**
 * Analyses one commit of a Node workspace and writes the submission it would send, sending nothing:
 * {@code <repository> <commit> <output directory> [codiqo.setting=value ...]}. The settings are the ones both plugins
 * take; {@code tools=false} leaves the project's own toolchain alone and reads its sources only, {@code prepare=<script>}
 * names a script that a package's tests need run before them, and {@code codiqo.review=true} has the commit reviewed.
 */
@UtilityClass
public class AnalyzeCommit {
    private static final int REQUIRED = 3;
    private static final String TOOLS = "tools";
    private static final String PREPARE = "prepare";
    /** installed dependencies are untracked, and leaving them out of the index walk spares it most of the files there are */
    private static final String INSTALLED = "node_modules,**/node_modules";

    public void main(String[] arguments) throws Exception {
        Map<String, String> settings = Maps.newHashMap();
        for (String setting : Arrays.asList(arguments).subList(REQUIRED, arguments.length)) {
            settings.put(StringUtils.substringBefore(setting, "="), StringUtils.substringAfter(setting, "="));
        }
        boolean tools = Boolean.parseBoolean(settings.getOrDefault(TOOLS, Boolean.TRUE.toString()));
        settings.remove(TOOLS);
        Optional<String> prepare = Optional.ofNullable(settings.remove(PREPARE));

        LogFactory logFactory = new SlfLogFactory();
        Log log = logFactory.getLogger(AnalyzeCommit.class);
        RunArgs args = new RunArgs();
        args.setBuildTool(BuildTool.NODE);
        args.setReviewEnabled(false);
        args.setDumpAnalysis(true);
        Settings.bind(args, settings);
        args.setOutputDirectory(FileUtils.getFile(arguments[2]).getAbsoluteFile());
        args.setExcludePaths(StringUtils.isEmpty(args.getExcludePaths()) ? INSTALLED : INSTALLED + "," + args.getExcludePaths());

        /** the clone is made from another directory, where a relative path leads elsewhere */
        File repository = FileUtils.getFile(arguments[0]).getAbsoluteFile();
        try (Repository git = JGit.openRepository(repository); Fetch fetch = new Fetch(args)) {
            args.setGit(git);
            args.setCommitId(JGit.resolveCommit(git, arguments[1]));
            args.setRemoteUrls(JGit.detectRemoteUrls(git));

            DryRunServer server = new DryRunServer(logFactory.getLogger(DryRunServer.class));
            String name = repository.toPath().normalize().getFileName().toString();
            CommitRun commit = new CommitRun(
                    args,
                    server,
                    new NodeCommitBuild(args, tools, prepare, fetch, logFactory),
                    new AnalysedProject(name, name, new ClientInfoModel().name("codiqo-node-cli").buildTool(ClientInfoModel.BuildToolEnum.OTHER)),
                    new OutputSerializer(true, logFactory.getLogger(OutputSerializer.class)),
                    ReviewStarter.LOCAL,
                    LanguageStarter.LOCAL,
                    logFactory);
            CommitOutcome outcome = commit.admit().orElseGet(commit::run);
            switch (outcome) {
                case CommitOutcome.Excluded excluded -> log.info("excluded: %s", excluded.getExclusion().getReason());
                case CommitOutcome.Failed failed -> throw failed.getCause();
                case CommitOutcome.Submitted _ -> score(args, server.getSubmissions(), log);
            }
        }
    }
    /** what the server would compute; with no review, no unit has a category and no quality is judged */
    private void score(RunArgs args, List<AnalysisSubmissionModel> submissions, Log log) {
        for (AnalysisSubmissionModel submission : submissions) {
            double score = new LocalAssessmentScorer(args, log)
                    .score(submission, ReviewedAssessment.assessment(submission), ReviewedAssessment.bugs(submission))
                    .getResponse()
                    .getScore();
            /** the dump every run writes precedes the review, whose judgment only the submission itself carries */
            JsonMapper.shared().writeValue(new File(args.getOutputDirectory(), "submitted-" + args.getCommitId() + ".json"), submission);
            log.info("score %s a review: %s", Objects.nonNull(submission.getLocalReview()) ? "with" : "without", score);
        }
    }
}
