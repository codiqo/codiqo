package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;
import org.junit.jupiter.api.Test;

/**
 * Outlines as jdt.ls lists a decompiled class: its types side by side, each with its members, {@code Vault} on lines 0 to
 * 30 around the others.
 */
class LibraryOutlineTest {
    private static final DocumentSymbol PACKAGE = symbol("com.lib", SymbolKind.Package, 0, 0);

    @Test
    void theTypesAroundAMemberTellItFromItsNamesake() {
        LibraryOutline outline = new LibraryOutline(List.of(PACKAGE,
                symbol("Vault", SymbolKind.Class, 1, 30, symbol("name(String)", SymbolKind.Method, 2, 3)),
                symbol("Left", SymbolKind.Class, 10, 18),
                symbol("Builder", SymbolKind.Class, 12, 17, symbol("name(String)", SymbolKind.Method, 14, 15)),
                symbol("Right", SymbolKind.Class, 20, 28),
                symbol("Builder", SymbolKind.Class, 22, 27, symbol("name(String)", SymbolKind.Method, 24, 25))));

        assertEquals(List.of(2), outline.linesOf("Vault", "name(String) : Vault<K>"));
        assertEquals(List.of(14), outline.linesOf("Vault$Left$Builder", "name(String) : Builder"));
        assertEquals(List.of(24), outline.linesOf("Vault$Right$Builder", "name(String) : Builder"));
        assertEquals(List.of(22), outline.linesOf("Vault$Right$Builder"));
        assertEquals(List.of(1), outline.linesOf("Vault"));
    }
    /** the class file names a nested type alone and the text with the type around it, and only one of them puts a space after a comma */
    @Test
    void aMethodIsFoundByItsParameterTypesHoweverTheyAreWritten() {
        LibraryOutline outline = new LibraryOutline(List.of(symbol("Vault", SymbolKind.Class, 0, 30,
                symbol("raw(String)", SymbolKind.Method, 1, 2),
                symbol("raw(Map.Entry<String,Integer>)", SymbolKind.Method, 3, 4),
                symbol("map(Function<? super K,? extends T>, K)", SymbolKind.Method, 5, 6))));

        assertEquals(List.of(3), outline.linesOf("Vault", "raw(Entry<String, Integer>) : void"));
        assertEquals(List.of(5), outline.linesOf("Vault", "map(Function<? super K, ? extends T>, K) <T> : T"));
    }
    /** java.util.Date and java.sql.Date read the same without their packages: neither overload is passed off as the one asked about */
    @Test
    void overloadsThatDifferOnlyInAPackageAreBothGiven() {
        LibraryOutline outline = new LibraryOutline(List.of(symbol("Vault", SymbolKind.Class, 0, 30,
                symbol("at(Date)", SymbolKind.Method, 1, 2),
                symbol("at(java.sql.Date)", SymbolKind.Method, 3, 4))));

        assertEquals(List.of(1, 3), outline.linesOf("Vault", "at(Date) : void"));
    }
    /** Kotlin compiles a companion object to a nested class and a field of one name */
    @Test
    void aFieldIsNotTheTypeOfItsName() {
        LibraryOutline outline = new LibraryOutline(List.of(
                symbol("Vault", SymbolKind.Class, 0, 30, symbol("Companion", SymbolKind.Field, 1, 1)),
                symbol("Companion", SymbolKind.Class, 10, 12)));

        assertEquals(List.of(1), outline.linesOf("Vault", "Companion"));
        assertEquals(List.of(10), outline.linesOf("Vault$Companion"));
    }
    @Test
    void aMemberTheTextDoesNotWriteIsDeclaredByItsType() {
        LibraryOutline outline = new LibraryOutline(List.of(
                symbol("Vault", SymbolKind.Class, 0, 30),
                symbol("Coin", SymbolKind.Class, 10, 12, symbol("cents", SymbolKind.Field, 10, 10))));

        assertEquals(List.of(10), outline.linesOf("Vault$Coin", "cents() : int"));
    }
    /** a name alone takes every overload and never the type's own line, since a member the type lacks may be inherited */
    @Test
    void aMemberIsFoundByItsNameAlone() {
        LibraryOutline outline = new LibraryOutline(List.of(symbol("Vault", SymbolKind.Class, 0, 30,
                symbol("put(String)", SymbolKind.Method, 1, 2),
                symbol("putAll(List<String>)", SymbolKind.Method, 3, 4),
                symbol("put(String, int)", SymbolKind.Method, 5, 6),
                symbol("NAME", SymbolKind.Constant, 7, 7))));

        assertEquals(List.of(1, 5), outline.linesNamed("Vault", "put"));
        assertEquals(List.of(7), outline.linesNamed("Vault", "NAME"));
        assertEquals(List.of(), outline.linesNamed("Vault", "copy"));
    }
    /** a source's outline nests its types, where a decompiled class's lists them side by side */
    @Test
    void aNestedTypeOfASourceIsFoundByTheTypesAroundIt() {
        LibraryOutline outline = new LibraryOutline(List.of(symbol("Vault", SymbolKind.Class, 0, 30,
                symbol("Left", SymbolKind.Class, 10, 18,
                        symbol("Builder", SymbolKind.Class, 12, 17, symbol("name(String)", SymbolKind.Method, 14, 15))))));

        assertEquals(List.of(14), outline.linesNamed("Vault$Left$Builder", "name"));
        assertEquals(Optional.of("Vault$Left"), outline.typeAt(new Position(10, 0)));
        assertEquals(Optional.empty(), outline.typeAt(new Position(14, 0)));
    }
    /** jdt.ls lists nothing for a class it could not decompile */
    @Test
    void anEmptyOutlineDeclaresNothing() {
        LibraryOutline outline = new LibraryOutline(List.of());

        assertEquals(List.of(), outline.linesOf("Vault", "put(String) : void"));
        assertEquals(List.of(), outline.linesOf("Vault"));
    }
    private static DocumentSymbol symbol(String name, SymbolKind kind, int from, int to, DocumentSymbol... children) {
        return new DocumentSymbol(name, kind, new Range(new Position(from, 0), new Position(to, 1)), new Range(new Position(from, 0), new Position(from, 1)), StringUtils.EMPTY, List.of(children));
    }
}
