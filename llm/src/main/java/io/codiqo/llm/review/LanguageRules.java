package io.codiqo.llm.review;

import java.util.List;

import org.apache.commons.lang3.tuple.ImmutablePair;

/** What the languages a commit changes add to its agents' prompts ({@link ReviewLanguages#rules}). */
public final class LanguageRules extends ImmutablePair<List<String>, Boolean> {
    public LanguageRules(List<String> namingRules, boolean explainedChangesAccepted) {
        super(namingRules, explainedChangesAccepted);
    }
    /** how a reviewer writes a unit's signature, one rule per language the commit changes */
    public List<String> getNamingRules() {
        return getLeft();
    }
    /** whether the agents are told that a change of behaviour its author explained is no defect */
    public boolean isExplainedChangesAccepted() {
        return getRight();
    }
}
