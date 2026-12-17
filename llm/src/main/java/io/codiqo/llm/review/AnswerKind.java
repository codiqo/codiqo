package io.codiqo.llm.review;

import tools.jackson.databind.JsonNode;

/**
 * What one answer tool accepts: its schema, how a call's arguments are read, and what they are checked against in the
 * commit. OpenCode checks a call against the schema before the call reaches {@link ReviewAnswers}, so the schema states
 * what the prompt asks for; the read then refuses what a schema cannot express (a unit left without a label, a finding
 * judged twice). Every refusal names the path of the value it is about ({@code labels[2].category: ...}), and a problem
 * that belongs to no single entry names the list ({@code labels: U5 has no label}), so the agent corrects exactly that
 * within its turn. A kind that checks an answer against the commit is built per review, with what it checks against.
 *
 * <p>
 * The schema is the kind class's static {@code schema()}, not a method of the instance: {@link AnswerTool#inputSchema()}
 * lists every tool's schema when the answer server starts, and the labelling and triage kinds can be built only once the
 * build hands over the units and findings they check against. A kind registered with {@link ReviewAnswers} is therefore
 * read against the schema of its tool's own class.
 *
 * <p>
 * The two agree in one direction only. The read must take every well-formed answer the schema lets through: a field the
 * schema requires that the read cannot take would refuse such an answer on every call, and the agent could not correct
 * it. The read may be more lenient than the schema (a lone observation written as a string, a bug list left out), since
 * OpenCode refuses that shape before the read sees it, and it refuses what the schema cannot express: a constraint
 * against the commit, or a value past its Java type, such as a line beyond the range of an int. AnswerKindsTest reads one
 * answer with only the required fields and one with every field for each kind; it samples the agreement, it cannot
 * prove it.
 */
public interface AnswerKind<T> {
    AnswerTool getTool();
    /** @throws ReviewAnswers.RefusedAnswerException naming each problem by its path, when the arguments are no answer the review can take */
    T read(JsonNode arguments);
}
