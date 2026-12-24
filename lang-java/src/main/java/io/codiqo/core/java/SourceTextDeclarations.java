package io.codiqo.core.java;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.ClassUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Queues;

import lombok.Value;

/**
 * Finds where a text declares a type or a member, for a library's class whose source is Scala, Kotlin or Groovy. jdt.ls
 * reads such a source with its Java parser and places the declarations wrongly (see codiqo-jdtls-extension's
 * NonJavaDeclarations). The text can also be the class decompiled to Java, which jdt.ls gives until it has the source.
 *
 * <p>
 * The compiler knows best: it records in the class file at which line a method's code starts, and the declaration is
 * looked for from there. The name alone can mislead, since Kotlin's {@code @JvmName} gives a function another name for
 * Java, under which the file can declare a different one. A type, a field and an abstract method have no such line, and
 * the line does not fit a decompiled text. Those are found by a search.
 *
 * <p>
 * The search is no parser. It blanks comments and literals, matches the brackets, and looks for the keywords that declare
 * something. A declaration belongs to the type whose braces directly enclose it. Scala can leave the braces out, so there
 * the indentation counts as well. What the search does not recognise it reports as not {@link Found#isExact exact}, with
 * the enclosing type.
 */
public class SourceTextDeclarations {
    public static final String KOTLIN = "kt";
    public static final String SCALA = "scala";
    public static final String GROOVY = "groovy";
    private static final String JAVA = "java";
    /** the first words of every text jdt.ls decompiles */
    private static final String DECOMPILED = "// Source code is decompiled from a .class file";
    private static final String TYPE = "\\b(?:class|object|trait|interface|enum|record)\\s+`?";
    /** Kotlin's compiler names a companion object that the source leaves unnamed */
    private static final String COMPANION = "Companion";
    private static final String UNNAMED_COMPANION = "\\bcompanion\\s+object\\b(?!\\s+\\w)";
    /** Scala's compiler gives this name to the class of a package object, which the source names after the package */
    private static final String PACKAGE_OBJECT = "package";
    private static final String NAMED_PACKAGE_OBJECT = "\\bpackage\\s+object\\b";
    private static final String FUNCTION = "\\b(?:def|fun)\\h+";
    private static final String VALUE = "\\b(?:val|var)\\h+";
    /** a function or a value, after its type parameters and, in Kotlin, the type it extends: {@code fun <T> List<T>.second()} */
    private static final String MEMBER_START = "(?:<[^\\n(){}=]*?>\\h*)?(?:[\\w.]+(?:<[^\\n(){}=]*?>)?\\??\\.)?`?";
    /** the name before a dot is the type a Kotlin function extends, not the function's */
    private static final String MEMBER_END = "`?(?![\\w$]|\\??\\.|<[^\\n(){}=]*>\\??\\.)";
    /** the name a Kotlin declaration has for Java; the one of a file is the name of a class */
    private static final Pattern JVM_NAME = Pattern.compile("(?<!file:)\\bJvmName\\(\\s*\"([^\"]+)\"");
    /** what such a name is given to: the function or property that follows, or the property before its own accessor */
    private static final Pattern NAMED = Pattern.compile(FUNCTION + "|" + VALUE + "|\\b(?<accessor>[gs]et)\\b\\h*\\(");
    private static final Pattern ANY_VALUE = Pattern.compile(VALUE);
    private static final Pattern ANY_FUNCTION = Pattern.compile(FUNCTION);
    private static final Pattern ANY_DECLARATION = Pattern.compile(FUNCTION + "|" + VALUE + "|" + TYPE + "\\w");
    /** how Kotlin names the accessors of a property for Java, except the getter of {@code isOpen}, which keeps that name */
    private static final Pattern ACCESSOR = Pattern.compile("[gs]et(\\p{Lu}\\w*)");
    /** a Java member, and a Groovy one with its type, has no keyword: its modifiers and its type come before the name */
    private static final String TYPED_MEMBER = "(?m)^\\h*(?:[\\w@$<?][\\w@$.<>\\[\\],?&]*\\h+)+";
    private static final String NAME_END = "(?![\\w$])";
    /** what goes on with a type's header on the next line, or opens the body there */
    private static final Pattern HEADER_GOES_ON = Pattern.compile(
            "\\s*(?:[{:(\\[]|(?:extends|with|derives|where|implements|permits)\\b)");
    /** Kotlin's first constructor, whose annotations can put it on lines of its own; after the parameters it is a member of the type around */
    private static final Pattern CONSTRUCTOR = Pattern.compile("\\s*(?:@[\\w.]+(?:\\([^)]*\\))?\\s+|(?:private|protected|internal|public)\\s+)*constructor\\b");
    /** after a brace that closes in the header, as an object the type delegates to does in Kotlin, the header goes on */
    private static final Pattern HEADER_AFTER_BRACE = Pattern.compile("\\h*(?:\\{|,|with\\b)");
    private static final String OPENING = "([{";
    private static final String CLOSING = ")]}";
    private static final int WHOLE_FILE = -1;

