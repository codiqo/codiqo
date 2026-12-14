package io.codiqo.api.review;

import java.util.List;

import org.apache.commons.lang3.tuple.ImmutablePair;

/**
 * The places a question about one symbol found, with the line the symbol was found on. That line can differ from the
 * line asked about: an agent counts lines from a diff's hunk or a listing it read earlier, and named a line one to
 * four lines off in about a quarter of its questions on one commit, so a name not on the line asked about is looked for on
 * the lines next to it, and the agent is told where it was found.
 */
public final class CodeAnswer extends ImmutablePair<Integer, List<CodeReference>> {
    public CodeAnswer(int line, List<CodeReference> places) {
        super(line, places);
    }
    public int getLine() {
        return getLeft();
    }
    public List<CodeReference> getPlaces() {
        return getRight();
    }
}
