package io.codiqo.core.java;

import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ClassUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.util.Ranges;

import com.google.common.collect.ListMultimap;
import com.google.common.collect.MultimapBuilder;

/**
 * Where a library's class without a source jar declares its types and members, read from jdt.ls's outline of it
 * ({@code textDocument/documentSymbol}). jdt.ls decompiles such a class and answers every definition in it with the start
 * of the class, while the outline is read from the decompiled text and places every declaration: a member is the one with
 * its signature ({@link JavaSignatures#comparable}) inside its type.
 *
 * <p>
 * jdt.ls can look for the member in that text itself ({@code java.references.includeDecompiledSources}), but by name and
 * parameters alone: it misses a method with a type variable or a nested type among its parameters, which the class file
 * and the text spell differently, and takes a nested type's method for the one of the class around it, so that Guava's
 * {@code Splitter.split(CharSequence)} is answered with {@code Splitter.MapSplitter}'s.
 */
public class LibraryOutline {
    /** by the binary name without its package, {@code Vault$Left} */
    private final ListMultimap<String, DocumentSymbol> types = MultimapBuilder.hashKeys().arrayListValues().build();

    /** jdt.ls lists a decompiled class's types side by side, so the types around one are those whose range holds it */
    public LibraryOutline(Collection<DocumentSymbol> outline) {
        for (DocumentSymbol type : outline) {
            String binaryName = outline.stream()
                    .filter(around -> Ranges.containsPosition(around.getRange(), type.getSelectionRange().getStart()))
                    .map(DocumentSymbol::getName)
                    .collect(Collectors.joining(ClassUtils.INNER_CLASS_SEPARATOR));
            types.put(binaryName, type);
        }
    }
    /** the lines, counted from 0, that declare the type of that binary name without its package */
    public List<Integer> linesOf(String type) {
        return lines(types.get(type).stream());
    }
    /**
     * The lines, counted from 0, that declare the type's member of that signature. A member the text does not write (a
     * record's accessor, an enum's {@code values()}) or writes with other parameters (an inner class's constructor, which
     * takes the outer instance in the class file) is declared by the type's own line. Overloads whose parameter types
     * share their simple names read the same here, and all of them are given rather than one guessed.
     */
    public List<Integer> linesOf(String type, String member) {
        String signature = comparable(member);
        List<Integer> toReturn = lines(types.get(type).stream()
                .flatMap(declaring -> CollectionUtils.emptyIfNull(declaring.getChildren()).stream())
                .filter(declared -> signature.equals(comparable(declared.getName()))));
        if (toReturn.isEmpty()) {
            return linesOf(type);
        }
        return toReturn;
    }
    /**
     * The lines, counted from 0, that declare the type's members of that name, every overload of a method; the type's own
     * when the text declares none, as for a record's accessor
     */
    public List<Integer> linesNamed(String type, String member) {
        List<Integer> toReturn = lines(types.get(type).stream()
                .flatMap(declaring -> CollectionUtils.emptyIfNull(declaring.getChildren()).stream())
                .filter(declared -> member.equals(StringUtils.substringBefore(declared.getName(), "("))));
        if (toReturn.isEmpty()) {
            return linesOf(type);
        }
        return toReturn;
    }
    private static List<Integer> lines(Stream<DocumentSymbol> declarations) {
        return declarations.map(declared -> declared.getSelectionRange().getStart().getLine()).distinct().toList();
    }
    private static String comparable(String signature) {
        return JavaSignatures.comparable(signature, StringUtils.EMPTY);
    }
}
