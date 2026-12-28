package io.codiqo.llm.review;

import java.util.List;
import java.util.Objects;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.llm.client.LlmJson;
import io.codiqo.llm.schema.LlmScoringResponse;
import lombok.Data;
import lombok.NoArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.util.StdConverter;

/**
 * The coordinator's answer ({@link AnswerTool#ANSWER}): the merged findings, the assessment of the whole commit and the
 * work split, every area a task with its paths. Its own unit labels are not asked for: the reviewers' are used.
 */
public class CoordinatorAnswerKind implements AnswerKind<CoordinatorAnswerKind.CoordinatorReport> {
    /** the dimensions the coordinator scores, as its prompt lists them; the scoring response's testingCoverage is not asked for */
    public static final List<String> QUALITY_DIMENSIONS = List.of("architectureImpact", "concurrencyRisk", "integrationSurface", "dataIntegrity",
            "securitySensitivity", "scalabilityImpact", "observability", "resilience", "performance");

    private static final String TASKS = "tasks";
    private static final String BLOCK_CATEGORIES = "blockCategories";
    /**
     * What the answer calls the assessment's blastRadiusAnalysis. The coordinator model writes a call's fields in
     * alphabetical order, except that it often starts at "blocking" and goes on through the other two bug lists, "major"
     * and "minor", in one go, and it seldom comes back for a field it passed. Under its own name this field sorts right
     * before "blocking", and it was regularly left out, the call refused and the answer repeated; listing the required
     * fields in the prompt did not change that, and "callerImpact", which sorts between the bug lists, was left out as
     * often. "moduleImpact" sorts after them. A required field that sorts before "minor" would be skipped the same way.
     */
    private static final String MODULE_IMPACT = "moduleImpact";
    /**
     * Reads the assessment, whose blastRadiusAnalysis is named {@link #MODULE_IMPACT} and carries the signature changes
     * flat ({@link FlatBlastRadius}): the changed signatures as "signatureChanges", with hasBreakingChanges and
     * breakingChangeType beside them, where LlmScoringResponse nests all three in an object named "signatureChanges". Asked
     * for that object, the coordinator model wrote "signatureChanges" as the list and moved one of the other two fields up
     * beside it in 2 of about 100 production reviews, and each of those answers failed its review: a field named like a
     * list that holds an object is a trap. The mix-in changes this read only; LlmScoringResponse keeps its nested shape
     * everywhere else, the server's own reads and stored responses included.
     */
    private static final ObjectMapper ASSESSMENT = LlmJson.responseMapper().rebuild()
            .addMixIn(LlmScoringResponse.class, AssessmentAnswer.class)
            .build();

