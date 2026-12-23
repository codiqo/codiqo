package io.codiqo.llm.review;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Lists;

import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
public class FindingTriage {
    /** null when the answer has no such field, which {@link TriageAnswerKind} refuses instead of judging no finding */
    private List<FindingVerdict> verdicts;
    /** what each triage turn used, in the order of the findings, each a session of its own */
    private List<SessionUsage> usages = Lists.newArrayList();
    /** each triage turn's answer as it was submitted, in the same order */
    private List<String> answers = Lists.newArrayList();
    /** what the triage was asked about, kept beside the verdicts for the tool's severity; never part of the answer */
    @JsonIgnore
    private List<StaticFinding> findings = Lists.newArrayList();
}
