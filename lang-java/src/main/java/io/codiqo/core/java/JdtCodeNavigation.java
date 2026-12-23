package io.codiqo.core.java;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Comparator;
import java.util.EnumSet;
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
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.function.FailableFunction;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.WorkspaceSymbol;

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
    /**
     * where jdt.ls names a class it read from a jar: {@code jdt://contents/<jar>/<package>/<Source>.java?=<project>...(<Class>.class},
     * the path by the source file it was compiled from, which nested classes share, and the query by its own class file
     */
    private static final String LIBRARY_PREFIX = "jdt://contents/";
    private static final String FILE_URI_PREFIX = "file:";
    /** where jdt.ls points every definition in a class it has no source for */
    private static final Range CLASS_START = new Range(new Position(0, 0), new Position(0, 0));
    /** the types the call hierarchy names, which are no member to look for: an enum can have a constant of its own name */
    private static final EnumSet<SymbolKind> TYPE_KINDS = EnumSet.of(SymbolKind.Class, SymbolKind.Interface, SymbolKind.Enum);
    private static final EnumSet<SymbolKind> METHOD_KINDS = EnumSet.of(SymbolKind.Method, SymbolKind.Constructor);
    /** an anonymous class is a number in a binary name, {@code Account$1}, and around a class inside it, {@code Account$1$Helper} */
    private static final Pattern ANONYMOUS_CLASS = Pattern.compile("\\$\\d+(\\$|$)");
    private static final int DEFINITION_LINES_BEFORE = 3;
    /** enough for a method of ordinary length to show whole, and a type's header with its first members */
    private static final int DEFINITION_LINES_AFTER = 40;
    private static final int MAX_LINE_LENGTH = 240;
    /**
     * How many types of one name are shown with their code. A name such as Builder or Entry is declared by dozens of
     * libraries, and reading each of their classes would run past the query's timeout, so more of them are listed by
     * their full names for the agent to choose from.
     */
    private static final int MAX_TYPES_SHOWN = 5;
    private static final int MAX_TYPES_NAMED = 40;
    /** the numbers LSP encodes each semantic token with: line delta, start delta, length, type, modifiers */
    private static final int SEMANTIC_TOKEN_SIZE = 5;
    /**
     * The symbol a question searches from: a name as written on the line, alone ({@code save}) or after its dotted
     * qualifier ({@code order.total}, {@code this.value}), which picks the name where the line has it more than once.
     * Any other text (a call with its arguments, a condition, a constructor reference) is refused with how to ask: which
     * of its names the agent means cannot be read from code text, where a comparison's {@code <} looks like a type
     * argument's, and a guess answers for another symbol without saying so.
     */
    private static final Pattern QUALIFIED_NAME = Pattern.compile(
            "(?:\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+\\.)*+(?<name>\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+)");
    private static final String NAME_GROUP = "name";
    private static final String METHOD_REFERENCE = "::";
    private static final CharMatcher NAME_PART = CharMatcher.forPredicate(Character::isJavaIdentifierPart);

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
     *
     * <p>
     * That nothing calls a symbol is an answer only for a method or a constructor asked about where it is declared (see
     * {@link #findsItsCallers}). Asked about where it is used, that use itself is missing: jdt.ls leaves out a call of one of
     * Object's methods on an interface, and one it cannot resolve exactly, as with an argument whose type is missing from
     * the classpath. Nothing tells such a call apart when the method is asked about where it is declared.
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
            for (CallHierarchyIncomingCall call : searched(await(jdt.callHierarchyIncomingCalls(searchedFrom(at, symbol, item))), path)) {
                CallHierarchyItem from = call.getFrom();
                for (Range range : call.getFromRanges()) {
                    toReturn.add(reference(from.getUri(), range.getStart().getLine(), from.getName(), 0, 0, read));
                }
            }
        }

        boolean searchedWhole = BooleanUtils.and(new boolean[] { isDeclaration(at, declared), items.stream().allMatch(JdtCodeNavigation::findsItsCallers) });
        if (BooleanUtils.or(new boolean[] { searchedWhole, CollectionUtils.isNotEmpty(toReturn) })) {
            return answer(at, toReturn);
        }

        String advice = "find_references lists where a type or a field is used";
        if (items.stream().allMatch(item -> METHOD_KINDS.contains(item.getKind()))) {
            advice = "grep the repository for it instead";
        }
        throw new IllegalArgumentException("the language server finds no caller of `" + symbol + "` from line " + (at.getRange().getStart().getLine() + 1) + " of " + path
                + ", where it can miss callers: " + advice);
    }
    /**
     * What jdt.ls searches the callers of: it takes the member at the item's position, which is not always the item's. A
     * library's class without sources has no positions, and Lombok places the getter it generates where the field's own
     * declaration starts, so a member is searched from the name asked about, which resolves to it as well. A type is
     * searched from its declaration, since from its name jdt.ls takes the code around it, and a library's is left to grep.
     */
    private CallHierarchyItem searchedFrom(Location at, String symbol, CallHierarchyItem item) throws IOException {
        if (TYPE_KINDS.contains(item.getKind())) {
            if (Strings.CS.startsWith(item.getUri(), LIBRARY_PREFIX)) {
                throw declaredInALibrary(symbol, item.getUri());
            }
            return item;
        }
        return new CallHierarchyItem(item.getName(), item.getKind(), at.getUri(), at.getRange(), at.getRange());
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
            if (Strings.CS.startsWith(declared.getUri(), LIBRARY_PREFIX)) {
                throw declaredInALibrary(symbol, declared.getUri());
            }
        }

        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.references(at)), path)) {
            if (Strings.CS.startsWith(found.getUri(), FILE_URI_PREFIX)) {
                toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, 0, 0, read));
            }
        }
        return answer(at, toReturn);
    }
    /**
     * Only the repository's own implementations are listed, the symbol's own declaration left out. jdt.ls also lists
     * every library class that implements a JDK or library type, hundreds for an interface such as Runnable, each of
     * which would be read through java/classFileContents, and it lists the declaration first when asked at a call to a
     * concrete method, which implements nothing. It finds nothing at a method reference, so the declaration is asked then,
     * where the repository has it; not first, since a getter Lombok generates is declared by its field, which nothing
     * overrides.
     */
    private CodeAnswer implementationsOf(String path, int line, String symbol) throws IOException {
        Location at = locate(path, line, symbol);
        List<? extends Location> declared = declarations(at, path, symbol);

        List<CodeReference> toReturn = implementationsFrom(at, declared, path);
        for (Location declaration : declared) {
            if (BooleanUtils.and(new boolean[] { toReturn.isEmpty(), Strings.CS.startsWith(declaration.getUri(), FILE_URI_PREFIX) })) {
                toReturn.addAll(implementationsFrom(declaration, declared, path));
            }
        }
        return answer(at, toReturn);
    }
    private List<CodeReference> implementationsFrom(Location from, List<? extends Location> declared, String path) throws IOException {
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : searched(await(jdt.implementation(from)), path)) {
            if (BooleanUtils.and(new boolean[] { Strings.CS.startsWith(found.getUri(), FILE_URI_PREFIX), BooleanUtils.negate(isAnyOf(found, declared)) })) {
                toReturn.add(reference(found.getUri(), found.getRange().getStart().getLine(), StringUtils.EMPTY, 0, 0, read));
            }
        }
        return toReturn;
    }
    /**
     * jdt.ls downloads a library's source jar when its code is first asked for, so the sources can arrive between two
     * requests of one answer, and a line of the decompiled class would then be shown in the source, where it is another
     * one. A class keeps its sources once it has them, so declarations jdt.ls still places as it did before the code was
     * read were shown from one text, and others are shown again.
     */
    private CodeAnswer definitionsOf(String path, int line, String symbol) throws IOException {
        fileOf(path);
        nameOf(StringUtils.trimToEmpty(symbol));

        Location at;
        try {
            at = locate(path, line, symbol);
        } catch (IllegalArgumentException refused) {
            return declaredByName(StringUtils.trimToEmpty(symbol), refused);
        }

        List<? extends Location> declared = declarations(at, path, symbol);
        List<CodeReference> toReturn = shown(at, declared);

        List<? extends Location> now = declarations(at, path, symbol);
        if (now.equals(declared)) {
            return answer(at, toReturn);
        }
        return answer(at, shown(at, now));
    }
    /**
     * The declarations of a name the file does not hold, among every type the build reads: the types of that name, or the
     * members of that name in the types its qualifier names. An agent that has read a class goes on from what it read,
     * to the library class it extends or to another of its members, whose names no file of the repository writes, so
     * that refused as not in the file these made up most of the questions about a definition left without an answer.
     *
     * @param refused why the file could not answer, which stands when nothing has that name either
     */
    private CodeAnswer declaredByName(String name, IllegalArgumentException refused) throws IOException {
        List<WorkspaceSymbol> types = typesNamed(name);
        if (CollectionUtils.isNotEmpty(types)) {
            return CodeAnswer.byName(shownByName(types, type -> List.of(typeLine(type))));
        }

        String declaring = StringUtils.substringBeforeLast(name, ".");
        String member = StringUtils.substringAfterLast(name, ".");
        if (StringUtils.isNotEmpty(member)) {
            types = typesNamed(declaring);
        }
        if (types.isEmpty()) {
            throw new IllegalArgumentException(refused.getMessage() + ". No type of that name is in the code the build reads either;"
                    + " ask for a member that another type declares, a library's included, as `Type.member`", refused);
        }

        List<CodeReference> toReturn = shownByName(types, type -> membersOf(type, member));
        if (toReturn.isEmpty()) {
            String headers = shownByName(types, type -> List.of(typeLine(type))).stream()
                    .map(type -> type.getPlace() + ", declared as `" + declarationLine(type) + "`")
                    .collect(Collectors.joining(" and "));
            throw new IllegalArgumentException("`" + member + "` is not declared in " + headers + ": if it is inherited, ask for it in the type that declares it, as `Type."
                    + member + "`", refused);
        }
        return CodeAnswer.byName(toReturn);
    }
    /**
     * The types of exactly that name, alone or after the names of the types or the package around it. jdt.ls matches
     * a name's parts as well ({@code StringBuilder} for {@code Builder}), and lists a library's type once for each module
     * that has the library.
     */
    private List<WorkspaceSymbol> typesNamed(String name) throws IOException {
        String simpleName = nameOf(name);
        Map<Pair<String, String>, WorkspaceSymbol> toReturn = Maps.newLinkedHashMap();
        for (WorkspaceSymbol found : CollectionUtils.emptyIfNull(await(jdt.symbol(simpleName)))) {
            if (BooleanUtils.and(new boolean[] { TYPE_KINDS.contains(found.getKind()), simpleName.equals(found.getName()), ("." + fullName(found)).endsWith("." + name) })) {
                toReturn.putIfAbsent(Pair.of(StringUtils.substringBefore(uriOf(found), "?"), fullName(found)), found);
            }
        }
        if (toReturn.size() > MAX_TYPES_SHOWN) {
            throw new IllegalArgumentException(toReturn.size() + " types are named `" + name + "`; ask for one by its full name: "
                    + toReturn.values().stream().map(JdtCodeNavigation::fullName).distinct().sorted().limit(MAX_TYPES_NAMED).collect(Collectors.joining(", ")));
        }
        return Lists.newArrayList(toReturn.values());
    }
    /** each type's declarations with their code, shown again when the library's sources arrived meanwhile (see {@link #definitionsOf}) */
    private List<CodeReference> shownByName(List<WorkspaceSymbol> types, FailableFunction<WorkspaceSymbol, List<Integer>, IOException> declaredAt) throws IOException {
        List<CodeReference> toReturn = Lists.newArrayList();
        for (WorkspaceSymbol type : types) {
            List<Integer> declared = declaredAt.apply(type);
            List<CodeReference> shown = shownAt(type, declared);

            List<Integer> now = declaredAt.apply(type);
            if (now.equals(declared)) {
                toReturn.addAll(shown);
            } else {
                toReturn.addAll(shownAt(type, now));
            }
        }
        return toReturn;
    }
    private List<CodeReference> shownAt(WorkspaceSymbol type, List<Integer> lines) throws IOException {
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (int line : lines) {
            toReturn.add(reference(uriOf(type), line, StringUtils.EMPTY, DEFINITION_LINES_BEFORE, DEFINITION_LINES_AFTER, read));
        }
        return toReturn;
    }
    /** the line, counted from 0, that declares the type; jdt.ls places a library's type without sources at its class's start */
    private int typeLine(WorkspaceSymbol type) throws IOException {
        Range place = type.getLocation().getLeft().getRange();
        if (BooleanUtils.and(new boolean[] { Strings.CS.startsWith(uriOf(type), LIBRARY_PREFIX), CLASS_START.equals(place) })) {
            return outlineOf(type).linesOf(classFile(uriOf(type))).stream().findFirst().orElse(place.getStart().getLine());
        }
        return place.getStart().getLine();
    }
    private List<Integer> membersOf(WorkspaceSymbol type, String member) throws IOException {
        LibraryOutline outline = outlineOf(type);
        if (Strings.CS.startsWith(uriOf(type), LIBRARY_PREFIX)) {
            return outline.linesNamed(classFile(uriOf(type)), member);
        }
        return outline.typeAt(type.getLocation().getLeft().getRange().getStart()).map(declaring -> outline.linesNamed(declaring, member)).orElse(List.of());
    }
    private LibraryOutline outlineOf(WorkspaceSymbol type) throws IOException {
        return new LibraryOutline(CollectionUtils.emptyIfNull(await(jdt.documentSymbol(uriOf(type)))));
    }
    private List<CodeReference> shown(Location at, List<? extends Location> declared) throws IOException {
        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (Location found : declared) {
            for (int line : declaredLines(at, found)) {
                toReturn.add(reference(found.getUri(), line, StringUtils.EMPTY, DEFINITION_LINES_BEFORE, DEFINITION_LINES_AFTER, read));
            }
        }
        return toReturn;
    }
    /**
     * The lines, counted from 0, a declaration is shown at: where jdt.ls places it, except in a library's class without
     * sources, where jdt.ls points every definition at the class's start and the class's outline places it instead (see
     * {@link LibraryOutline}). The place names the class file of the type, or of the type that declares the member, and
     * the call hierarchy names the member; asked at a type it answers with the type, or with the repository's own code
     * around the name, as it does for an interface or an annotation. A class without an outline, one jdt.ls could not
     * decompile, keeps its start.
     */
    private List<Integer> declaredLines(Location at, Location found) throws IOException {
        if (BooleanUtils.and(new boolean[] { Strings.CS.startsWith(found.getUri(), LIBRARY_PREFIX), CLASS_START.equals(found.getRange()) })) {
            LibraryOutline outline = new LibraryOutline(await(jdt.documentSymbol(found.getUri())));
            String type = classFile(found.getUri());
            Optional<String> member = CollectionUtils.emptyIfNull(await(jdt.prepareCallHierarchy(at))).stream()
                    .filter(item -> Strings.CS.startsWith(item.getUri(), LIBRARY_PREFIX))
                    .filter(item -> BooleanUtils.negate(TYPE_KINDS.contains(item.getKind())))
                    .map(CallHierarchyItem::getName)
                    .findFirst();

            List<Integer> toReturn = member.map(name -> outline.linesOf(type, name)).orElseGet(() -> outline.linesOf(type));
            if (CollectionUtils.isNotEmpty(toReturn)) {
                return toReturn;
            }
        }
        return List.of(found.getRange().getStart().getLine());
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
     * version of the file (see {@link CodeAnswer}). The line asked about answers whenever it has the name: a name asked
     * alone is the first of its names there (the field of {@code this.value = value}, but the parameter of
     * {@code value + this.value}), and a qualified one is taken where that line writes it (see {@link #written}). A
     * qualified name the line has only in another form is refused with the forms it writes: on the line that declares
     * {@code format(int)}, {@code Prices.format} is written further on only as a call of another overload, and on
     * {@code plus(int value)}, {@code this.value} only on the next line, so taking either would answer for another
     * symbol. Only a line without the name sends the question to the nearest line that has it, or that writes it.
     */
    private Location locate(String path, int line, String symbol) throws IOException {
        Path file = fileOf(path);
        String uri = workTree.resolve(workTree.toRealPath().relativize(file)).toUri().toString();
        List<String> lines = FileUtils.readLines(file.toFile(), StandardCharsets.UTF_8);
        String quote = StringUtils.trimToEmpty(symbol);
        String name = nameOf(quote);

        ListMultimap<Integer, Range> resolved = resolvedNames(uri, path);
        int center = line - 1;
        boolean qualified = quote.length() > name.length();
        IntFunction<Optional<Range>> lookup = index -> named(resolved.get(index), lines, name).findFirst();
        if (qualified) {
            lookup = index -> written(resolved.get(index), lines, quote, name);
        }

        List<Range> onLine = named(resolved.get(center), lines, name).toList();
        Optional<Range> found;
        if (CollectionUtils.isNotEmpty(onLine)) {
            found = lookup.apply(center);
        } else {
            found = nearest(center, lines.size(), lookup);
        }
        if (found.isPresent()) {
            return new Location(uri, askedAt(found.get(), lines));
        }

        if (CollectionUtils.isNotEmpty(onLine)) {
            String forms = onLine.stream().map(range -> writtenAs(range, lines)).distinct().map(form -> "`" + form + "`").collect(Collectors.joining(" and "));
            throw new IllegalArgumentException("`" + quote + "` is not written on line " + line + " of " + path + ", which has " + forms
                    + ": ask about it as that line writes it");
        }

        String asked = "; it has " + lines.size() + " lines";
        if (BooleanUtils.and(new boolean[] { line >= 1, line <= lines.size() })) {
            asked = "; line " + line + " reads: " + StringUtils.abbreviate(lines.get(center).strip(), MAX_LINE_LENGTH);
        }

        String advice = "grep the repository for it instead";
        if (qualified) {
            advice = "no line writes it so; ask on a line that has the name, as that line writes it, or grep the repository for it";
        }
        throw new IllegalArgumentException("`" + quote + "` is no name the compiler resolves in " + path + asked + ": " + advice);
    }
    /** the file the path names, with its links resolved, so that a link leading out of the repository is refused */
    private Path fileOf(String path) throws IOException {
        Path file = workTree.resolve(path).normalize();
        if (Files.isRegularFile(file) && file.toRealPath().startsWith(workTree.toRealPath())) {
            return file.toRealPath();
        }
        throw new IllegalArgumentException(path + " is not a file of the repository");
    }
    /** the names the compiler resolved in the file, by line; jdt.ls answers null for a file outside every project */
    private ListMultimap<Integer, Range> resolvedNames(String uri, String path) throws IOException {
        SemanticTokens tokens = await(jdt.semanticTokens(uri));
        List<Integer> data = Optional.ofNullable(tokens).map(SemanticTokens::getData).orElseThrow(() -> notSearched(path));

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
        if (Strings.CS.startsWith(uri, LIBRARY_PREFIX)) {
            return Optional.ofNullable(await(jdt.classFileContents(uri))).map(text -> text.lines().toList()).orElse(List.of());
        }
        return FileUtils.readLines(Paths.get(URI.create(uri)).toFile(), StandardCharsets.UTF_8);
    }
    /** whether the name asked about is the declared one; jdt.ls can write the work tree's path with its links resolved */
    private boolean isDeclaration(Location at, List<? extends Location> declared) throws IOException {
        for (Location declaration : declared) {
            if (BooleanUtils.and(new boolean[] {
                    place(declaration.getUri()).equals(place(at.getUri())),
                    declaration.getRange().getStart().equals(at.getRange().getStart()) })) {
                return true;
            }
        }
        return false;
    }
    /** a file relative to the work tree, or a library's class with the jar it comes from */
    private String place(String uri) throws IOException {
        if (Strings.CS.startsWith(uri, LIBRARY_PREFIX)) {
            List<String> parts = Splitter.on('/').omitEmptyStrings().splitToList(StringUtils.substringBefore(Strings.CS.removeStart(uri, LIBRARY_PREFIX), "?"));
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
    private IllegalArgumentException declaredInALibrary(String symbol, String uri) throws IOException {
        return new IllegalArgumentException("`" + symbol + "` is declared in " + place(uri) + ", not in the repository: grep the repository for its name instead");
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
            throw notSearched(path);
        }
        return found;
    }
    private static IOException notSearched(String path) {
        return new IOException("the language server cannot search from that name in " + path
                + ": the file is outside every project it imported, or the name does not resolve to what this question searches from"
                + " (callers need a method or a constructor)");
    }
    private static String uriOf(WorkspaceSymbol type) {
        return type.getLocation().getLeft().getUri();
    }
    /** a type's name after the package or the types around it, {@code com.lib.Vault.Left} */
    private static String fullName(WorkspaceSymbol type) {
        return Joiner.on('.').skipNulls().join(StringUtils.trimToNull(type.getContainerName()), type.getName());
    }
    /** the excerpt's line the place is at, without its number */
    private static String declarationLine(CodeReference place) {
        String number = place.getLine() + ": ";
        return place.getExcerpt().lines().filter(line -> line.startsWith(number)).map(line -> Strings.CS.removeStart(line, number).strip()).findFirst().orElse(StringUtils.EMPTY);
    }
    /** the class a library's place lies in by its binary name without the package, {@code Vault$Left} */
    private static String classFile(String uri) {
        return StringUtils.substringBefore(StringUtils.substringAfterLast(URI.create(uri).getQuery(), "("), ".class");
    }
    /**
     * The qualified name where the line writes it, as a whole expression before as the end of a longer qualifier:
     * {@code tally.label} is the one of {@code tally.label()} before the one of {@code other.tally.label()}, and the
     * {@code audit.save} of {@code this.audit.save(entry)}; never inside a longer name, as in {@code subtally.label}.
     */
    private static Optional<Range> written(List<Range> onLine, List<String> lines, String quote, String name) {
        return named(onLine, lines, name)
                .filter(range -> writtenBefore(range, lines, quote).filter(NAME_PART::matchesNoneOf).isPresent())
                .min(Comparator.comparing(range -> writtenBefore(range, lines, quote).filter("."::equals).isPresent()));
    }
    /**
     * Where jdt.ls is asked about the name: at its start, except in a method reference, where that position, right after
     * the {@code ::}, is answered with the method the reference implements ({@code Function.apply} for
     * {@code map(Refs::own)}), and the name's end with the one it refers to.
     */
    private static Range askedAt(Range name, List<String> lines) {
        Position start = name.getStart();
        if (StringUtils.left(lines.get(start.getLine()), start.getCharacter()).endsWith(METHOD_REFERENCE)) {
            return new Range(name.getEnd(), name.getEnd());
        }
        return name;
    }
    /** the names on a line that are the one asked about */
    private static Stream<Range> named(List<Range> onLine, List<String> lines, String name) {
        return onLine.stream().filter(range -> name.equals(text(range, lines)));
    }
    /** what the lookup finds on the line asked about or on the nearest line, the line before ahead of the line after */
    private static Optional<Range> nearest(int center, int count, IntFunction<Optional<Range>> lookup) {
        for (int distance = 0; distance <= Math.max(center, count - 1 - center); distance++) {
            for (int index : new int[] { center - distance, center + distance }) {
                Optional<Range> found = lookup.apply(index);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }
    /** the same declaration: jdt.ls places a definition, a call hierarchy item and an implementation at the name */
    private static boolean isAnyOf(Location found, List<? extends Location> declared) {
        return declared.stream().anyMatch(declaration -> BooleanUtils.and(new boolean[] {
                declaration.getUri().equals(found.getUri()),
                declaration.getRange().getStart().equals(found.getRange().getStart()) }));
    }
    /**
     * Whether jdt.ls finds the callers of such an item at all. It searches one constructor for a class, finds no read of a
     * field through the getter Lombok generates, and finds no call of a method of an anonymous class whose supertype has
     * type arguments ({@code new SimpleFileVisitor<>() {...}}), or of a class inside one.
     */
    private static boolean findsItsCallers(CallHierarchyItem item) {
        return BooleanUtils.and(new boolean[] {
                METHOD_KINDS.contains(item.getKind()),
                BooleanUtils.negate(ANONYMOUS_CLASS.matcher(StringUtils.defaultString(item.getDetail())).find()) });
    }
    private static String text(Range range, List<String> lines) {
        String line = lines.get(range.getStart().getLine());
        return line.substring(Math.min(line.length(), range.getStart().getCharacter()), Math.min(line.length(), range.getEnd().getCharacter()));
    }
    /** a name as its line writes it, with the dotted names written in front of it: {@code subtally.label} */
    private static String writtenAs(Range range, List<String> lines) {
        String line = lines.get(range.getStart().getLine());
        int from = range.getStart().getCharacter();
        while (from > 1 && line.charAt(from - 1) == '.' && NAME_PART.matches(line.charAt(from - 2))) {
            from -= 2;
            while (from > 0 && NAME_PART.matches(line.charAt(from - 1))) {
                from--;
            }
        }
        return line.substring(from, range.getEnd().getCharacter());
    }
    /**
     * the character right before the qualified name where the line writes it ending at the range, empty at the line's
     * start; nothing when the line does not write it there
     */
    private static Optional<String> writtenBefore(Range range, List<String> lines, String quote) {
        String line = lines.get(range.getStart().getLine());
        int from = range.getEnd().getCharacter() - quote.length();
        return Optional.of(line).filter(written -> written.startsWith(quote, from)).map(written -> StringUtils.right(StringUtils.left(written, from), 1));
    }
    /** the name the symbol asks about, its last; anything but a name, alone or qualified, is refused (see QUALIFIED_NAME) */
    private static String nameOf(String quote) {
        Matcher toReturn = QUALIFIED_NAME.matcher(quote);
        if (toReturn.matches()) {
            return toReturn.group(NAME_GROUP);
        }
        throw new IllegalArgumentException("`" + quote + "` is no name: give the symbol's name as written on the line, alone (`save`) or after its qualifier"
                + " (`order.total`), without arguments, brackets or operators");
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
