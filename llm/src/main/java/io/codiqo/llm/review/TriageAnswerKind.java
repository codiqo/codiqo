package io.codiqo.llm.review;

import java.util.List;
import java.util.Objects;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Lists;
import com.google.common.collect.Multiset;

import io.codiqo.llm.FindingKey;
import io.codiqo.llm.schema.LlmScoringResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** The triage turn's answer ({@link AnswerTool#TRIAGE}): one verdict per static-analysis finding it was asked about. */
public class TriageAnswerKind implements AnswerKind<FindingTriage> {
    private static final String VERDICTS = "verdicts";

    private final List<StaticFinding> asked;

    public TriageAnswerKind(List<StaticFinding> asked) {
        this.asked = List.copyOf(asked);
    }
    @Override
    public AnswerTool getTool() {
        return AnswerTool.TRIAGE;
    }
    /**
     * One verdict per finding asked about, as the prompt asks. Refused: no list, a null entry, a verdict that is not one
     * of the three (read as null, since unknown enum values are read leniently), a defect without a known severity or bug
     * type, a verdict on a finding that was not asked about or one judged twice, and a finding left without a verdict.
     */
    @Override
    public FindingTriage read(JsonNode arguments) {
        AnswerKinds.requireList(arguments, VERDICTS);
        FindingTriage toReturn = AnswerKinds.read(arguments, FindingTriage.class);

        List<String> problems = Lists.newArrayList();
        Multiset<FindingKey> unjudged = HashMultiset.create(asked.stream().map(finding -> FindingKey.of(finding.getTool(), finding.getRule(), finding.getFile(), finding.getLine())).toList());
        for (int i = 0; i < toReturn.getVerdicts().size(); i++) {
            FindingVerdict verdict = toReturn.getVerdicts().get(i);
            String entry = AnswerKinds.entry(VERDICTS, i);
            if (Objects.isNull(verdict)) {
                problems.add(entry + ": null; every entry is a verdict object");
            } else {
                String named = verdict.getTool() + " " + verdict.getRule() + " at " + verdict.getFile() + ":" + verdict.getLine();
                if (unjudged.remove(FindingKey.of(verdict.getTool(), verdict.getRule(), verdict.getFile(), verdict.getLine()))) {
                    if (Objects.isNull(verdict.getVerdict())) {
                        problems.add(entry + ".verdict: " + named + " has no known verdict");
                    } else if (verdict.getVerdict() == FindingVerdict.Verdict.DEFECT) {
                        if (Objects.isNull(verdict.getSeverity())) {
                            problems.add(entry + ".severity: " + named + " is a defect without a known severity");
                        }
                        if (Objects.isNull(verdict.getType())) {
                            problems.add(entry + ".type: " + named + " is a defect without a known bug type");
                        }
                    }
                } else {
                    problems.add(entry + ": " + named + " is not a listed finding, or is judged twice");
                }
            }
        }
        for (FindingKey finding : unjudged) {
            problems.add(VERDICTS + ": " + finding.getTool() + " " + finding.getRule() + " at " + finding.getFile() + ":" + finding.getLine() + " has no verdict");
        }
        AnswerKinds.refuseProblems(problems);
        return toReturn;
    }
    public static ObjectNode schema() {
        ObjectNode verdict = AnswerKinds.object();
        ObjectNode verdictProperties = verdict.putObject("properties");
        verdictProperties.set("tool", AnswerKinds.string());
        verdictProperties.set("rule", AnswerKinds.string());
        verdictProperties.set("file", AnswerKinds.string());
        verdictProperties.set("line", AnswerKinds.integer());
        verdictProperties.set("verdict", AnswerKinds.lowercaseEnumOf(FindingVerdict.Verdict.values()));
        verdictProperties.set("severity", AnswerKinds.lowercaseEnumOf(FindingVerdict.Severity.values()));
        verdictProperties.set("type", AnswerKinds.enumOf(LlmScoringResponse.BugType.values()));
        verdictProperties.set("reason", AnswerKinds.string());
        verdictProperties.set("suggestedFix", AnswerKinds.string());
        /** a findings file given to the review goal may name no tool or rule, and a verdict copies the finding as it is */
        AnswerKinds.required(verdict, "file", "line", "verdict", "reason");

        ObjectNode toReturn = AnswerKinds.object();
        toReturn.putObject("properties").set(VERDICTS, AnswerKinds.arrayOf(verdict));
        AnswerKinds.required(toReturn, VERDICTS);
        return toReturn;
    }
}
