package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.IntStream;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;

class ReflowedLinesTest {
    @Test
    void aWrappedCallIsLayout() {
        assertLayout(List.of("save(first, second, third)"), List.of("save(", "  first,", "  second,", "  third,", ")"));
    }
    @Test
    void theOtherQuoteAndADroppedSemicolonAreLayout() {
        assertLayout(List.of("const a = 'x'"), List.of("const a = \"x\";"));
    }
    @Test
    void aWrappedTypeIsLayoutWithItsSeparators() {
        assertLayout(List.of("type Size = { width: number; height: number }"), List.of("type Size = {", "  width: number;", "  height: number;", "}"));
    }
    @Test
    void anotherLineEndingIsLayoutInsideATextToo() {
        assertLayout(List.of("<p>Don't stop\r"), List.of("<p>Don't stop"));
    }
    @Test
    void ofAnElementWrappedInParenthesesOnlyItsOwnLineIsLayout() {
        assertWork(List.of("return <Tile size={4} />"), List.of("return (", "  <Tile size={4} />", ")"), List.of(1));
        assertWork(List.of("{open && <Tile size={4} />}"), List.of("{open && (", "  <Tile size={4} />", ")}"), List.of(1));
    }
    @Test
    void aCopyHasTheSameTokensInAnotherLayout() {
        assertSameTokens(List.of("save('first', second)"), List.of("save(", "  \"first\",", "  second,", ");"));
        assertSameTokens(List.of("type Size = { width: number; height: number }"), List.of("type Size = {", "  width: number", "  height: number", "}"));
        assertSameTokens(List.of("return <Tile size={4} />"), List.of("return (", "  <Tile size={4} />", ")"));
        assertSameTokens(List.of("rows.map(row => row.id)"), List.of("rows.map((row) => row.id)"));
    }
    @Test
    void anAttributeThatMadeTheTagWrapIsTheOnlyWork() {
        ReflowedLines found = ReflowedLines.of(List.of("<Tile size={4}>"), List.of("<Tile", "  size={4}", "  label='x'", ">"));

        assertEquals(List.of(), found.getDeleted(), "the split line pairs with the new attribute as one modified line");
        assertEquals(List.of(0, 1, 3), found.getAdded());
    }
    @Test
    void anArgumentThatMadeTheCallWrapIsTheOnlyWork() {
        assertWork(List.of("expect(title).toBe('short')"), List.of("expect(title).toBe(", "  'a text too long for the line'", ")"), List.of(0, 2));
        assertWork(List.of("open(first, second)"), List.of("open(", "  first,", "  third,", ")"), List.of(0, 1, 3));
    }
    @Test
    void anArgumentAddedInPlaceIsWorkOnBothSides() {
        assertWork(List.of("open(a)"), List.of("open(a, b)"));
        assertWork(List.of("open(a, b)"), List.of("open(a)"));
    }
    @Test
    void aChangedValueIsWork() {
        assertWork(List.of("const a = 'x'"), List.of("const a = 'y'"));
        assertWork(List.of("if (a < 1) {"), List.of("if (a <= 1) {"));
        assertWork(List.of("if (ready) {"), List.of("if (!ready) {"));
    }
    @Test
    void parenthesesThatGroupAreWork() {
        assertWork(List.of("total = a * b + c"), List.of("total = a * (b + c)"));
        assertWork(List.of("total = a * b + c"), List.of("total = a * (", "  b + c", ")"), List.of(1));
        assertWork(List.of("ok = a > b || c"), List.of("ok = a > (", "  b || c", ")"), List.of(1));
    }
    /** a comma or semicolon is a formatter's only at the end of a line */
    @Test
    void aSeparatorWithinALineIsWork() {
        assertWork(List.of("clamp(x, -limit)"), List.of("clamp(x - limit)"));
        assertWork(List.of("get(rows, [0])"), List.of("get(rows[0])"));
        assertWork(List.of("if (done) return; next()"), List.of("if (done) return next()"));
    }
    @Test
    void anElementAddedToAListIsTheOnlyWork() {
        ReflowedLines found = ReflowedLines.of(List.of("'a',", "'b'"), List.of("\"a\",", "\"b\",", "\"c\","));

        assertEquals(List.of(0, 1), found.getDeleted());
        assertEquals(List.of(0, 1), found.getAdded());
    }
    @Test
    void aChangeAtTheStartOfALineLeavesTheLineAboveAlone() {
        assertWorkBelow("use(b)", "await use(b)");
        assertWorkBelow("use(b)", "apply(b)");
    }
    @Test
    void aLineReplacedByTheStartOfAnotherLeavesTheOthersAlone() {
        ReflowedLines found = ReflowedLines.of(List.of("load('a')", "debugger", "use(b)"), List.of("load(\"a\")", "await use(b)"));

        assertEquals(List.of(0, 2), found.getDeleted());
        assertEquals(List.of(0), found.getAdded());
    }
    @Test
    void aLineRemovedWholeLeavesItsNeighboursAlone() {
        ReflowedLines found = ReflowedLines.of(List.of("first()", "second()", "third('a')"), List.of("first()", "third(\"a\")"));

        assertEquals(List.of(0, 2), found.getDeleted());
        assertEquals(List.of(0, 1), found.getAdded());
    }
    @Test
    void linesOnlyAddedAreWork() {
        assertEquals(List.of(), ReflowedLines.of(List.of(), List.of("first(", "  second()", ")")).getAdded());
    }
    @Test
    void reorderedLinesStayWork() {
        assertWork(List.of("first()", "second()"), List.of("second()", "first()"));
    }
    @Test
    void onlyWhatDiffersCountsTowardsTheLongestBlock() {
        String row = StringUtils.repeat("'a' ", 3_000);

        assertLayout(List.of(row), List.of(row.replace('\'', '"')));
        assertWork(List.of("first()", row, "last()"), List.of("open()", row.replace('\'', '"'), "close()"));
    }
    private static void assertSameTokens(List<String> one, List<String> other) {
        assertEquals(ReflowedLines.tokensOf(one), ReflowedLines.tokensOf(other));
    }
    private static void assertWorkBelow(String before, String after) {
        ReflowedLines found = ReflowedLines.of(List.of("load('a')", before), List.of("load(\"a\")", after));

        assertEquals(List.of(0), found.getDeleted());
        assertEquals(List.of(0), found.getAdded());
    }
    private static void assertLayout(List<String> before, List<String> after) {
        assertEquals(all(before), ReflowedLines.of(before, after).getDeleted());
        assertEquals(all(after), ReflowedLines.of(before, after).getAdded());
        assertEquals(all(after), ReflowedLines.of(after, before).getDeleted(), "joining the lines again is layout too");
        assertEquals(all(before), ReflowedLines.of(after, before).getAdded());
    }
    private static void assertWork(List<String> before, List<String> after) {
        assertWork(before, after, List.of());
    }
    private static void assertWork(List<String> before, List<String> after, List<Integer> layout) {
        assertEquals(List.of(), ReflowedLines.of(before, after).getDeleted());
        assertEquals(layout, ReflowedLines.of(before, after).getAdded());
    }
    private static List<Integer> all(List<String> lines) {
        return IntStream.range(0, lines.size()).boxed().toList();
    }
}
