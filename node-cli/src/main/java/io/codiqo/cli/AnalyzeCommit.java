package io.codiqo.cli;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.lib.Repository;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.llm.client.LocalAssessmentScorer;
import io.codiqo.submit.outcome.CommitOutcome;
import io.codiqo.submit.outcome.CommitRun;
import io.codiqo.util.Fetch;
import io.codiqo.util.JGit;
import lombok.experimental.UtilityClass;
import tools.jackson.databind.json.JsonMapper;

/**
 * Analyses one commit of a Node workspace and writes the submission it would send, sending nothing:
 * {@code <repository> <commit> <output directory> [codiqo.setting=value ...]}. The settings are the ones both plugins
 * take, with {@link NodeCli#PREPARE_SCRIPT}, and {@code codiqo.review=true} has the commit reviewed. A CI sends its commits
 * with {@link NodeCli} instead.
 */
@UtilityClass
public class AnalyzeCommit {
    private static final int REQUIRED = 3;

    public void main(String[] arguments) throws Exception {
        Arguments settings = new Arguments(Lists.asList("codiqo.review=false", Arrays.copyOfRange(arguments, REQUIRED, arguments.length)));
        Optional<String> prepare = settings.take(NodeCli.PREPARE_SCRIPT);

        LogFactory logFactory = new SlfLogFactory();
        Log log = logFactory.getLogger(AnalyzeCommit.class);
        RunArgs args = settings.runArgs();
        args.setOutputDirectory(FileUtils.getFile(arguments[2]).getAbsoluteFile());

        /** the clone is made from another directory, where a relative path leads elsewhere */
        File repository = FileUtils.getFile(arguments[0]).getAbsoluteFile();
        try (Repository git = JGit.openRepository(repository); Fetch fetch = new Fetch(args)) {
            DryRunServer server = new DryRunServer(logFactory.getLogger(DryRunServer.class));
            CommitRun commit = NodeCli.commitRun(args, git, arguments[1], server, new NodeCommitBuild(args, prepare, fetch, logFactory), logFactory);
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