    @Override
    public AnswerTool getTool() {
        return AnswerTool.ANSWER;
    }
    /**
     * The answer whole: a part that cannot be read refuses it, so it is corrected within the turn. A work split with no
     * task, a null task and a task without paths are refused rather than left out: a coordinator that split the commit
     * into no area reviewed none of it.
     */
    @Override
    public CoordinatorReport read(JsonNode arguments) {
        AnswerKinds.requireList(arguments, TASKS);
        LlmScoringResponse.Bugs bugs = AnswerKinds.readBugs(arguments);
        LlmScoringResponse assessment = readAssessment(arguments);
        List<LocalReviewModels.Task> tasks = AnswerKinds.read(arguments, Plan.class).getTasks();

        List<String> problems = Lists.newArrayList();
        if (CollectionUtils.isEmpty(tasks)) {
            problems.add(TASKS + ": empty; every area a subagent reviewed is one task with its paths");
        }
        for (int i = 0; i < tasks.size(); i++) {
            LocalReviewModels.Task task = tasks.get(i);
            if (Objects.isNull(task)) {
                problems.add(AnswerKinds.entry(TASKS, i) + ": null; every area is one task with its paths");
            } else if (CollectionUtils.isEmpty(task.getPaths())) {
                problems.add(AnswerKinds.entry(TASKS, i) + ".paths: empty; name the paths the area's subagent reviewed");
            }
        }
        AnswerKinds.refuseProblems(problems);
        return new CoordinatorReport(bugs, assessment, List.copyOf(tasks));
    }
    /** the coordinator's answer as its prompt asks for it, the blast radius flat ({@link FlatBlastRadius}) */
    public static ObjectNode schema() {
        ObjectNode toReturn = AnswerKinds.object();
        ObjectNode properties = toReturn.putObject("properties");

        ObjectNode task = AnswerKinds.object();
        ObjectNode taskProperties = task.putObject("properties");
        ObjectNode paths = AnswerKinds.arrayOf(AnswerKinds.string());
        paths.put("minItems", 1);
        taskProperties.set("paths", paths);
        taskProperties.set("findings", AnswerKinds.integer());
        AnswerKinds.required(task, "paths", "findings");
        ObjectNode tasks = AnswerKinds.arrayOf(task);
        tasks.put("minItems", 1);
        properties.set(TASKS, tasks);
        AnswerKinds.addBugLists(properties);

        properties.set("summary", AnswerKinds.string());
        ObjectNode tags = AnswerKinds.object();
        ObjectNode tagProperties = tags.putObject("properties");
        tagProperties.set("technical", AnswerKinds.arrayOf(AnswerKinds.string()));
        tagProperties.set("functional", AnswerKinds.arrayOf(AnswerKinds.string()));
        AnswerKinds.required(tags, "technical", "functional");
        properties.set("tags", tags);
        properties.set("taskTypes", AnswerKinds.arrayOf(AnswerKinds.lowercaseEnumOf(LlmScoringResponse.TaskType.values())));
        properties.set("taskComplexity", AnswerKinds.scale(RunArgs.COMPLEXITY_SCALE));
        properties.set("taskComplexityRationale", AnswerKinds.string());
        properties.set("taskComplexityNew", AnswerKinds.scale(RunArgs.COMPLEXITY_SCALE));
        properties.set("taskComplexityModified", AnswerKinds.scale(RunArgs.COMPLEXITY_SCALE));

        ObjectNode dimension = AnswerKinds.object();
        ObjectNode dimensionProperties = dimension.putObject("properties");
        dimensionProperties.set("score", AnswerKinds.scale(RunArgs.SCORE_SCALE));
        dimensionProperties.set("rationale", AnswerKinds.string());
        dimensionProperties.set("qualityGateMet", AnswerKinds.bool());
        AnswerKinds.required(dimension, "score", "rationale");
        ObjectNode dimensions = AnswerKinds.object();
        ObjectNode dimensionsProperties = dimensions.putObject("properties");
        QUALITY_DIMENSIONS.forEach(name -> dimensionsProperties.set(name, dimension.deepCopy()));
        dimensions.put("additionalProperties", false);
        properties.set("qualityDimensions", dimensions);

        ObjectNode architecture = AnswerKinds.object();
        ObjectNode architectureProperties = architecture.putObject("properties");
        architectureProperties.set("solidViolations", AnswerKinds.arrayOf(AnswerKinds.string()));
        architectureProperties.set("architectureIssues", AnswerKinds.arrayOf(AnswerKinds.string()));
        AnswerKinds.required(architecture, "solidViolations", "architectureIssues");
        ObjectNode multiplier = AnswerKinds.object();
        multiplier.putObject("properties").set("architectureAnalysis", architecture);
        AnswerKinds.required(multiplier, "architectureAnalysis");
        properties.set("qualityMultiplier", multiplier);

        ObjectNode blast = AnswerKinds.object();
        ObjectNode blastProperties = blast.putObject("properties");
        blastProperties.set("moduleType", AnswerKinds.enumOf(LlmScoringResponse.ModuleType.values()));
        blastProperties.set("signatureChanges", AnswerKinds.arrayOf(AnswerKinds.string()));
        blastProperties.set("hasBreakingChanges", AnswerKinds.bool());
        blastProperties.set("breakingChangeType", AnswerKinds.enumOf(LlmScoringResponse.BreakingChangeType.values()));
        blastProperties.set("explanation", AnswerKinds.string());
        /**
         * The signature fields stay optional, as FlatBlastRadius reads them: a coordinator that wrote breakingChangeType
         * without hasBreakingChanges, while its explanation said no caller breaks, would be pushed by a required flag to
         * write it as true and be charged the breaking-change penalty its own explanation rules out.
         */
        AnswerKinds.required(blast, "moduleType", "explanation");
        properties.set(MODULE_IMPACT, blast);

        properties.set("requiresSeniorReview", AnswerKinds.scale(RunArgs.SCORE_SCALE));
        properties.set("seniorReviewReasons", AnswerKinds.arrayOf(AnswerKinds.string()));
        AnswerKinds.required(toReturn, TASKS, "blocking", "major", "minor", "summary", "tags", "taskTypes", "taskComplexity", "taskComplexityRationale",
                "qualityDimensions", "qualityMultiplier", MODULE_IMPACT, "requiresSeniorReview", "seniorReviewReasons");
        return toReturn;
    }
    /**
     * The assessment, read through {@code ASSESSMENT} without its blockCategories. The unit labels are the reviewers' own
     * (LocalReviewer's reviewerAnswers), which replace that field after the read, and a coordinator once collapsed every
     * reviewer's labels into bare category names, a list of strings where label objects belong: read with the rest, that
     * field alone failed an answer whose every field the review keeps was well formed.
     */
    private static LlmScoringResponse readAssessment(JsonNode arguments) {
        ObjectNode answer = (ObjectNode) arguments.deepCopy();
        answer.remove(BLOCK_CATEGORIES);
        return AnswerKinds.read(ASSESSMENT, answer, LlmScoringResponse.class);
    }

