package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.diff.MyersDiff;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;

import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

/**
 * The lines of one change block a formatter could have written: by index, the deleted and the added lines whose tokens
 * the other side has too, in the same order and with nothing changed between them. Splitting
 * {@code <Tile size={4} onClick={open} />} over four lines to give it one more attribute leaves only the new attribute's
 * line, and the line that was split, as work.
 *
 * <p>Both kinds of quote read alike, and a comma or semicolon that ends a line may be missing on the other side, since a
 * formatter adds and drops it there. Within a line it counts: {@code clamp(x, -limit)} without its comma subtracts. So do
 * parentheses, because {@code a * (b + c)} without them is another program: the lines of a pair a formatter put around a
 * wrapped element are work. A literal is read as {@link io.codiqo.api.diff.Spacing} reads it, without escapes, so a
 * hidden-source diff, which keeps quotes, punctuation and the equality of words, gives the same lines.
 *
 * <p>A line break that changes what a statement means, as one right after a JavaScript {@code return} does, reads as
 * layout too. A formatter never writes one.
 */
public final class ReflowedLines extends ImmutablePair<List<Integer>, List<Integer>> {
    private static final long serialVersionUID = 1L;

    /**
     * The most pairs of tokens to compare, as of two thousand on each side. Two versions with nothing in common take the
     * product of their lengths: a tenth of a second at this size, and three seconds for ten thousand on each side.
     */
    private static final long MAX_PAIRS = 2_000L * 2_000;
    private static final Set<String> SEPARATORS = Set.of(",", ";");
    /** separators, and every parenthesis, since a formatter puts some around a wrapped element or a lone parameter */
    private static final Set<String> PUNCTUATION = Set.of(",", ";", "(", ")");
    private static final String LITERAL = "\"[^\"]*\"?|'[^']*'?";
    private static final String OPERATOR = "[=!]==?|=>|[<>]=";
    private static final String WORD = "[\\w$[^\\p{ASCII}\\p{javaWhitespace}]]+";
    private static final String OTHER_CHARACTER = "\\P{javaWhitespace}";
    private static final Pattern WORDS = Pattern.compile(LITERAL + '|' + WORD);
    private static final CharMatcher QUOTES = CharMatcher.anyOf("\"'");
    private static final Pattern TOKEN = Pattern.compile(Joiner.on('|').join(LITERAL, OPERATOR, WORD, OTHER_CHARACTER));

    private ReflowedLines(List<Integer> deleted, List<Integer> added) {
        super(deleted, added);
    }
    public List<Integer> getDeleted() {
        return getLeft();
    }
    public List<Integer> getAdded() {
        return getRight();
    }
    /**
     * The tokens a copy of a change is recognised by, the same in most layouts. Punctuation a formatter adds or drops is
     * left out even where it has a meaning. A change that differs from another one in this punctuation alone is still its
     * copy, and with the punctuation a copy laid out in another way would be paid as work of its own.
     */
    public static List<String> tokensOf(List<String> lines) {
        return tokens(lines).stream().map(Token::getImage).filter(not(PUNCTUATION::contains)).toList();
    }
    public static ReflowedLines of(List<String> deletedLines, List<String> addedLines) {
        List<Token> deleted = tokens(deletedLines);
        List<Token> added = tokens(addedLines);
        RawText before = oneToALine(deleted);
        RawText after = oneToALine(added);
        if (isTooLong(before, after)) {
            return new ReflowedLines(List.of(), List.of());
        }

        Set<Integer> changedDeleted = Sets.newHashSet();
        Set<Integer> changedAdded = Sets.newHashSet();
        for (Edit edit : MyersDiff.INSTANCE.diff(RawTextComparator.DEFAULT, before, after)) {
            Run removed = new Run(deleted, edit.getBeginA(), edit.getEndA());
            Run inserted = new Run(added, edit.getBeginB(), edit.getEndB());
            changedDeleted.addAll(removed.changedLines(inserted));
            changedAdded.addAll(inserted.changedLines(removed));
        }
        return new ReflowedLines(unchanged(deletedLines, changedDeleted), unchanged(addedLines, changedAdded));
    }
    /** whether a block is left uncompared, so that {@link #of} reports none of its lines as a new layout */
    public static boolean isTooLong(List<String> deletedLines, List<String> addedLines) {
        return isTooLong(oneToALine(tokens(deletedLines)), oneToALine(tokens(addedLines)));
    }
    /**
     * How many words of any script a line holds; a closing bracket holds none. A literal that is not blank counts as one,
     * whatever it says: a commit that hides its source turns one without an ASCII word, such as '!', into a single
     * unreadable run, and must score as the plain commit does.
     */
    public static long words(String line) {
        return WORDS.matcher(line).results().map(MatchResult::group).map(QUOTES::removeFrom).filter(StringUtils::isNotBlank).count();
    }
    /** what both versions start and end with takes no time, so a long block in which one word changed is compared */
    private static boolean isTooLong(RawText before, RawText after) {
        Edit differing = RawTextComparator.DEFAULT.reduceCommonStartEnd(before, after, new Edit(0, before.size(), 0, after.size()));
        return (long) differing.getLengthA() * differing.getLengthB() > MAX_PAIRS;
    }
    /** the tokens as git compares two files, one to a line */
    private static RawText oneToALine(List<Token> tokens) {
        return new RawText(tokens.stream().map(token -> token.getImage() + StringUtils.LF).collect(Collectors.joining()).getBytes(StandardCharsets.UTF_8));
    }
    private static List<Integer> unchanged(List<String> lines, Set<Integer> changed) {
        return IntStream.range(0, lines.size()).boxed().filter(not(changed::contains)).toList();
    }
    private static List<Token> tokens(List<String> lines) {
        List<Token> toReturn = Lists.newArrayList();
        for (int line = 0; line < lines.size(); line++) {
            String text = lines.get(line).trim();
            for (MatchResult found : TOKEN.matcher(text).results().toList()) {
                toReturn.add(new Token(sameQuotes(found.group()), line, found.end() == text.length()));
            }
        }
        return toReturn;
    }
    private static String sameQuotes(String image) {
        return StringUtils.startsWithAny(image, "'", "\"") ? "\"" + StringUtils.strip(image, image.substring(0, 1)) : image;
    }

