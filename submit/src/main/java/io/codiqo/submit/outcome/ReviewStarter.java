package io.codiqo.submit.outcome;

import java.util.Optional;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.llm.ConventionGuidance;
import io.codiqo.submit.CodiqoServer;
import io.codiqo.submit.review.LocalReviewRun;

/** Starts the local review of the checked-out commit, beside its analysis. */
@FunctionalInterface
public interface ReviewStarter {
    /**
     * The agents' review in the commit's work tree, with the project's tags, the commit's previous findings, the model
     * end point the server gives and the language server's answers about the code, when the run imports the work tree.
     */
    ReviewStarter LOCAL = (args, server, navigation, logFactory) -> LocalReviewRun.start(
            args,
            args.getGit().getWorkTree().toPath(),
            args.getCommitId(),
            server.reviewEndpoint(args),
            ConventionGuidance.read(args, logFactory.getLogger(ConventionGuidance.class)),
            server::projectTags,
            () -> server.previousFindings(args.getCommitId()),
            DefaultLanguageProcessors.reviewLanguages(),
            navigation,
            logFactory);

    LocalReviewRun start(RunArgs args, CodiqoServer server, Optional<CodeNavigation> navigation, LogFactory logFactory) throws Exception;
}