    /** the coordinator's answer as the review takes it: its findings, its assessment and its work split */
    public static final class CoordinatorReport extends ImmutableTriple<LlmScoringResponse.Bugs, LlmScoringResponse, List<LocalReviewModels.Task>> {
        private CoordinatorReport(LlmScoringResponse.Bugs bugs, LlmScoringResponse assessment, List<LocalReviewModels.Task> tasks) {
            super(bugs, assessment, tasks);
        }
        public LlmScoringResponse.Bugs getBugs() {
            return getLeft();
        }
        public LlmScoringResponse getAssessment() {
            return getMiddle();
        }
        public List<LocalReviewModels.Task> getTasks() {
            return getRight();
        }
    }

    @Data
    @NoArgsConstructor
    private static class Plan {
        private List<LocalReviewModels.Task> tasks;
    }

    /**
     * The assessment reads its blastRadiusAnalysis as a {@link FlatBlastRadius}, see {@link #ASSESSMENT}. Unwrapping the
     * nested object onto its parent cannot express this format: Jackson does not unwrap a property named like a property
     * of the object it holds, and the list is "signatureChanges" in both.
     */
    private interface AssessmentAnswer {
        @JsonProperty(MODULE_IMPACT)
        @JsonDeserialize(converter = FlatBlastRadiusConverter.class)
        void setBlastRadiusAnalysis(LlmScoringResponse.BlastRadiusAnalysis blastRadiusAnalysis);
    }

    /**
     * The coordinator's blastRadiusAnalysis as its prompt asks for it. Only these fields are taken from the review; the
     * caller counts are the analysis's own. The nested object written the old way fails the read: its "signatureChanges"
     * is not a list. The signature fields stay null when the answer leaves them out, so a blastRadiusAnalysis without any
     * of them carries no signature changes at all rather than a judgment of none, as an answer without the nested object
     * did. One that names only some of them gets the defaults the nested object gave a left-out field: not breaking, no
     * signatures. Both answers that failed on the nested object left one out, one of them hasBreakingChanges beside a
     * breakingChangeType while its explanation said no caller breaks; requiring the field would fail such answers, and
     * reading its absence as breaking would charge the breaking-change penalty the explanation rules out.
     */
    @Data
    @NoArgsConstructor
    private static class FlatBlastRadius {
        private LlmScoringResponse.ModuleType moduleType;
        private List<String> signatureChanges;
        private Boolean hasBreakingChanges;
        private LlmScoringResponse.BreakingChangeType breakingChangeType;
        private String explanation;
    }

    private static final class FlatBlastRadiusConverter extends StdConverter<FlatBlastRadius, LlmScoringResponse.BlastRadiusAnalysis> {
        @Override
        public LlmScoringResponse.BlastRadiusAnalysis convert(FlatBlastRadius flat) {
            LlmScoringResponse.BlastRadiusAnalysis toReturn = LlmScoringResponse.BlastRadiusAnalysis.builder()
                    .moduleType(flat.getModuleType())
                    .explanation(flat.getExplanation())
                    .build();

            if (BooleanUtils.or(new boolean[] { Objects.nonNull(flat.getSignatureChanges()), Objects.nonNull(flat.getHasBreakingChanges()), Objects.nonNull(flat.getBreakingChangeType()) })) {
                toReturn.setSignatureChanges(LlmScoringResponse.SignatureChanges.builder()
                        .hasBreakingChanges(Boolean.TRUE.equals(flat.getHasBreakingChanges()))
                        .changedSignatures(Lists.newArrayList(CollectionUtils.emptyIfNull(flat.getSignatureChanges())))
                        .breakingChangeType(flat.getBreakingChangeType())
                        .build());
            }
            return toReturn;
        }
    }
}
