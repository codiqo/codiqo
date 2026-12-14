package io.codiqo.api.review;

import java.util.List;

import org.apache.commons.lang3.tuple.ImmutablePair;

/**
 * The places a question about one symbol found, with the line the symbol was found on. That line can differ from the
 * line asked about: an agent counts lines from a diff's hunk, the parent's version of the file or a listing it read
 * earlier. On one commit it named a line one to four lines off in about a quarter of its questions, and over four
 * commits, looked for within five lines of the line asked about, 18 of 99 questions still found nothing, among them
 * lines past the file's end. So a name not on the line asked about is looked for at its nearest line in the file, and
 * the agent is told where it was found: it then sees which occurrence the answer is for.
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
