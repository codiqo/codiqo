package io.codiqo.core.java;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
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
import org.eclipse.lsp4j.SemanticTokens;

import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.MultimapBuilder;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.Lsp4jQuery;
import lombok.RequiredArgsConstructor;

/**
 * {@link CodeNavigation} answered by the Eclipse JDT language server the analysis imported the work tree into. Its call
 * hierarchy, implementation and definition queries resolve a name through the compiler's bindings, so an overload, a
 * call through an interface or a superclass and a method reference are told apart, and a library type resolves to the
 * jar the build resolved. Callers come from the workspace's own sources, its tests included, the scope the analysis counts
 * its callers in (codiqo-jdtls-extension's sources-only caller search); references leave the tests out
 * ({@code java.search.scope} main).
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
    /** the numbers LSP encodes each semantic token with: line delta, start delta, length, type, modifiers */
    private static final int SEMANTIC_TOKEN_SIZE = 5;
    private static final Pattern NAME = Pattern.compile("\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*");
    /** the brackets of an argument or type-argument list an agent copies with a name: {@code findById(id)}, {@code List<String>} */
    private static final CharMatcher OPENING_BRACKETS = CharMatcher.anyOf("(<[");
    private static final CharMatcher CLOSING_BRACKETS = CharMatcher.anyOf(")>]");

    private final Lsp4jQuery jdt;
    /** the work tree as jdt.ls was initialized with it, so the URIs sent name files the way its workspace does */
    private final Path workTree;
    private final Duration timeout;
    /** held while each question is asked, and by the analysis for writing while it asks jdt.ls its own (see JavaLanguageSpec) */
    private final Lock asking;

    @Override
    public CodeAnswer callers(String path, int line, String symbol) throws IOException {
        return asked(() -> callersOf(path, line, symbol));
    }
    @Override
    public CodeAnswer references(String path, int line, String symbol) throws IOException {
        return asked(() -> referencesOf(path, line, symbol));
    }
    @Override
    public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
        return asked(() -> implementationsOf(path, line, symbol));
    }
    @Override
    public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
        return asked(() -> definitionsOf(path, line, symbol));
    }
    /**
     * Only the call hierarchy items that are the symbol's own declaration are searched. jdt.ls answers a position that
     * holds no method, constructor or field (a local variable, a parameter, an interface) with the method that encloses
     * it, whose callers would be listed as the symbol's.
     */
    private CodeAnswer callersOf(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        List<? extends Location> declared = declarations(at, path, symbol);
        List<CallHierarchyItem> items = searched(await(jdt.prepareCallHierarchy(at)), path);
        if (items.stream().anyMatch(item -> BooleanUtils.negate(isAnyOf(new Location(item.getUri(), item.getSelectionRange()), declared)))) {
            throw new IllegalArgumentException("`" + symbol + "` on line " + (at.getRange().getStart().getLine() + 1) + " of " + path
                    + " is no method, constructor or field, so it has no callers: find_references lists where a type or a field is used");
        }

        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (CallHierarchyItem item : items) {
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
    private CodeAnswer referencesOf(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        for (Location declared : declarations(at, path, symbol)) {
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
     * Only the repository's own implementations are listed, the symbol's own declaration left out. jdt.ls also lists
     * every library class that implements a JDK or library type, hundreds for an interface such as Runnable, each of
     * which would be read through java/classFileContents, and it lists the declaration first when asked at a call to a
     * concrete method, which implements nothing.
     */
    private CodeAnswer implementationsOf(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        List<? extends Location> declared = declarations(at, path, symbol);

        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.implementation(at)), path)) {
            if (BooleanUtils.and(new boolean[] { StringUtils.startsWith(found.getUri(), FILE_URI_PREFIX), BooleanUtils.negate(isAnyOf(found, declared)) })) {
                toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, 0, 0, read));
            }
        }
        return answer(at, toReturn);
    }
    private CodeAnswer definitionsOf(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : declarations(at, path, symbol)) {
            toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, DEFINITION_LINES_BEFORE, DEFINITION_LINES_AFTER, read));
        }
        return answer(at, toReturn);
    }
    /**
     * The declarations the name at the position resolves to, before anything is searched from it. jdt.ls finds nothing
     * from a name the compiler could not resolve (a type missing from the classpath, a module the import left out), and
     * a search from there would tell the agent that nothing calls or implements code it could not look at.
     */
    private List<? extends Location> declarations(Location at, String path, String symbol) throws IOException {
        List<? extends Location> toReturn = searched(await(jdt.definition(at)), path);
        if (toReturn.isEmpty()) {
            throw new IllegalArgumentException("`" + symbol + "` on line " + (at.getRange().getStart().getLine() + 1) + " of " + path
                    + " resolves to no declaration the compiler knows, so the language server cannot search from it: grep the repository for it instead");
        }
        return toReturn;
    }
    /**
     * The analysis can hold the server for minutes while it searches the callers of every changed symbol, and the
     * review's own timeout runs meanwhile: a question waits as long as one jdt.ls query may take, then sends the agent
     * to the files.
     */
    private CodeAnswer asked(Question question) throws IOException {
        try {
            if (asking.tryLock(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                try {
                    return question.ask();
                } finally {
                    asking.unlock();
                }
            }
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while the analysis asked the language server its own questions");
        }
        throw new IOException("the analysis is using the language server: read the files and grep for now, and ask again later");
    }
    /**
     * The position of the name the agent asked about, among the names the compiler resolved in the file (its semantic
     * tokens), which leaves out every word of a string or a comment: on the line the agent named or on the nearest line
     * that holds it, the line before ahead of the line after, since an agent counts lines from a diff's hunk or another
     * version of the file (see {@link CodeAnswer}). On each line the name written right after its qualifier
     * ({@code person.name}) is taken first, so a local variable of the same name does not answer for the accessor.
     */
    private Location locate(String path, int line, String symbol) throws IOException {
        Path root = workTree.toRealPath();
        Path file = workTree.resolve(path).normalize();
        if (Files.isRegularFile(file) && file.toRealPath().startsWith(root)) {
            String uri = workTree.resolve(root.relativize(file.toRealPath())).toUri().toString();
            List<String> lines = FileUtils.readLines(file.toFile(), StandardCharsets.UTF_8);
            List<String> names = namesOutsideBrackets(symbol);
            if (names.isEmpty()) {
                throw new IllegalArgumentException("`" + symbol + "` names no symbol: give its name as written on the line");
            }

            ListMultimap<Integer, Range> resolved = resolvedNames(uri, path);
            String name = names.getLast();
            int center = line - 1;
            for (int distance = 0; distance <= Math.max(center, lines.size() - 1 - center); distance++) {
                for (int index : new int[] { center - distance, center + distance }) {
                    Optional<Range> found = named(resolved.get(index), lines, name, names);
                    if (found.isPresent()) {
                        return new Location(uri, found.get());
                    }
                }
            }

            String asked = "; it has " + lines.size() + " lines";
            if (line <= lines.size()) {
                asked = "; line " + line + " reads: " + StringUtils.abbreviate(lines.get(center).strip(), MAX_LINE_LENGTH);
            }
            throw new IllegalArgumentException("`" + name + "` is no name the compiler resolves in " + path + asked + ": grep the repository for it instead");
        }
        throw new IllegalArgumentException(path + " is not a file of the repository");
    }
    /** the names the compiler resolved in the file, by line; jdt.ls answers null for a file outside every project */
    private ListMultimap<Integer, Range> resolvedNames(String uri, String path) throws IOException {
        SemanticTokens tokens = await(jdt.semanticTokens(uri));
        List<Integer> data = searched(Optional.ofNullable(tokens).map(SemanticTokens::getData).orElse(null), path);

        ListMultimap<Integer, Range> toReturn = MultimapBuilder.hashKeys().arrayListValues().build();
        int line = 0;
        int start = 0;
        for (int at = 0; at + SEMANTIC_TOKEN_SIZE <= data.size(); at += SEMANTIC_TOKEN_SIZE) {
            int lineDelta = data.get(at);
            start = lineDelta == 0 ? start + data.get(at + 1) : data.get(at + 1);
            line += lineDelta;
            toReturn.put(line, new Range(new Position(line, start), new Position(line, start + data.get(at + 2))));
        }
        return toReturn;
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
     * (see JdtIncomingCallsResolver), or the name at the position resolves to nothing it can search from. Read as no
     * result, it would tell the agent that nothing calls a method it could not look at, so it is a failure the agent sees
     * instead, and grep stays its way to look.
     */
    private static <T> List<T> searched(List<T> found, String path) throws IOException {
        if (Objects.isNull(found)) {
            throw new IOException("the language server cannot search from that name in " + path
                    + ": the file is outside every project it imported, or the name does not resolve to what this question searches from"
                    + " (callers need a method or a constructor)");
        }
        return found;
    }
    /** the name on the line, right after its qualifier first, then alone */
    private static Optional<Range> named(List<Range> onLine, List<String> lines, String name, List<String> names) {
        Optional<String> qualifier = Optional.empty();
        if (names.size() > 1) {
            qualifier = Optional.of(names.get(names.size() - 2));
        }
        for (int index = 1; index < onLine.size(); index++) {
            if (BooleanUtils.and(new boolean[] { name.equals(text(onLine.get(index), lines)), qualifier.equals(Optional.of(text(onLine.get(index - 1), lines))) })) {
                return Optional.of(onLine.get(index));
            }
        }
        return onLine.stream().filter(range -> name.equals(text(range, lines))).findFirst();
    }
    /** the same declaration: jdt.ls places a definition, a call hierarchy item and an implementation at the name */
    private static boolean isAnyOf(Location found, List<? extends Location> declared) {
        return declared.stream().anyMatch(declaration -> BooleanUtils.and(new boolean[] {
                declaration.getUri().equals(found.getUri()),
                declaration.getRange().getStart().equals(found.getRange().getStart()) }));
    }
    private static String text(Range range, List<String> lines) {
        String line = lines.get(range.getStart().getLine());
        return line.substring(Math.min(line.length(), range.getStart().getCharacter()), Math.min(line.length(), range.getEnd().getCharacter()));
    }
    /**
     * The names of the symbol as written, outside its argument and type-argument lists: {@code person.name} as
     * {@code [person, name]}, a call chain copied from the diff ({@code repository.findById(id).orElseThrow}) as
     * {@code [repository, findById, orElseThrow]}, so the last is the member asked about and the one before its qualifier.
     */
    private static List<String> namesOutsideBrackets(String symbol) {
        StringBuilder outside = new StringBuilder();
        int depth = 0;
        for (char c : StringUtils.defaultString(symbol).toCharArray()) {
            if (OPENING_BRACKETS.matches(c)) {
                depth++;
            }
            outside.append(depth == 0 ? String.valueOf(c) : StringUtils.SPACE);
            if (CLOSING_BRACKETS.matches(c)) {
                depth = Math.max(0, depth - 1);
            }
        }

        List<String> toReturn = Lists.newArrayList();
        Matcher name = NAME.matcher(outside);
        while (name.find()) {
            toReturn.add(name.group());
        }
        return toReturn;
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

    private interface Question {
        CodeAnswer ask() throws IOException;
    }
}
