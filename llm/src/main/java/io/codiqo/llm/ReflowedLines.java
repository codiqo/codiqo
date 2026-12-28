package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.util.BitSet;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.collect.Lists;
import com.google.common.collect.Queues;

import lombok.Value;

/**
 * The lines of one change block a formatter could have written: by index, the deleted and the added lines whose tokens
 * the other side has too, in the same order and with nothing changed between them. Splitting
 * {@code <Tile size={4} onClick={open} />} over four lines to give it one more attribute leaves only the new attribute's
 * line, and the line that was split, as work.
 *
 * <p>A token is a run of word characters, a quoted literal, a comparison or arrow, or one other character, and both kinds of quote read alike.
 * Literals are read as {@link io.codiqo.api.diff.Spacing} reads them, without escapes, so a hidden-source diff, which
 * keeps quotes, punctuation and the equality of words, gives the same lines. A formatter also adds and drops punctuation:
 * a comma or a semicolon that ends a line, and the parentheses around an expression it wrapped. Such a parenthesis is set
 * aside only where it groups nothing, after a return, an arrow, an assignment or an opening bracket or before a tag, since
 * {@code a * (b + c)} without them is another program.
 *
 * <p>A line break that changes what a statement means, as one right after a JavaScript {@code return} does, reads as
 * layout too. A formatter never writes one.
 */
public final class ReflowedLines extends ImmutablePair<List<Integer>, List<Integer>> {
    private static final long serialVersionUID = 1L;

    /** the most cells of the table two versions are compared in, an int array of about sixteen megabytes held for one block */
    private static final long MAX_CELLS = 4_000_000L;
    private static final Set<String> TRAILING = Set.of(",", ";");
    private static final Set<String> GROUPS_NOTHING_AFTER = Set.of("return", "=>", "=", "(", "?", ":", ",", "[", "{");
    /** the operators read as one token, so an arrow or an assignment is never taken for the end of a comparison */
    private static final List<String> OPERATORS = List.of("===", "!==", "=>", "==", "!=", "<=", ">=");
    private static final String OPENING = "(";
    private static final String CLOSING = ")";
    private static final String TAG = "<";
    private static final String QUOTE = "\"";

