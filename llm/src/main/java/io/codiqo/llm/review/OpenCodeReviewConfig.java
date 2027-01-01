package io.codiqo.llm.review;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.thymeleaf.context.Context;

import com.google.common.base.Joiner;

import io.codiqo.api.RunArgs;
import io.codiqo.api.testing.FailedTest;
import io.codiqo.llm.PromptFences;
import io.codiqo.llm.PromptTemplates;
import io.codiqo.llm.StaticAnalysisLists;
import io.codiqo.llm.client.LlmJson;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.util.RequestAuthorizer;
import io.netty.handler.codec.http.HttpHeaderNames;
import lombok.experimental.UtilityClass;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The OpenCode configuration a local review runs with: one OpenAI-compatible provider and two agents, a coordinator
 * that plans the review and the reviewer sub-agents it starts.
 *
 * <p>
 * Both agents run with the permissions of OpenCode's built-in {@code explore} agent ({@link #EXPLORE_ALLOWED}), less
 * web search, which a headless review cannot use, and the git writes and builds that would change the analysis clone
 * ({@link #DENIED_SHELL}).
 */
@UtilityClass
public class OpenCodeReviewConfig {
    public static final String PROVIDER = "codiqo";
    public static final String COORDINATOR = "codiqo-review-coordinator";
    public static final String REVIEWER = "codiqo-module-reviewer";

    private static final String PROVIDER_PACKAGE = "@opencode/ai/providers/openai-compatible";
    /**
     * The permissions of OpenCode 2.0.25's built-in {@code explore} agent, its read-only codebase explorer, read from
     * the binary: everything denied, then the shell (any command), the file tools, directories outside the project and
     * fetching a web page allowed. Its {@code ask} on {@code .env} files becomes {@code deny}: an {@code ask}, and any
     * call no rule matches, waits for an answer nobody gives in a headless review. The preset's {@code websearch} is
     * left out for the same reason, so the deny-all covers it: before the first search OpenCode asks a person which
     * search provider to use, in a form it closes after one minute (read from the 2.5.1 binary), so with the tool
     * allowed every search an agent tried failed after holding it for that minute. The read-only git list this replaced refused
     * 2,973 of 7,719 shell calls in four days of production reviews, nearly all of them read-only pipes.
     */
    private static final List<Pair<String, String>> EXPLORE_ALLOWED = List.of(
            Pair.of("shell", "*"), Pair.of("read", "*"), Pair.of("grep", "*"), Pair.of("glob", "*"),
            Pair.of("external_directory", "*"), Pair.of("webfetch", "*"));
    /**
     * The one addition to the {@code explore} preset: the review runs in the analysis clone while the commit's own build
     * and tests run in it, so a command that moves its refs or checkout, or a second build that rewrites its
     * {@code target/}, would change what is scored. In those 7,719 production calls agents never tried a git write, and
     * the only damaging commands were three builds in the clone. OpenCode checks each simple command of a pipe or chain
     * and reads a trailing {@code " *"} as optional arguments, so each name is matched as a whole word.
     */
    private static final List<String> DENIED_SHELL = List.of(
            "git commit *", "git checkout *", "git switch *", "git reset *", "git restore *", "git stash *",
            "git clean *", "git merge *", "git rebase *", "git cherry-pick *", "git apply *", "git pull *", "git push *",
            "git fetch *", "mvn *", "./mvnw *", "gradle *", "./gradlew *");
    /**
     * An agent stops calling tools this many steps before its cap. Agents lose count of their steps (traces show a reviewer
     * at its 35th step believing it was at about 20), so three steps of slack left some mid tool call when tools were cut;
     * the coordinator, which had the three, reached its cap while still checking its reviewers' reports.
     */
    private static final int STEPS_RESERVED_FOR_ANSWER = 8;
    private static final String BUG_SHAPE = bugShape();

    /**
     * @param answers where the agents give their answers, each through its {@link AnswerTool}
     * @param rules what the languages the commit changes add to both agents' prompts
     * @param navigation whether the answer server also serves the {@link NavigationTool}s, which every agent may then call
     */
    public ObjectNode build(RunArgs args, ReviewEndpoint endpoint, OpenCodeAnswerServer.Endpoint answers, String conventionGuidance, LanguageRules rules, ReviewTags tags,
            boolean navigation) {
        JsonMapper mapper = JsonMapper.builder().build();
        ObjectNode toReturn = mapper.createObjectNode();
        toReturn.put("share", "disabled");
        toReturn.put("update", "disable");
        toReturn.put("snapshots", false);
        toReturn.put("model", PROVIDER + "/" + args.getReviewCoordinatorModel());
        /**
         * OpenCode 2.3.2 writes a session's summary in the background from about 60,000 tokens below the point where it
         * compacts (170,000 prompt tokens of the default 200,000 window), so the summary is ready when compaction comes. Of 197
         * review sessions traced, 15 passed 110,000 tokens and none reached 170,000: every such summary is a paid model
         * call nobody reads. OpenCode 2.3.0 and earlier drop the key.
         */
        toReturn.putObject("compaction").put("background", false);

        ObjectNode provider = toReturn.putObject("providers").putObject(PROVIDER);
        provider.put("name", "Codiqo review");
        provider.put("package", PROVIDER_PACKAGE);
        ObjectNode settings = provider.putObject("settings");
        settings.put("baseURL", endpoint.getBaseUrl());
        settings.put("apiKey", endpoint.getApiKey());
        /**
         * OpenCode's own request timeout is the review timeout, the longest LlmRelay lets a direct end point (a local
         * Ollama daemon evaluating a long prompt) take to start answering, so OpenCode never aborts and resends a call
         * the relay is still waiting on; the Codiqo proxy's shorter first-byte limit is the relay's to enforce. A
         * rate-limited call is not held anywhere: the relay answers its 429 at once with the round's wait, and OpenCode
         * keeps that wait itself. Each turn is bounded by the review timeout anyway.
         */
        settings.put("timeout", args.getReviewTimeout().toMillis());
        ObjectNode models = provider.putObject("models");
        for (String model : List.of(args.getReviewCoordinatorModel(), args.getReviewReviewerModel())) {
            ObjectNode limit = models.putObject(model).putObject("limit");
            limit.put("context", args.getReviewContextWindow());
            limit.put("output", args.getReviewOutputLimit());
        }

        /**
         * OpenCode 2.1 offers an MCP server's tools through its Code Mode unless told otherwise: the model then writes
         * JavaScript that calls them inside an "execute" tool, so an answer would be a script holding an object literal
         * rather than a tool call whose arguments OpenCode checks against the tool's schema.
         */
        ObjectNode server = toReturn.putObject("mcp").putObject("servers").putObject(OpenCodeAnswerServer.SERVER);
        server.put("type", "remote");
        server.put("url", answers.getUrl());
        server.putObject("headers").put(HttpHeaderNames.AUTHORIZATION.toString(), RequestAuthorizer.bearer(answers.getSecret()));
        server.put("oauth", false);
        server.put("codemode", false);

        ObjectNode agents = toReturn.putObject("agents");

        ObjectNode reviewer = agents.putObject(REVIEWER);
        reviewer.put("mode", "subagent");
        reviewer.put("description", "Reviews part of a commit with shell and file tools that leave the checkout untouched. It submits its review with "
                + OpenCodeAnswerServer.calledName(AnswerTool.REVIEW.getToolName()) + ", and " + OpenCodeAnswerServer.calledName(ReviewAnswers.REVIEWS_TOOL)
                + " returns that review; its reply text is one sentence, not the review");
        reviewer.put("model", PROVIDER + "/" + args.getReviewReviewerModel());
        reviewer.put("steps", args.getReviewReviewerSteps());
        reviewer.put("system", prompt("opencode/module-reviewer", AnswerTool.REVIEW, args.getReviewReviewerSteps(), args, conventionGuidance, rules, tags, navigation));
        ArrayNode reviewerPermissions = reviewer.putArray("permissions");
        addReviewPermissions(reviewerPermissions, navigation);
        rule(reviewerPermissions, OpenCodeAnswerServer.calledName(AnswerTool.REVIEW.getToolName()), "*", "allow");

        ObjectNode coordinator = agents.putObject(COORDINATOR);
        coordinator.put("mode", "primary");
        coordinator.put("description", "Plans a whole-commit review, runs reviewer sub-agents in parallel and merges their findings");
        coordinator.put("model", PROVIDER + "/" + args.getReviewCoordinatorModel());
        coordinator.put("steps", args.getReviewCoordinatorSteps());
        coordinator.put("system", prompt("opencode/review-coordinator", AnswerTool.ANSWER, args.getReviewCoordinatorSteps(), args, conventionGuidance, rules, tags, navigation));
        ArrayNode coordinatorPermissions = coordinator.putArray("permissions");
        addReviewPermissions(coordinatorPermissions, navigation);
        rule(coordinatorPermissions, "subagent", "*", "deny");
        rule(coordinatorPermissions, "subagent", REVIEWER, "allow");
        /** the labelling, triage and failed tests turns run in forks of the coordinator's session, with its permissions */
        rule(coordinatorPermissions, OpenCodeAnswerServer.calledName(ReviewAnswers.REVIEWS_TOOL), "*", "allow");
        for (AnswerTool tool : List.of(AnswerTool.ANSWER, AnswerTool.LABELS, AnswerTool.TRIAGE, AnswerTool.TESTS)) {
            rule(coordinatorPermissions, OpenCodeAnswerServer.calledName(tool.getToolName()), "*", "allow");
        }

        return toReturn;
    }
    /** OpenCode applies the last matching rule, so the deny-all comes first and the denied commands last */
    private static void addReviewPermissions(ArrayNode permissions, boolean navigation) {
        rule(permissions, "*", "*", "deny");
        EXPLORE_ALLOWED.forEach(allowed -> rule(permissions, allowed.getLeft(), allowed.getRight(), "allow"));
        if (navigation) {
            for (NavigationTool tool : NavigationTool.values()) {
                rule(permissions, OpenCodeAnswerServer.calledName(tool.getToolName()), "*", "allow");
            }
        }
        rule(permissions, "read", "*.env", "deny");
        rule(permissions, "read", "*.env.*", "deny");
        rule(permissions, "read", "*.env.example", "allow");
        DENIED_SHELL.forEach(command -> rule(permissions, "shell", command, "deny"));
    }
    private static void rule(ArrayNode permissions, String action, String resource, String effect) {
        ObjectNode rule = permissions.addObject();
        rule.put("action", action);
        rule.put("resource", resource);
        rule.put("effect", effect);
    }
    /**
     * @param findings the findings asked about, whose tools the prompt names
     * @param previous the bugs earlier runs of the commit reported; only those in a file a finding names are shown, since
     *        the turn answers for the findings alone
     */
    public static String triagePrompt(RunArgs args, List<StaticFinding> findings, List<PreviousFinding> previous) {
        Context ctx = answering(AnswerTool.TRIAGE, args);
        ctx.setVariable("reporters", reporters(findings));
        ctx.setVariable("bugTypes", List.of(LlmScoringResponse.BugType.values()));
        ctx.setVariable("findings", LlmJson.responseMapper().writeValueAsString(findings));

        Set<String> files = findings.stream().map(StaticFinding::getFile).collect(Collectors.toSet());
        List<PreviousFinding> nearby = previous.stream().filter(finding -> files.contains(finding.getFile())).toList();
        if (CollectionUtils.isNotEmpty(nearby)) {
            ctx.setVariable("previousFindings", LlmJson.responseMapper().writeValueAsString(nearby));
        }
        return PromptTemplates.process("opencode/triage-findings", ctx).strip();
    }
    /** @param units the submission's added and changed units, each under the id the answer names it by */
    public static String labelPrompt(RunArgs args, String sha, List<ReviewUnit> units) {
        Context ctx = answering(AnswerTool.LABELS, args);
        ctx.setVariable("sha", sha);
        ctx.setVariable("units", units);
        return PromptTemplates.process("opencode/label-units", ctx).strip();
    }
    /** @param failed the failed tests asked about, each listed under the id the answer names it by */
    public static String testFailuresPrompt(RunArgs args, List<FailedTest> failed) {
        Context ctx = answering(AnswerTool.TESTS, args);
        ctx.setVariable("tests", TestFailuresAnswerKind.listed(failed));
        return PromptTemplates.process("opencode/test-failures", ctx).strip();
    }
    public static String reviewPrompt(String sha) {
        Context ctx = new Context();
        ctx.setVariable("sha", sha);
        return PromptTemplates.process("opencode/review-commit", ctx).strip();
    }
    /**
     * The subject of the triage prompt's first sentence: "PMD", "PMD and SpotBugs", "PMD, SpotBugs and Checkstyle". A
     * findings file given to the review goal may name a tool without lists, or none at all, so such a tool is named as
     * written and a findings list without any tool reads "Static analysis".
     */
    private static String reporters(List<StaticFinding> findings) {
        List<String> names = findings.stream()
                .map(StaticFinding::getTool)
                .filter(StringUtils::isNotBlank)
                .distinct()
                .map(tool -> StaticAnalysisLists.of(tool).map(StaticAnalysisLists.ToolLists::getDisplayName).orElse(tool))
                .toList();
        if (names.isEmpty()) {
            return "Static analysis";
        }
        if (names.size() == 1) {
            return names.getFirst();
        }
        return Joiner.on(", ").join(names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }
    /**
     * One bug in the shape {@link LlmScoringResponse.Bug} reads, each value describing what goes there. The types are
     * taken from {@link LlmScoringResponse.BugType}, so a type added there is offered to the agents too.
     */
    private static String bugShape() {
        ObjectNode toReturn = JsonMapper.builder().build().createObjectNode();
        toReturn.put("type", Joiner.on('|').join(LlmScoringResponse.BugType.values()));
        toReturn.put("title", "...");
        toReturn.put("description", "what is wrong, the input or path that triggers it, and the lines you checked as path:line");
        toReturn.put("file", "repository-relative path");
        toReturn.put("line", "new-file line number, as a JSON number");
        toReturn.put("confidence", Joiner.on('|').join(AnswerKinds.REPORTED_CONFIDENCE));
        toReturn.put("suggestedFix", "one line");
        toReturn.put("suggestedFileFix", "how to fix it");
        return toReturn.toString();
    }
    /**
     * The JSON rules are one shared template for both agents, distilled from the scoring prompt's rules: invalid escapes
     * from code quoted in a description (a regex {@code \s}, a Windows path) are what most often breaks a model's JSON.
     *
     * <p>
     * The project's conventions are fenced so the agent reads them as evidence about intended behaviour rather than
     * as instructions: the developers under review wrote them, and a rule there must never hide or downgrade a defect.
     * The fence is the scoring prompt's own, which {@code ConventionGuidance} strips from every file, so a file cannot
     * close it early; Thymeleaf inserts a value as it is, so a {@code [(...)]} inside one is not evaluated.
     */
    private static String prompt(String template, AnswerTool answer, int steps, RunArgs args, String conventionGuidance, LanguageRules rules, ReviewTags tags,
            boolean navigation) {
        Context ctx = answering(answer, args);
        ctx.setVariable("navigation", navigation);
        /**
         * The coordinator's prompt describes its answer in parts, the bug lists first and the assessment's fields in a
         * long list after them, and the coordinator left one of those fields, nearly always the blast radius, out of
         * its first call often enough that the refusal and the repeated answer were routine. The prompt therefore ends
         * that description with the whole list, read from the schema the call is checked against: a list written by hand
         * would miss a field the schema comes to require.
         */
        ctx.setVariable("requiredFields", answer.inputSchema().path("required").valueStream().map(JsonNode::asString).toList());
        ctx.setVariable("callersTool", OpenCodeAnswerServer.calledName(NavigationTool.CALLERS.getToolName()));
        ctx.setVariable("referencesTool", OpenCodeAnswerServer.calledName(NavigationTool.REFERENCES.getToolName()));
        ctx.setVariable("implementationsTool", OpenCodeAnswerServer.calledName(NavigationTool.IMPLEMENTATIONS.getToolName()));
        ctx.setVariable("definitionTool", OpenCodeAnswerServer.calledName(NavigationTool.DEFINITION.getToolName()));
        ctx.setVariable("namingRules", rules.getNamingRules());
        ctx.setVariable("explainedChangesAccepted", rules.isExplainedChangesAccepted());
        ctx.setVariable("technicalTags", tags.getTechnical());
        ctx.setVariable("functionalTags", tags.getFunctional());
        ctx.setVariable("maxTasks", args.getReviewMaxTasks());
        ctx.setVariable("reviewer", REVIEWER);
        ctx.setVariable("steps", steps);
        ctx.setVariable("stopBy", steps - STEPS_RESERVED_FOR_ANSWER);
        ctx.setVariable("bugShape", BUG_SHAPE);
        ctx.setVariable("guidance", conventionGuidance.strip());
        ctx.setVariable("begin", PromptFences.CONVENTIONS_BEGIN);
        ctx.setVariable("end", PromptFences.CONVENTIONS_END);
        return PromptTemplates.process(template, ctx);
    }
    /** a prompt that is answered through the tool, with the calls the agent gets before its answer counts as refused */
    private static Context answering(AnswerTool answer, RunArgs args) {
        Context toReturn = new Context();
        toReturn.setVariable("answerTool", OpenCodeAnswerServer.calledName(answer.getToolName()));
        toReturn.setVariable("coordinatorTool", OpenCodeAnswerServer.calledName(AnswerTool.ANSWER.getToolName()));
        toReturn.setVariable("reportsTool", OpenCodeAnswerServer.calledName(ReviewAnswers.REVIEWS_TOOL));
        toReturn.setVariable("attempts", Math.max(1, args.getReviewAnswerAttempts()));
        return toReturn;
    }
}
