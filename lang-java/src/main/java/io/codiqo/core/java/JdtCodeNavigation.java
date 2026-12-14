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
    /** how far from the line asked about a name is looked for, nearest line first (see {@link CodeAnswer}) */
    private static final int NEARBY_LINES = 5;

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
    @Override
    public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.implementation(at)), path)) {
            toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, 0, 0, read));
        }
        return answer(at, toReturn);
    }
    @Override
    public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.definition(at)), path)) {
            toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, DEFINITION_LINES_BEFORE, DEFINITION_LINES_AFTER, read));
        }
        return answer(at, toReturn);
    }
    private Location locate(String path, int line, String symbol) throws IOException {
        Path root = workTree.toRealPath();
        Path file = workTree.resolve(path).normalize();
        if (Files.isRegularFile(file) && file.toRealPath().startsWith(root)) {
            Path inWorkTree = workTree.resolve(root.relativize(file.toRealPath()));
            List<String> lines = FileUtils.readLines(inWorkTree.toFile(), StandardCharsets.UTF_8);
            if (line >= 1 && line <= lines.size()) {
                return position(inWorkTree, path, line, lines, bareName(symbol));
            }
            throw new IllegalArgumentException(path + " has " + lines.size() + " lines, so it has no line " + line);
        }
        throw new IllegalArgumentException(path + " is not a file of the repository");
    }
    private CodeReference reference(String uri, int line, String member, int before, int after, Map<String, List<String>> read) throws IOException {
        List<String> lines = read.get(uri);
        if (Objects.isNull(lines)) {
            lines = linesOf(uri);
            read.put(uri, lines);
        }
        return new CodeReference(place(uri), line + 1, member, excerpt(lines, Math.max(0, line - before), Math.min(lines.size(), line + after + 1)));
    }
    private List<String> linesOf(String uri) throws IOException {
        if (StringUtils.startsWith(uri, LIBRARY_PREFIX)) {
            return await(jdt.classFileContents(uri)).lines().toList();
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
    private <T> T await(CompletableFuture<T> answer) throws IOException {
        try {
            return answer.get(timeout.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while waiting for the language server");
        } catch (ExecutionException | TimeoutException err) {
            throw new IOException("the language server did not answer: " + ExceptionUtils.getRootCauseMessage(err), err);
        }
    }
    /**
     * jdt.ls answers null, never an empty list, when the search did not run: the file maps to no project it imported
     * (see JdtIncomingCallsResolver). Read as no result, it would tell the agent that nothing calls a method it could
     * not look at, so it is a failure the agent sees instead, and grep stays its way to look.
     */
    private static <T> List<T> searched(List<T> found, String path) throws IOException {
        if (Objects.isNull(found)) {
            throw new IOException("the language server has no project that holds " + path + ", so it cannot search from there");
        }
        return found;
    }
    /**
     * The position of the name at its first whole-word occurrence on the line asked about, or on the nearest line within
     * {@link #NEARBY_LINES} of it, the line before ahead of the line after: the agent names the symbol as written there,
     * and the language server resolves whatever binding sits at that position, a declaration or a use.
     */
    private static Location position(Path file, String path, int line, List<String> lines, String name) {
        Pattern word = Pattern.compile("(?<![\\p{javaJavaIdentifierPart}])" + Pattern.quote(name) + "(?![\\p{javaJavaIdentifierPart}])");
        for (int distance = 0; distance <= NEARBY_LINES; distance++) {
            for (int index : new int[] { line - 1 - distance, line - 1 + distance }) {
                if (index >= 0 && index < lines.size()) {
                    Matcher matcher = word.matcher(lines.get(index));
                    if (matcher.find()) {
                        Position at = new Position(index, matcher.start());
                        return new Location(file.toUri().toString(), new Range(at, at));
                    }
                }
            }
        }
        throw new IllegalArgumentException("`" + name + "` is not on line " + line + " of " + path + " nor within " + NEARBY_LINES + " lines of it; line " + line + " reads: "
                + StringUtils.abbreviate(lines.get(line - 1).strip(), MAX_LINE_LENGTH));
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