    private ReflowedLines(List<Integer> deleted, List<Integer> added) {
        super(deleted, added);
    }
    public List<Integer> getDeleted() {
        return getLeft();
    }
    public List<Integer> getAdded() {
        return getRight();
    }
    /** the tokens of the lines but for a formatter's punctuation, equal for two versions that differ only in layout */
    public static List<String> tokensOf(List<String> lines) {
        return tokens(lines).stream().filter(not(Token::isLayout)).map(Token::getImage).toList();
    }
    /** nothing was reflowed where one side has no line: a line of only a closing parenthesis is part of the new code */
    public static ReflowedLines of(List<String> deletedLines, List<String> addedLines) {
        if (BooleanUtils.or(new boolean[] { deletedLines.isEmpty(), addedLines.isEmpty() })) {
            return new ReflowedLines(List.of(), List.of());
        }

        List<Token> deleted = tokens(deletedLines);
        List<Token> added = tokens(addedLines);
        BitSet deletedKept = new BitSet();
        BitSet addedKept = new BitSet();
        if (align(deleted, added, deletedKept, addedKept)) {
            BitSet changedDeleted = new BitSet();
            BitSet changedAdded = new BitSet();
            markChanged(deleted, deletedKept, added, addedKept, changedDeleted, changedAdded);
            return new ReflowedLines(unchanged(deletedLines.size(), changedDeleted), unchanged(addedLines.size(), changedAdded));
        }
        return new ReflowedLines(List.of(), List.of());
    }
    /**
     * Walks both sides from one shared token to the next. The tokens between two shared ones, but for a formatter's
     * punctuation, change their own lines, and also the other side's line they were cut out of or put into: without
     * that, {@code open(a, b)} turned into {@code open(a)} would read as an added line with nothing new.
     */
    private static void markChanged(List<Token> deleted, BitSet deletedKept, List<Token> added, BitSet addedKept, BitSet changedDeleted, BitSet changedAdded) {
        int d = 0;
        int a = 0;
        while (BooleanUtils.or(new boolean[] { d < deleted.size(), a < added.size() })) {
            int nextD = Math.min(deletedKept.nextSetBit(d) < 0 ? deleted.size() : deletedKept.nextSetBit(d), deleted.size());
            int nextA = Math.min(addedKept.nextSetBit(a) < 0 ? added.size() : addedKept.nextSetBit(a), added.size());
            boolean deletedChanged = markRun(deleted, d, nextD, changedDeleted);
            boolean addedChanged = markRun(added, a, nextA, changedAdded);
            if (BooleanUtils.and(new boolean[] { deletedChanged, BooleanUtils.or(new boolean[] { splitsLine(deleted, d, nextD), splitsLine(added, a, a) }) })) {
                markHost(added, a, changedAdded);
            }
            if (BooleanUtils.and(new boolean[] { addedChanged, BooleanUtils.or(new boolean[] { splitsLine(added, a, nextA), splitsLine(deleted, d, d) }) })) {
                markHost(deleted, d, changedDeleted);
            }
            d = nextD + 1;
            a = nextA + 1;
        }
    }
    private static boolean markRun(List<Token> tokens, int from, int to, BitSet changed) {
        boolean toReturn = false;
        for (Token token : tokens.subList(from, to)) {
            if (BooleanUtils.negate(token.isLayout())) {
                changed.set(token.getLine());
                toReturn = true;
            }
        }
        return toReturn;
    }
    /** whether the run, or the place it would stand at when it is empty, shares a line with the token before or after it */
    private static boolean splitsLine(List<Token> tokens, int from, int to) {
        if (from == to) {
            return from > 0 && from < tokens.size() && tokens.get(from - 1).getLine() == tokens.get(from).getLine();
        }
        return from > 0 && tokens.get(from - 1).getLine() == tokens.get(from).getLine()
                || to < tokens.size() && tokens.get(to - 1).getLine() == tokens.get(to).getLine();
    }
    private static void markHost(List<Token> tokens, int at, BitSet changed) {
        if (at > 0) {
            changed.set(tokens.get(at - 1).getLine());
        } else if (tokens.size() > 0) {
            changed.set(tokens.get(0).getLine());
        }
    }
    private static List<Integer> unchanged(int lines, BitSet changed) {
        IntPredicate marked = changed::get;
        return IntStream.range(0, lines).filter(marked.negate()).boxed().toList();
    }
    /** Marks the longest run of tokens both sides share, in order; false when they are too many to compare. */
    private static boolean align(List<Token> deleted, List<Token> added, BitSet deletedKept, BitSet addedKept) {
        int start = 0;
        while (start < Math.min(deleted.size(), added.size()) && deleted.get(start).reads(added.get(start))) {
            deletedKept.set(start);
            addedKept.set(start++);
        }
        int deletedEnd = deleted.size();
        int addedEnd = added.size();
        while (Math.min(deletedEnd, addedEnd) > start && deleted.get(deletedEnd - 1).reads(added.get(addedEnd - 1))) {
            deletedKept.set(--deletedEnd);
            addedKept.set(--addedEnd);
        }

        int height = deletedEnd - start;
        int width = addedEnd - start + 1;
        if ((height + 1L) * width > MAX_CELLS) {
            return false;
        }

        int[] common = new int[(height + 1) * width];
        for (int i = height - 1; i >= 0; i--) {
            for (int j = width - 2; j >= 0; j--) {
                common[i * width + j] = deleted.get(start + i).reads(added.get(start + j)) ? common[(i + 1) * width + j + 1] + 1
                        : Math.max(common[(i + 1) * width + j], common[i * width + j + 1]);
            }
        }

        int i = 0;
        int j = 0;
        while (BooleanUtils.and(new boolean[] { i < height, j < width - 1 })) {
            if (deleted.get(start + i).reads(added.get(start + j))) {
                deletedKept.set(start + i++);
                addedKept.set(start + j++);
            } else if (common[(i + 1) * width + j] >= common[i * width + j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        return true;
    }
    private static List<Token> tokens(List<String> lines) {
        List<Token> read = Lists.newArrayList();
        for (int line = 0; line < lines.size(); line++) {
            String text = lines.get(line).trim();
            int at = 0;
            while (at < text.length()) {
                int end = end(text, at);
                char first = text.charAt(at);
                if (BooleanUtils.negate(Character.isWhitespace(first))) {
                    String image = isQuote(first) ? QUOTE + StringUtils.strip(text.substring(at, end), String.valueOf(first)) : text.substring(at, end);
                    read.add(new Token(image, line, at == 0, end == text.length(), false));
                }
                at = end;
            }
        }
        return markLayout(read);
    }
    private static List<Token> markLayout(List<Token> read) {
        List<Token> toReturn = Lists.newArrayListWithCapacity(read.size());
        Deque<Boolean> opened = Queues.newArrayDeque();
        for (int i = 0; i < read.size(); i++) {
            Token token = read.get(i);
            boolean layout = BooleanUtils.and(new boolean[] { token.isLast(), TRAILING.contains(token.getImage()) });
            if (OPENING.equals(token.getImage())) {
                boolean beforeTag = i + 1 < read.size() && TAG.equals(read.get(i + 1).getImage());
                boolean groupsNothing = i > 0 && GROUPS_NOTHING_AFTER.contains(read.get(i - 1).getImage());
                layout = BooleanUtils.and(new boolean[] { token.isLast(), BooleanUtils.or(new boolean[] { beforeTag, groupsNothing }) });
                opened.push(layout);
            } else if (CLOSING.equals(token.getImage())) {
                /** one opened outside this block closes an expression whose own lines did not change */
                layout = BooleanUtils.and(new boolean[] { token.isFirst(), opened.isEmpty() || opened.peek() });
                opened.poll();
            }
            toReturn.add(new Token(token.getImage(), token.getLine(), token.isFirst(), token.isLast(), layout));
        }
        return toReturn;
    }
    private static int end(String text, int from) {
        char first = text.charAt(from);
        int toReturn = from + 1;
        if (isQuote(first)) {
            int closing = text.indexOf(first, from + 1);
            return closing < 0 ? text.length() : closing + 1;
        }
        for (String operator : OPERATORS) {
            if (text.startsWith(operator, from)) {
                return from + operator.length();
            }
        }
        while (isWord(first) && toReturn < text.length() && isWord(text.charAt(toReturn))) {
            toReturn++;
        }
        return toReturn;
    }
    private static boolean isQuote(char c) {
        return BooleanUtils.or(new boolean[] { c == '"', c == '\'' });
    }
    private static boolean isWord(char c) {
        return BooleanUtils.or(new boolean[] {
                CharUtils.isAsciiAlphanumeric(c), c == '_', c == '$',
                BooleanUtils.and(new boolean[] { BooleanUtils.negate(CharUtils.isAscii(c)), BooleanUtils.negate(Character.isWhitespace(c)) }) });
    }

    @Value
    private static class Token {
        String image;
        int line;
        boolean first;
        boolean last;
        /** whether a formatter adds or drops this token as it wraps, so it is no change on its own */
        boolean layout;

        private boolean reads(Token other) {
            return image.equals(other.image);
        }
    }
}