    /**
     * What one version has where the two differ, by line: the tokens the other lacks there, if it has any, and the tokens
     * right before and right after them, which both have.
     */
    private static final class Run extends ImmutableTriple<SortedSet<Integer>, Integer, Integer> {
        private static final long serialVersionUID = 1L;
        /** two values no line has, and not one: a version with no token on either side must not read as a single line */
        private static final int NOTHING_BEFORE = -1;
        private static final int NOTHING_AFTER = Integer.MAX_VALUE;

        private Run(List<Token> tokens, int from, int to) {
            super(
                    tokens.subList(from, to).stream().filter(not(Token::isTrailingSeparator)).map(Token::getLine).collect(Collectors.toCollection(TreeSet::new)),
                    from > 0 ? tokens.get(from - 1).getLine() : NOTHING_BEFORE,
                    to < tokens.size() ? tokens.get(to).getLine() : NOTHING_AFTER);
        }
        private SortedSet<Integer> getLines() {
            return getLeft();
        }
        private int getLineBefore() {
            return getMiddle();
        }
        private int getLineAfter() {
            return getRight();
        }
        /**
         * The lines of this version that changed. Where only the other version has tokens, that is the line they were
         * removed from or inserted into: without it, open(a, b) cut down to open(a) would read as an added line with
         * nothing new in it. Whole lines that came or went between two others change neither.
         *
         * <p>Where both have tokens, the lines of its own are all: a call that is wrapped because its argument changed
         * keeps its first line as it was. A line cut short right above a changed line looks the same, so there only the
         * version in which it was longer shows the cut.
         */
        private Set<Integer> changedLines(Run other) {
            if (BooleanUtils.and(new boolean[] { getLines().isEmpty(), CollectionUtils.isNotEmpty(other.getLines()) })) {
                boolean insideLine = getLineBefore() == getLineAfter();
                boolean endOfLine = other.getLineBefore() == other.getLines().first();
                boolean startOfLine = other.getLineAfter() == other.getLines().last();
                if (BooleanUtils.or(new boolean[] { insideLine, endOfLine })) {
                    return Set.of(getLineBefore());
                }
                if (startOfLine) {
                    return Set.of(getLineAfter());
                }
            }
            return getLines();
        }
    }

    private static final class Token extends ImmutableTriple<String, Integer, Boolean> {
        private static final long serialVersionUID = 1L;

        private Token(String image, int line, boolean last) {
            super(image, line, last);
        }
        private String getImage() {
            return getLeft();
        }
        private int getLine() {
            return getMiddle();
        }
        private boolean isTrailingSeparator() {
            return BooleanUtils.and(new boolean[] { getRight(), SEPARATORS.contains(getImage()) });
        }
    }
}
