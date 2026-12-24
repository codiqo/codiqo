package io.codiqo.core.java;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ClassUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.collect.Range;

/**
 * Where the text of a library's class declares its types and members when the class was written in another JVM language
 * than Java, which jdt.ls has no parser for. The text is the library's Scala, Kotlin or Groovy file, or the class
 * decompiled to Java: jdt.ls gives either, depending on whether the source jar has arrived.
 *
 * <p>
 * It is read by the keywords those languages declare with and by indentation: a type's body is the lines after its
 * header that are deeper than it, and its members are the declarations no other line of the body encloses, which
 * leaves out the values a method declares. Comments and literals are blanked first, since a licence header or a Scaladoc can say "class X".
 */
public class WrittenDeclarations {
    private static final Pattern COMMENTS_AND_LITERALS = Pattern.compile(
            "/\\*(?s:.*?)\\*/|//[^\\n]*+|\"\"\"(?s:.*?)\"\"\"|\"[^\"\\\\\\n]*+(?:\\\\.[^\"\\\\\\n]*+)*+\"|'(?:\\\\.|[^'\\\\\\n])'");
    private static final Pattern NOT_A_LINE_BREAK = Pattern.compile("[^\\n]");
    private static final String TYPE = "\\b(?:class|object|trait|interface|enum|record)\\s+`?";
    /** a line that goes on with a type's header or opens its body */
    private static final Pattern HEADER = Pattern.compile("^\\s*(?:[{:(]|(?:extends|with|derives|where|implements|permits)\\b)");
    /** closes a block and opens no other, as {@code } else {} does */
    private static final Pattern BLOCK_END = Pattern.compile("^\\s*}[^{]*$");
    private static final CharMatcher OPENING = CharMatcher.anyOf("([");
    private static final CharMatcher CLOSING = CharMatcher.anyOf(")]");
    /** a function or a value, after its type parameters and, in Kotlin, the type it extends: {@code fun <T> List<T>.second()} */
    private static final String MEMBER = "\\b(?:def|fun|val|var)\\s+(?:<[^\\n(){}=]*?>\\s*)?(?:[\\w.<>?, ]*\\.)?`?";
    /** in decompiled Java a member has no keyword: its modifiers and type come before the name */
    private static final String JAVA_MEMBER = "^\\s*(?:[\\w@$<][\\w@$.<>\\[\\],?&]*\\s+)+";
    private static final Pattern JAVA_PACKAGE = Pattern.compile("^package [\\w.]+;");
    private static final String NAME_END = "(?![\\w$])";

    private final List<String> lines;
    private final boolean java;

