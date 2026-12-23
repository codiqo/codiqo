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
 *
 * <p>
 * An answer found {@link #byName} has no such line: the symbol was not found in the file as it was asked, and its places are the
 * declarations of that name on the classpath of the file's module.
 */
public final class CodeAnswer extends ImmutablePair<Integer, List<CodeReference>> {
    /** lines count from 1, so no symbol is found on this one */
    private static final int NO_LINE = 0;

    public CodeAnswer(int line, List<CodeReference> places) {
        super(line, places);
    }
    public int getLine() {
        return getLeft();
    }
    public List<CodeReference> getPlaces() {
        return getRight();
    }
    /** whether the places were found by the symbol's name alone, not from a line of the file asked about */
    public boolean isByName() {
        return getLine() == NO_LINE;
    }
    public static CodeAnswer byName(List<CodeReference> places) {
        return new CodeAnswer(NO_LINE, places);
    }
}