    private final String language;
    private final String code;
    private final List<String> lines;
    private final int[] lineStarts;
    /** for each offset, the bracket that directly encloses it, or {@link #WHOLE_FILE} */
    private final int[] enclosing;
    /** for each opening bracket, its closing one, or the text's end */
    private final int[] closing;
    /** for each closing bracket, its opening one */
    private final int[] opening;
    /** the offsets of the declarations by the name Kotlin's {@code @JvmName} gives them for Java */
    private final ListMultimap<String, Integer> renamed = ArrayListMultimap.create();

    public SourceTextDeclarations(String sourceFile, List<String> text) {
        String joined = Joiner.on(StringUtils.LF).join(text);
        language = joined.startsWith(DECOMPILED) ? JAVA : FilenameUtils.getExtension(sourceFile);
        code = new CommentsAndLiterals(joined, language).blanked();
        lines = Splitter.on(StringUtils.LF).splitToList(code);
        lineStarts = IntStream.concat(IntStream.of(0), IntStream.range(0, code.length()).filter(at -> code.charAt(at) == CharUtils.LF).map(at -> at + 1)).toArray();
        enclosing = new int[code.length() + 1];
        closing = new int[code.length() + 1];
        opening = new int[code.length() + 1];
        matchBrackets();
        JVM_NAME.matcher(joined).results()
                .filter(match -> code.startsWith("JvmName", match.start()))
                .forEach(match -> named(match.end()).ifPresent(at -> renamed.put(match.group(1), at)));
    }
    /**
     * Finds the type of that binary name without its package, {@code Book$Page}. A Scala class and its companion object
     * are both given. Nothing is found for a class the text does not write, such as the one Kotlin makes for a file's
     * functions.
     */
    public Found find(String type) {
        Types types = types(type);
        return new Found(types.getBodies().stream().map(body -> lineAt(body.getDeclared())).distinct().toList(), types.isExact());
    }
    /**
     * Finds the type's member of that name. A method whose code the compiler placed at {@code codeLine} is found by that
     * line. Any other member is searched for by its name, and then every overload of a function is given. When the type's
     * body declares none, the type itself is given as an inexact place. When the text does not write the type, the
     * functions of the file are searched.
     */
    public Found find(String type, String member, Optional<Integer> codeLine) {
        return codeLine.filter(line -> BooleanUtils.negate(JAVA.equals(language)))
                .filter(line -> line < lines.size())
                .flatMap(line -> declaredAround(member, line))
                .map(line -> new Found(List.of(line), true))
                .orElseGet(() -> search(type, member));
    }
    /**
     * The line that declares the method whose code starts at the line: a declaration of the name that encloses the code.
     * Without one the line says nothing. Compilers place what they generate or inherit at the class, and a multiplatform
     * library can hold two files of the same name, whose lines differ.
     *
     * <p>
     * A declaration encloses the code when none that is indented as little or less stands between them, a type's included:
     * the {@code toString} generated for a class would otherwise be found in the class above. A function goes before a
     * value, and a value before a deeper one, since the deeper one can be local to it.
     */
    private Optional<Integer> declaredAround(String member, int codeLine) {
        return memberOffsets(member).stream().map(this::lineAt)
                .filter(line -> line <= codeLine)
                .filter(line -> IntStream.rangeClosed(line + 1, codeLine)
                        .filter(between -> ANY_DECLARATION.matcher(lines.get(between)).find())
                        .allMatch(between -> indentation(between) > indentation(line)))
                .max(Comparator.<Integer>comparingInt(line -> ANY_FUNCTION.matcher(lines.get(line)).find() ? 1 : -indentation(line)).thenComparing(Comparator.naturalOrder()));
    }
    /** the offset of the declaration that an annotation ending at the offset belongs to */
    private Optional<Integer> named(int annotationEnd) {
        Matcher next = NAMED.matcher(code);
        if (next.find(annotationEnd)) {
            if (Objects.isNull(next.group("accessor"))) {
                return Optional.of(next.start());
            }
            return ANY_VALUE.matcher(code).region(0, annotationEnd).results().map(MatchResult::start).reduce((first, second) -> second);
        }
        return Optional.empty();
    }
    private Found search(String type, String member) {
        Types types = types(type);
        List<Body> searched = types.getBodies();
        if (searched.isEmpty()) {
            searched = List.of(new Body(0, 0, code.length(), WHOLE_FILE));
        }

        List<Integer> found = Lists.newArrayList();
        if (types.isExact()) {
            for (Body body : searched) {
                memberOffsets(member).stream().filter(at -> isDirectlyIn(body, at)).map(this::lineAt).forEach(found::add);
            }
        }
        if (CollectionUtils.isNotEmpty(found)) {
            return new Found(found.stream().distinct().toList(), true);
        }
        return new Found(find(type).getLines(), false);
    }
    private List<Integer> memberOffsets(String name) {
        List<Integer> toReturn = Lists.newArrayList(renamed.get(name));
        if (BooleanUtils.negate(JAVA.equals(language))) {
            toReturn.addAll(offsets(Pattern.compile("(?:" + FUNCTION + "|" + VALUE + ")" + MEMBER_START + "(?<name>" + Pattern.quote(name) + ")" + MEMBER_END)));
            Matcher accessor = ACCESSOR.matcher(name);
            if (KOTLIN.equals(language) && accessor.matches()) {
                String property = accessor.group(1);
                String names = Stream.of(StringUtils.uncapitalize(property), property, "is" + property).map(Pattern::quote).collect(Collectors.joining("|"));
                toReturn.addAll(offsets(Pattern.compile(VALUE + MEMBER_START + "(?<name>" + names + ")" + MEMBER_END)));
            }
        }
        if (JAVA.equals(language) || GROOVY.equals(language)) {
            toReturn.addAll(offsets(Pattern.compile(TYPED_MEMBER + "(?<name>" + Pattern.quote(name) + ")\\s*[(;=]")));
        }
        return toReturn;
    }
    /** goes from the outermost type inwards, and stops at the last one the text writes, which is not exact unless there is none */
    private Types types(String type) {
        List<Body> around = List.of(new Body(0, 0, code.length(), WHOLE_FILE));
        List<Body> toReturn = List.of();
        for (String name : Splitter.on(ClassUtils.INNER_CLASS_SEPARATOR_CHAR).omitEmptyStrings().split(type)) {
            List<Body> found = around.stream().flatMap(body -> outermost(name, body).stream()).toList();
            if (found.isEmpty()) {
                return new Types(toReturn, toReturn.isEmpty());
            }
            toReturn = found;
            around = found;
        }
        return new Types(toReturn, true);
    }
    /** the types of that name in the body that lie least deep in it: Scala can wrap a file's types in {@code package x { }} */
    private List<Body> outermost(String name, Body around) {
        String declaration = TYPE + "(?<name>" + Pattern.quote(name) + ")" + NAME_END;
        if (COMPANION.equals(name)) {
            declaration += "|" + UNNAMED_COMPANION;
        } else if (PACKAGE_OBJECT.equals(name)) {
            declaration += "|" + NAMED_PACKAGE_OBJECT;
        }

        Comparator<Integer> byDepth = Comparator.<Integer> comparingInt(this::bracketDepth).thenComparingInt(at -> indentation(lineAt(at)));
        List<Integer> inside = offsets(Pattern.compile(declaration)).stream().filter(at -> around.getStart() <= at && at < around.getEnd()).sorted(byDepth).toList();
        return inside.stream().filter(at -> byDepth.compare(at, inside.getFirst()) == 0).map(this::bodyOf).toList();
    }
    /** where the pattern's name lies, or its whole match when it has none */
    private List<Integer> offsets(Pattern pattern) {
        List<Integer> toReturn = Lists.newArrayList();
        Matcher matcher = pattern.matcher(code);
        while (matcher.find()) {
            toReturn.add(Math.max(matcher.start(), matcher.start("name")));
        }
        return toReturn;
    }
    /** reads over the header, whose parameters and supertypes can take several lines, to the brace that opens the body */
    private Body bodyOf(int declared) {
        int at = declared;
        boolean hasParameters = false;
        while (at < code.length()) {
            char next = code.charAt(at);
            if (next == '{' && BooleanUtils.negate(startsAt(HEADER_AFTER_BRACE, closing[at] + 1))) {
                return new Body(declared, at + 1, closing[at], at);
            }
            if (next == '}' || next == ';' || next == CharUtils.LF && BooleanUtils.negate(headerGoesOn(at, hasParameters))) {
                break;
            }
            hasParameters |= next == '(';
            at = OPENING.indexOf(next) >= 0 ? closing[at] + 1 : at + 1;
        }
        return new Body(declared, Math.min(at, code.length()), indentedEnd(declared, at), enclosing[declared]);
    }
    private boolean startsAt(Pattern pattern, int offset) {
        return offset < code.length() && pattern.matcher(code).region(offset, code.length()).lookingAt();
    }
    private boolean headerGoesOn(int lineEnd, boolean hasParameters) {
        String written = StringUtils.stripEnd(code.substring(lineStarts[lineAt(lineEnd)], lineEnd), null);
        if (written.endsWith(",") || written.endsWith(":") && BooleanUtils.negate(SCALA.equals(language))) {
            return true;
        }
        return startsAt(HEADER_GOES_ON, lineEnd) || BooleanUtils.negate(hasParameters) && startsAt(CONSTRUCTOR, lineEnd);
    }
    /** a body without braces is Scala's: the lines below the header that are deeper than the declaration's */
    private int indentedEnd(int declared, int headerEnd) {
        if (SCALA.equals(language) && headerEnd < code.length() && code.charAt(headerEnd) == CharUtils.LF) {
            int line = lineAt(headerEnd) + 1;
            while (line < lines.size() && (StringUtils.isBlank(lines.get(line)) || indentation(line) > indentation(lineAt(declared)))) {
                line++;
            }
            return line < lines.size() ? lineStarts[line] : code.length();
        }
        return headerEnd;
    }
    private boolean isDirectlyIn(Body body, int at) {
        if (body.getStart() <= at && at < body.getEnd() && enclosing[at] == body.getBrace()) {
            return BooleanUtils.negate(SCALA.equals(language) && isInAnIndentedBlock(body, at));
        }
        return false;
    }
    /**
     * Whether a line of the same body, and in no deeper bracket, encloses the offset by indentation alone. Going back, the
     * first line that is less indented does. A line that starts with a closing bracket ends a block or a list of
     * parameters, so the lines up to where that began are passed over: whatever began there is complete. Only after
     * {@code ): Int =} is it not, and the lines below are its body.
     */
    private boolean isInAnIndentedBlock(Body body, int at) {
        int limit = indentation(lineAt(at));
        int line = lineAt(at) - 1;
        while (line > lineAt(body.getStart())) {
            int first = lineStarts[line] + Math.max(0, indentation(line));
            if (StringUtils.isNotBlank(lines.get(line)) && enclosing[first] == body.getBrace()) {
                boolean closes = CLOSING.indexOf(code.charAt(first)) >= 0;
                boolean goesOnBelow = BooleanUtils.negate(closes) || StringUtils.stripEnd(lines.get(line), null).endsWith("=");
                if (goesOnBelow && indentation(line) < limit) {
                    return true;
                }
                if (closes) {
                    line = began(line);
                }
            }
            line--;
        }
        return false;
    }
    /** the line where the block, or the header of several lines, began that this line ends */
    private int began(int line) {
        int toReturn = line;
        int first = lineStarts[toReturn] + indentation(toReturn);
        while (CLOSING.indexOf(code.charAt(first)) >= 0 && opening[first] < lineStarts[toReturn]) {
            toReturn = lineAt(opening[first]);
            first = lineStarts[toReturn] + indentation(toReturn);
        }
        return toReturn;
    }
    /** a closing bracket without its opening one is passed over, and an opening one that is never closed ends with the text */
    private void matchBrackets() {
        Arrays.fill(closing, code.length());
        Deque<Integer> open = Queues.newArrayDeque();
        for (int at = 0; at < code.length(); at++) {
            int kind = CLOSING.indexOf(code.charAt(at));
            if (kind >= 0) {
                char kindOpened = OPENING.charAt(kind);
                if (open.stream().anyMatch(bracket -> code.charAt(bracket) == kindOpened)) {
                    while (code.charAt(open.peek()) != kindOpened) {
                        closing[open.pop()] = at;
                    }
                    opening[at] = open.peek();
                    closing[open.pop()] = at;
                }
            }

            enclosing[at] = open.isEmpty() ? WHOLE_FILE : open.peek();
            if (OPENING.indexOf(code.charAt(at)) >= 0) {
                open.push(at);
            }
        }
        enclosing[code.length()] = WHOLE_FILE;
    }
    private int bracketDepth(int at) {
        int toReturn = 0;
        for (int bracket = enclosing[at]; bracket != WHOLE_FILE; bracket = enclosing[bracket]) {
            toReturn++;
        }
        return toReturn;
    }
    private int lineAt(int offset) {
        int found = Arrays.binarySearch(lineStarts, offset);
        return found >= 0 ? found : -found - 2;
    }
    private int indentation(int line) {
        return StringUtils.indexOfAnyBut(lines.get(line), " \t");
    }

    /** The lines of what was asked for, counted from 0. When the text does not show it, the lines are those of the type around it. */
    public static final class Found extends ImmutablePair<List<Integer>, Boolean> {
        public Found(List<Integer> lines, boolean exact) {
            super(lines, exact);
        }
        public List<Integer> getLines() {
            return getLeft();
        }
        public boolean isExact() {
            return getRight();
        }
    }

    private static final class Types extends ImmutablePair<List<Body>, Boolean> {
        private Types(List<Body> bodies, boolean exact) {
            super(bodies, exact);
        }
        private List<Body> getBodies() {
            return getLeft();
        }
        private boolean isExact() {
            return getRight();
        }
    }

    /** A type's body by its offsets, with the offset of its name and of the bracket that directly encloses its members. */
    @Value
    private static class Body {
        int declared;
        int start;
        int end;
        int brace;
    }
}
