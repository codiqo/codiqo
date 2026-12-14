package io.codiqo.core.java;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.Lsp4jQuery;
import lombok.RequiredArgsConstructor;

/**
 * {@link CodeNavigation} answered by the Eclipse JDT language server the analysis imported the work tree into. Its call
 * hierarchy, implementation and definition queries resolve a name through the compiler's bindings, so an overload, a
 * call through an interface or a superclass and a method reference are told apart, and a library type resolves to the
 * jar the build resolved. Callers come from the workspace's own production sources, the scope the analysis counts its
 * callers in ({@code java.search.scope} main and codiqo-jdtls-extension's sources-only caller search).
 */
@RequiredArgsConstructor
public class JdtCodeNavigation implements CodeNavigation {
    /** where jdt.ls names a class it read from a jar: {@code jdt://contents/<jar>/<package>/<Class>.class?=<project>} */
    private static final String LIBRARY_PREFIX = "jdt://contents/";
    private static final String FILE_URI_PREFIX = "file:";
    private static final int DEFINITION_LINES_BEFORE = 3;
    /** enough for a method of ordinary length to show whole, and a type's header with its first members */
    private static final int DEFINITION_LINES_AFTER = 40;
    private static final int MAX_LINE_LENGTH = 240;
    /** what an agent writes in front of a member's name ({@code Type.member}, {@code Type#member}) or after it ({@code member(int)}) */
    private static final CharMatcher QUALIFIER_END = CharMatcher.anyOf(".#:");
    private static final CharMatcher ARGUMENTS_START = CharMatcher.anyOf("(<");
    private static final String WORD_START = "(?<![\\p{javaJavaIdentifierPart}])";
    private static final String WORD_END = "(?![\\p{javaJavaIdentifierPart}])";
    /** a type's declaration, its name qualified in a class file's disassembly ({@code public class org.example.Foo}) */
    private static final String TYPE_DECLARATION = "(?:^|\\s)(?:class|interface|enum|record)\\s+(?:[\\p{javaJavaIdentifierPart}]+\\.)*%s" + WORD_END;
    /** a member's name after whitespace, followed by what follows a method's or a field's name where it is declared */
    private static final String MEMBER_DECLARATION = "\\s%s\\s*[(=;,]";
    /** what a declaration's modifiers and type never hold, and a call or an assignment in front of the name does */
    private static final CharMatcher NO_DECLARATION_HEAD = CharMatcher.anyOf("=({};");
    private static final Set<String> STATEMENT_KEYWORDS = Set.of("return", "new", "throw", "yield", "case", "else", "assert");
    /** how a line inside a comment that began on an earlier line, a Javadoc line among them, starts */
    private static final String COMMENT_LINE_START = "*";

    private final Lsp4jQuery jdt;
    /** the work tree as jdt.ls was initialized with it, so the URIs sent name files the way its workspace does */
    private final Path workTree;
    private final Duration timeout;