    public WrittenDeclarations(List<String> text) {
        String code = COMMENTS_AND_LITERALS.matcher(Joiner.on(StringUtils.LF).join(text))
                .replaceAll(blanked -> NOT_A_LINE_BREAK.matcher(blanked.group()).replaceAll(StringUtils.SPACE));
        lines = code.lines().toList();
        java = lines.stream().anyMatch(JAVA_PACKAGE.asPredicate());
    }
    /**
     * The lines, counted from 0, that declare the type of that binary name without its package, {@code Book$Page}: a
     * Scala class and its companion object are both given. Empty for a type the text does not write, as the class a
     * Kotlin compiler makes for a file's functions.
     */
    public List<Integer> linesOf(String type) {
        return bodies(type).stream().map(Range::lowerEndpoint).toList();
    }
    /**
     * The lines, counted from 0, that declare the type's members of that name, every overload of a function; the type's
     * own when it declares none, as for a parameter of its constructor. A type the text does not write has the file's own
     * functions as members.
     */
    public List<Integer> linesOf(String type, String member) {
        Pattern declaration = member(Pattern.quote(member));
        List<Range<Integer>> bodies = bodies(type);
        if (bodies.isEmpty()) {
            return declaring(declaration, Range.closedOpen(0, lines.size())).filter(line -> indentation(line) == 0).boxed().toList();
        }

        List<Integer> toReturn = Lists.newArrayList();
        for (Range<Integer> body : bodies) {
            int start = afterHeader(body.lowerEndpoint());
            declaring(declaration, Range.closedOpen(start, body.upperEndpoint())).filter(line -> isDirectlyIn(start, line)).forEach(toReturn::add);
        }
        if (toReturn.isEmpty()) {
            return linesOf(type);
        }
        return toReturn;
    }
    private Pattern member(String name) {
        if (java) {
            return Pattern.compile(JAVA_MEMBER + name + "\\s*[(;=]");
        }
        return Pattern.compile(MEMBER + name + NAME_END);
    }
    /**
     * Each declaration of the type with its body, looked for from the outermost type inwards. A nested type the text
     * does not name (Kotlin's {@code companion object}, an anonymous class) is found at the type around it.
     */
    private List<Range<Integer>> bodies(String type) {
        List<Range<Integer>> toReturn = List.of();
        for (String name : Splitter.on(ClassUtils.INNER_CLASS_SEPARATOR_CHAR).omitEmptyStrings().split(type)) {
            List<Range<Integer>> around = toReturn;
            if (around.isEmpty()) {
                around = List.of(Range.closedOpen(0, lines.size()));
            }

            Pattern declaration = Pattern.compile(TYPE + Pattern.quote(name) + NAME_END);
            List<Range<Integer>> found = around.stream().flatMap(body -> shallowest(declaration, body)).map(this::body).toList();
            if (CollectionUtils.isNotEmpty(found)) {
                toReturn = found;
            }
        }
        return toReturn;
    }
    private Stream<Integer> shallowest(Pattern declaration, Range<Integer> body) {
        int depth = declaring(declaration, body).map(this::indentation).min().orElse(0);
        return declaring(declaration, body).filter(line -> indentation(line) == depth).boxed();
    }
    /** the declaration's line, its header and the lines after it up to the first that is no deeper */
    private Range<Integer> body(int declared) {
        int end = afterHeader(declared);
        while (end < lines.size() && (StringUtils.isBlank(lines.get(end)) || indentation(end) > indentation(declared))) {
            end++;
        }
        return Range.closedOpen(declared, end);
    }
    private int afterHeader(int declared) {
        int toReturn = afterParentheses(declared);
        while (toReturn < lines.size() && HEADER.matcher(lines.get(toReturn)).find()) {
            toReturn = afterParentheses(toReturn);
        }
        return toReturn;
    }
    /**
     * Whether no line of the body from {@code start} on encloses the line. Going back from it, the first one less indented
     * does, unless it closes a block, and then only one less indented than that block can: a member less indented than
     * the others would otherwise hide all those after it.
     */
    private boolean isDirectlyIn(int start, int line) {
        int depth = indentation(line);
        for (int before = line - 1; before >= start; before--) {
            if (StringUtils.isNotBlank(lines.get(before)) && indentation(before) < depth) {
                if (BLOCK_END.matcher(lines.get(before)).find()) {
                    depth = indentation(before);
                } else {
                    return false;
                }
            }
        }
        return true;
    }
    /** the first line after the parentheses the declaration's line opens, whose parameters can be deeper than the body */
    private int afterParentheses(int declared) {
        int open = 0;
        int toReturn = declared;
        do {
            open += OPENING.countIn(lines.get(toReturn)) - CLOSING.countIn(lines.get(toReturn));
            toReturn++;
        } while (toReturn < lines.size() && open > 0);
        return toReturn;
    }
    private IntStream declaring(Pattern declaration, Range<Integer> body) {
        return in(body).filter(line -> declaration.matcher(lines.get(line)).find());
    }
    private int indentation(int line) {
        return StringUtils.indexOfAnyBut(lines.get(line), " \t");
    }
    private static IntStream in(Range<Integer> body) {
        return IntStream.range(body.lowerEndpoint(), body.upperEndpoint());
    }
}
