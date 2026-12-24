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
import java.util.Set;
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
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SymbolKind;

import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Sets;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.Lsp4jQuery;
import io.codiqo.jdtls.NamedDeclarations;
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
    /** a definition found by name can have dozens of overloads; past the first figure each is shown with the second's lines */
    private static final int MAX_SHOWN_WHOLE = 3;
    private static final int OVERLOAD_LINES_AFTER = 6;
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
        List<NamedDeclarations.Declaration> nonJava = await(jdt.nonJavaDeclarations(at)).getDeclarations();
        if (CollectionUtils.isNotEmpty(nonJava)) {
            return callersOfNonJava(at, path, symbol, nonJava.iterator().next());
        }

        List<? extends Location> declared = definition(at, path, symbol);
        List<CallHierarchyItem> items = searched(await(jdt.prepareCallHierarchy(at)), path);
        if (items.stream().anyMatch(item -> BooleanUtils.negate(isAnyOf(new Location(item.getUri(), item.getSelectionRange()), declared)))) {
            throw new IllegalArgumentException("`" + symbol + "` on line " + (at.getRange().getStart().getLine() + 1) + " of " + path
                    + " is no method, constructor or field, so it has no callers: find_references lists where a type or a field is used");
        }

        Map<String, List<String>> read = Maps.newHashMap();
        List<CodeReference> toReturn = Lists.newArrayList();
        for (CallHierarchyItem item : items) {
            toReturn.addAll(incomingCalls(searchedFrom(at, symbol, item), path, read));
        }

        boolean searchedWhole = BooleanUtils.and(new boolean[] { isDeclaration(at, declared), items.stream().allMatch(JdtCodeNavigation::findsItsCallers) });
        if (BooleanUtils.or(new boolean[] { searchedWhole, CollectionUtils.isNotEmpty(toReturn) })) {
            return answer(at, toReturn);
        }

        String advice = "find_references lists where a type or a field is used";
        if (items.stream().allMatch(item -> METHOD_KINDS.contains(item.getKind()))) {
            advice = "grep the repository for it instead";
        }
        throw noCallerFound(at, path, symbol, advice);
    }
    /**
     * Preparing the call hierarchy would read the source of the class that declares the symbol, and jdt.ls can fail on a
     * source that is not Java. The extension has already named the member, so the search starts from the position asked
     * about. That position alone decides what is searched, not the kind the request has to name.
     */
    private CodeAnswer callersOfNonJava(Location at, String path, String symbol, NamedDeclarations.Declaration declared) throws IOException {
        String member = declared.getMember().orElse(StringUtils.EMPTY);
        if (member.isEmpty()) {
            throw declaredInALibrary(symbol, declared.getUri());
        }

        List<CodeReference> toReturn = incomingCalls(new CallHierarchyItem(member, SymbolKind.Method, at.getUri(), at.getRange(), at.getRange()), path, Maps.newHashMap());
        if (toReturn.isEmpty()) {
            throw noCallerFound(at, path, symbol, "grep the repository for it instead");
        }
        return answer(at, toReturn);
    }
    private List<CodeReference> incomingCalls(CallHierarchyItem item, String path, Map<String, List<String>> read) throws IOException {
        List<CodeReference> toReturn = Lists.newArrayList();
        for (CallHierarchyIncomingCall call : searched(await(jdt.callHierarchyIncomingCalls(item)), path)) {
            CallHierarchyItem from = call.getFrom();
            for (Range range : call.getFromRanges()) {
                toReturn.add(reference(from.getUri(), range.getStart().getLine(), from.getName(), 0, 0, read));
            }
        }
        return toReturn;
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
            return declaredByName(path, StringUtils.trimToEmpty(symbol), refused);
        }

        List<NamedDeclarations.Declaration> nonJava = await(jdt.nonJavaDeclarations(at)).getDeclarations();
        if (CollectionUtils.isNotEmpty(nonJava)) {
            return answer(at, shownByName(nonJava));
        }

        List<? extends Location> declared = definition(at, path, symbol);
        List<CodeReference> toReturn = shown(at, declared);

        List<? extends Location> now = definition(at, path, symbol);
        if (now.equals(declared)) {
            return answer(at, toReturn);
        }
        return answer(at, shown(at, now));
    }
    /**
     * The declarations of a name the file does not hold, as code in the file would see it (codiqo-jdtls-extension's
     * DeclarationsByName). An agent that has read a class goes on from what it read, to the library class it extends or
     * to another of its members, whose names no file of the repository writes, so that refused as not in the file these
     * made up most of the questions about a definition left without an answer.
     *
     * @param refused why the file could not answer, which stands when nothing has that name either: it can name the
     *        form the line writes the symbol in
     */
    private CodeAnswer declaredByName(String path, String name, IllegalArgumentException refused) throws IOException {
        String uri = uriOf(fileOf(path));
        NamedDeclarations found = await(jdt.declarationsNamed(uri, name));
        if (Objects.isNull(found)) {
            throw refused;
        }
        if (found.getDeclarations().isEmpty()) {
            throw new IllegalArgumentException(refused.getMessage() + ". " + undeclared(name, found), refused);
        }

        List<CodeReference> toReturn = shownByName(found.getDeclarations());
        NamedDeclarations now = await(jdt.declarationsNamed(uri, name));
        if (now.equals(found)) {
            return CodeAnswer.byName(toReturn);
        }
        return CodeAnswer.byName(shownByName(now.getDeclarations()));
    }
    private static String undeclared(String name, NamedDeclarations found) {
        List<String> types = found.getTypes();
        if (CollectionUtils.isNotEmpty(found.getMissing())) {
            return "It may be declared in " + named(found.getMissing()) + ", which the classpath of the file's module does not have: grep the repository for it instead";
        }
        if (types.isEmpty()) {
            return "Looked for by its name, no type on the classpath of the file's module has it either; a member is found as `Type.member`";
        }

        if (found.isAmbiguous()) {
            return named(types) + " fit that name: write out the full name of the type you mean";
        }
        return "Looked for by its name, `" + nameOf(name) + "` is neither written in " + named(types) + " nor inherited from a type it extends or implements:"
                + " it does not exist there, or a tool such as Lombok or the compiler generates it";
    }
    private static String named(List<String> types) {
        String toReturn = types.stream().limit(MAX_TYPES_NAMED).map(type -> "`" + type + "`").collect(Collectors.joining(", "));
        if (types.size() > MAX_TYPES_NAMED) {
            return toReturn + " and " + (types.size() - MAX_TYPES_NAMED) + " more";
        }
        return toReturn;
    }
    /** many overloads are shown with less code each, since OpenCode cuts a tool's output that is too long */
    private List<CodeReference> shownByName(List<NamedDeclarations.Declaration> found) throws IOException {
        Map<String, List<String>> read = Maps.newHashMap();
        Set<DeclarationPlace> places = Sets.newLinkedHashSet();
        for (NamedDeclarations.Declaration declaration : found) {
            places.addAll(placesOf(declaration, read));
        }

        if (places.isEmpty()) {
            throw new IllegalArgumentException("It is declared in " + place(found.iterator().next().getUri())
                    + ", whose source is not Java and does not declare it by that name: the compiler of that language generates or renames it");
        }

        int after = places.size() > MAX_SHOWN_WHOLE ? OVERLOAD_LINES_AFTER : DEFINITION_LINES_AFTER;
        List<CodeReference> toReturn = Lists.newArrayList();
        for (DeclarationPlace place : places) {
            toReturn.add(reference(place.getUri(), place.getLine(), StringUtils.EMPTY, DEFINITION_LINES_BEFORE, after, read).withNote(place.getNote()));
        }
        return toReturn;
    }
    /**
     * The server knows the line in a class with Java source. A class compiled from another language is searched as text,
     * and one without any source is placed by its outline, as a definition's is (see {@link #declaredLines(Location, Location)}).
     */
    private List<DeclarationPlace> placesOf(NamedDeclarations.Declaration declaration, Map<String, List<String>> read) throws IOException {
        String uri = declaration.getUri();
        if (declaration.hasLine()) {
            return List.of(new DeclarationPlace(uri, declaration.getLine(), StringUtils.EMPTY));
        }

        String type = classFile(uri);
        Optional<String> nonJavaSource = declaration.getNonJavaSource();
        if (nonJavaSource.isPresent()) {
            SourceTextDeclarations text = new SourceTextDeclarations(nonJavaSource.get(), lines(uri, read));
            SourceTextDeclarations.Found found = declaration.getMember().map(member -> text.find(type, member, declaration.getCodeLine())).orElseGet(() -> text.find(type));
            String note = found.isExact() ? StringUtils.EMPTY : notWritten(declaration.getMember().orElse(type));
            return found.getLines().stream().map(line -> new DeclarationPlace(uri, line, note)).toList();
        }

        LibraryOutline outline = new LibraryOutline(CollectionUtils.emptyIfNull(await(jdt.documentSymbol(uri))));
        List<Integer> lines = declaration.getMember().map(member -> outline.linesNamed(type, member)).orElseGet(() -> outline.linesOf(type));
        if (lines.isEmpty()) {
            return List.of(new DeclarationPlace(uri, CLASS_START.getStart().getLine(), StringUtils.EMPTY));
        }
        return lines.stream().map(line -> new DeclarationPlace(uri, line, StringUtils.EMPTY)).toList();
    }
    private static String notWritten(String name) {
        return "no declaration of `" + name + "` was found in the source, so this is the class around it: the name can be a parameter of the class's"
                + " constructor, generated by the compiler, or written in a way this search does not recognise";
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
     * The declarations the name at the position resolves to, before anything is searched from it. One whose source is not
     * Java is given at its class's start, as jdt.ls gives one without sources: jdt.ls's own definition request can fail
     * on such a source, so it is not sent.
     */
    private List<? extends Location> declarations(Location at, String path, String symbol) throws IOException {
        List<NamedDeclarations.Declaration> nonJava = await(jdt.nonJavaDeclarations(at)).getDeclarations();
        if (nonJava.isEmpty()) {
            return definition(at, path, symbol);
        }
        return nonJava.stream().map(declaration -> new Location(declaration.getUri(), CLASS_START)).toList();
    }
    /**
     * jdt.ls's own answer, for a name whose declaration is known not to come from a source in another language. It finds
     * nothing from a name the compiler could not resolve (a type missing from the classpath, a module the import left
     * out), and a search from there would tell the agent that nothing calls or implements code it could not look at.
     */
    private List<? extends Location> definition(Location at, String path, String symbol) throws IOException {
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
        String uri = uriOf(file);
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
    /** the file as jdt.ls names it, under the work tree it was initialized with */
    private String uriOf(Path file) throws IOException {
        return workTree.resolve(workTree.toRealPath().relativize(file)).toUri().toString();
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
    private static IllegalArgumentException noCallerFound(Location at, String path, String symbol, String advice) {
        return new IllegalArgumentException("the language server finds no caller of `" + symbol + "` from line " + (at.getRange().getStart().getLine() + 1) + " of " + path
                + ", where it can miss callers: " + advice);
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

    /** Where a declaration is shown, with what to say of it when the source does not write it there. */
    private static final class DeclarationPlace extends ImmutableTriple<String, Integer, String> {
        private DeclarationPlace(String uri, int line, String note) {
            super(uri, line, note);
        }
        private String getUri() {
            return getLeft();
        }
        private int getLine() {
            return getMiddle();
        }
        private String getNote() {
            return getRight();
        }
    }
}