    @Override
    public CodeAnswer callers(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (CallHierarchyItem item : searched(await(jdt.prepareCallHierarchy(at)), path)) {
            for (CallHierarchyIncomingCall call : searched(await(jdt.callHierarchyIncomingCalls(item)), path)) {
                CallHierarchyItem from = call.getFrom();
                for (Range range : call.getFromRanges()) {
                    toReturn.add(reference(from.getUri(), range.getStart().getLine(), from.getName(), 0, 0, read));
                }
            }
        }
        return answer(at, toReturn);
    }
    /**
     * Only a symbol the repository declares is searched, and only the repository's own references are listed. jdt.ls
     * searches every library on the classpath as well, which ships its sources (the JDK always does): asked for
     * StringBuilder in a project of four classes, it took six seconds and listed hundreds of the JDK's own lines, and a
     * widely used type in a large project would run past the query timeout. Where the repository uses a library's symbol
     * is a text search for its name, which grep does well.
     */
    @Override
    public CodeAnswer references(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        for (Location declared : searched(await(jdt.definition(at)), path)) {
            if (StringUtils.startsWith(declared.getUri(), LIBRARY_PREFIX)) {
                throw new IllegalArgumentException("`" + symbol + "` is declared in " + place(declared.getUri()) + ", not in the repository: grep the repository for its name instead");
            }
        }

        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.references(at)), path)) {
            if (StringUtils.startsWith(found.getUri(), FILE_URI_PREFIX)) {
                toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, 0, 0, read));
            }
        }
        return answer(at, toReturn);
    }
    /**
     * Only the repository's own implementations are listed. jdt.ls also lists every library class that implements a
     * JDK or library type, hundreds for an interface such as Runnable or a method such as Function.apply, and each of
     * them would be read through java/classFileContents before the answer could be cut to what an agent reads.
     */
    @Override
    public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.implementation(at)), path)) {
            if (StringUtils.startsWith(found.getUri(), FILE_URI_PREFIX)) {
                toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, 0, 0, read));
            }
        }
        return answer(at, toReturn);
    }
    /**
     * A library's member is shown where the class's text declares it. jdt.ls places the definition of a member of a class
     * it read from a jar at the class's first line, with or without the jar's sources: asked for StringBuilder.append,
     * it answered line 1 of StringBuilder, whose first lines are the licence header.
     */
    @Override
    public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.definition(at)), path)) {
            int declared = found.getRange().getStart().getLine();
            if (StringUtils.startsWith(found.getUri(), LIBRARY_PREFIX)) {
                declared = declaredOn(lines(found.getUri(), read), declared, bareName(symbol));
            }
            toReturn.add(reference(found.getUri(), declared, StringUtils.EMPTY, DEFINITION_LINES_BEFORE, DEFINITION_LINES_AFTER, read));
        }
        return answer(at, toReturn);
    }
    private Location locate(String path, int line, String symbol) throws IOException {
        Path root = workTree.toRealPath();
        Path file = workTree.resolve(path).normalize();
        if (Files.isRegularFile(file) && file.toRealPath().startsWith(root)) {
            Path inWorkTree = workTree.resolve(root.relativize(file.toRealPath()));
            return position(inWorkTree, path, line, FileUtils.readLines(inWorkTree.toFile(), StandardCharsets.UTF_8), symbol);
        }
        throw new IllegalArgumentException(path + " is not a file of the repository");
    }
    private CodeReference reference(String uri, int line, String member, int before, int after, Map<String, List<String>> read) throws IOException {
        List<String> lines = lines(uri, read);
        return new CodeReference(place(uri), line + 1, member, excerpt(lines, Math.max(0, line - before), Math.min(lines.size(), line + after + 1)));
    }
    /** each file's lines read once per answer, a place listing a file as often as the file holds places */
    private List<String> lines(String uri, Map<String, List<String>> read) throws IOException {
        List<String> toReturn = read.get(uri);
        if (Objects.isNull(toReturn)) {
            toReturn = linesOf(uri);
            read.put(uri, toReturn);
        }
        return toReturn;
    }
    /** a class read from a jar has no text when jdt.ls cannot read the jar, and is then listed without an excerpt */
    private List<String> linesOf(String uri) throws IOException {
        if (StringUtils.startsWith(uri, LIBRARY_PREFIX)) {
            return Optional.ofNullable(await(jdt.classFileContents(uri))).map(text -> text.lines().toList()).orElse(List.of());
        }
        return FileUtils.readLines(Paths.get(URI.create(uri)).toFile(), StandardCharsets.UTF_8);
    }
    /** a file relative to the work tree, or a library's class with the jar it comes from */
    private String place(String uri) throws IOException {
        if (StringUtils.startsWith(uri, LIBRARY_PREFIX)) {
            List<String> parts = Splitter.on('/').omitEmptyStrings().splitToList(StringUtils.substringBefore(StringUtils.removeStart(uri, LIBRARY_PREFIX), "?"));
            List<String> named = Lists.newArrayList(parts.subList(1, parts.size() - 1));
            named.add(FilenameUtils.getBaseName(parts.getLast()));
            return Joiner.on('.').join(named) + " (" + parts.getFirst() + ")";
        }

        Path file = Paths.get(URI.create(uri));
        Path root = workTree.toRealPath();
        if (file.startsWith(workTree)) {
            return FilenameUtils.separatorsToUnix(workTree.relativize(file).toString());
        }
        if (file.startsWith(root)) {
            return FilenameUtils.separatorsToUnix(root.relativize(file).toString());
        }
        return file.toString();
    }
    /**
     * A question the agent stopped waiting for is cancelled in jdt.ls as well: left running, a search for the callers of
     * a method called everywhere kept jdt.ls busy past the timeout, and every agent's next question queued behind it.
     */
    private <T> T await(CompletableFuture<T> answer) throws IOException {
        try {
            return answer.get(timeout.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException err) {
            answer.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while waiting for the language server");
        } catch (TimeoutException err) {
            answer.cancel(true);
            throw new IOException("the language server did not answer within " + timeout.toSeconds() + "s", err);
        } catch (ExecutionException err) {
            throw new IOException("the language server did not answer: " + ExceptionUtils.getRootCauseMessage(err), err);
        }
    }
    /**
     * jdt.ls answers null, never an empty list, when the search did not run: the file maps to no project it imported
     * (see JdtIncomingCallsResolver), or the name at the position resolves to nothing it can search from, such as a
     * field asked for its callers. Read as no result, it would tell the agent that nothing calls a method it could not
     * look at, so it is a failure the agent sees instead, and grep stays its way to look.
     */
    private static <T> List<T> searched(List<T> found, String path) throws IOException {
        if (Objects.isNull(found)) {
            throw new IOException("the language server cannot search from that name in " + path
                    + ": the file is outside every project it imported, or the name does not resolve to what this question searches from"
                    + " (callers need a method or a constructor)");
        }
        return found;
    }
    /**
     * The position of the name the agent asked about, on the line it named or on the nearest line of the file that holds
     * it, the line before ahead of the line after (see {@link CodeAnswer}): the language server resolves whatever binding
     * sits at the position, a declaration or a use, and answers about that. A name written with its qualifier
     * ({@code person.name}, {@code Type::name}) is looked for with it first, so a local variable of the same name on the
     * line does not answer for the accessor, and an occurrence inside a string, a character literal or a comment is
     * passed over, since the binding there is no binding at all.
     */
    private static Location position(Path file, String path, int line, List<String> lines, String symbol) {
        String name = bareName(symbol);
        List<Pattern> forms = Lists.newArrayList();
        qualifier(symbol).ifPresent(qualifier -> forms.add(Pattern.compile(WORD_START + Pattern.quote(qualifier) + "\\s*(?:\\.|::)\\s*(" + Pattern.quote(name) + ")" + WORD_END)));
        forms.add(Pattern.compile(WORD_START + "(" + Pattern.quote(name) + ")" + WORD_END));
        int center = line - 1;
        int farthest = Math.max(center, lines.size() - 1 - center);
        for (Pattern form : forms) {
            for (int distance = 0; distance <= farthest; distance++) {
                for (int index : new int[] { center - distance, center + distance }) {
                    if (index >= 0 && index < lines.size()) {
                        Matcher matcher = form.matcher(lines.get(index));
                        while (matcher.find()) {
                            if (isCode(lines.get(index), matcher.start(1))) {
                                Position at = new Position(index, matcher.start(1));
                                return new Location(file.toUri().toString(), new Range(at, at));
                            }
                        }
                    }
                }
            }
        }
        String asked = "; it has " + lines.size() + " lines";
        if (line <= lines.size()) {
            asked = "; line " + line + " reads: " + StringUtils.abbreviate(lines.get(center).strip(), MAX_LINE_LENGTH);
        }
        throw new IllegalArgumentException("`" + name + "` is nowhere in the code of " + path + asked);
    }
    /**
     * Whether the character at the index is code: outside every string and character literal, and before any comment
     * that starts on the line. A line that starts with an asterisk continues a comment that began on an earlier line.
     */
    private static boolean isCode(String line, int index) {
        if (line.strip().startsWith(COMMENT_LINE_START)) {
            return false;
        }
        char quote = 0;
        int at = 0;
        while (at < index) {
            char c = line.charAt(at);
            if (quote != 0) {
                if (c == '\\') {
                    at++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (BooleanUtils.or(new boolean[] { c == '"', c == '\'' })) {
                quote = c;
            } else if (line.startsWith("//", at)) {
                return false;
            } else if (line.startsWith("/*", at)) {
                int end = line.indexOf("*/", at + 2);
                if (BooleanUtils.or(new boolean[] { end < 0, end + 2 > index })) {
                    return false;
                }
                at = end + 1;
            }
            at++;
        }
        return quote == 0;
    }
    /**
     * The line the class's text declares the member on, where jdt.ls placed the definition on a line that does not name
     * it: the first line declaring a type, a method, a constructor or a field of that name, in source and in a class
     * file's disassembly alike, a call or an assignment passed over. Where no line does, the place stays where jdt.ls
     * put it.
     */
    private static int declaredOn(List<String> lines, int line, String name) {
        Pattern word = Pattern.compile(WORD_START + Pattern.quote(name) + WORD_END);
        if (line < lines.size() && word.matcher(lines.get(line)).find()) {
            return line;
        }
        Pattern type = Pattern.compile(String.format(Locale.ROOT, TYPE_DECLARATION, Pattern.quote(name)));
        Pattern member = Pattern.compile(String.format(Locale.ROOT, MEMBER_DECLARATION, Pattern.quote(name)));
        for (int index = 0; index < lines.size(); index++) {
            if (declares(lines.get(index).strip(), type, member)) {
                return index;
            }
        }
        return line;
    }
    private static boolean declares(String line, Pattern type, Pattern member) {
        if (StringUtils.startsWithAny(line, COMMENT_LINE_START, "/", "@")) {
            return false;
        }
        if (type.matcher(line).find()) {
            return true;
        }
        Matcher declared = member.matcher(line);
        if (declared.find()) {
            String head = line.substring(0, declared.start());
            return BooleanUtils.and(new boolean[] {
                    StringUtils.isNotBlank(head),
                    NO_DECLARATION_HEAD.matchesNoneOf(head),
                    Collections.disjoint(Splitter.on(CharMatcher.whitespace()).omitEmptyStrings().splitToList(head), STATEMENT_KEYWORDS) });
        }
        return false;
    }
    /** the places found, with the line of the file asked about the symbol was found on, counted from 1 */
    private static CodeAnswer answer(Location at, List<CodeReference> places) {
        return new CodeAnswer(at.getRange().getStart().getLine() + 1, places);
    }
    /** the lines from the first index up to the second, each numbered from 1 as an agent reads a file */
    private static String excerpt(List<String> lines, int from, int to) {
        return IntStream.range(from, to)
                .mapToObj(index -> String.format(Locale.ROOT, "%d: %s", index + 1, StringUtils.abbreviate(lines.get(index), MAX_LINE_LENGTH)))
                .collect(Collectors.joining(StringUtils.LF));
    }
    /** the name in front of the member's, as written: {@code person} of {@code person.name}, {@code b} of {@code a.b.c} */
    private static Optional<String> qualifier(String symbol) {
        String written = StringUtils.strip(symbol);
        int arguments = ARGUMENTS_START.indexIn(written);
        if (arguments >= 0) {
            written = written.substring(0, arguments);
        }
        String qualified = QUALIFIER_END.trimTrailingFrom(written.substring(0, Math.max(0, QUALIFIER_END.lastIndexIn(written))));
        return Optional.of(qualified.substring(QUALIFIER_END.lastIndexIn(qualified) + 1).strip()).filter(StringUtils::isNotEmpty);
    }
    private static String bareName(String symbol) {
        String unqualified = StringUtils.strip(symbol);
        int arguments = ARGUMENTS_START.indexIn(unqualified);
        if (arguments >= 0) {
            unqualified = unqualified.substring(0, arguments);
        }
        unqualified = unqualified.substring(QUALIFIER_END.lastIndexIn(unqualified) + 1).strip();
        if (StringUtils.isNotEmpty(unqualified)) {
            return unqualified;
        }
        throw new IllegalArgumentException("`" + symbol + "` names no symbol: give its name as written on the line");
    }
}
