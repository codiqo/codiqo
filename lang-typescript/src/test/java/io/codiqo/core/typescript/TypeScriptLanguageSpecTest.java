package io.codiqo.core.typescript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.metrics.CodeBlockMetrics;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.util.Fetch;
import tools.jackson.databind.JsonNode;

/** Reads real sources with the real compiler, on the Node and the TypeScript an analysis downloads. */
class TypeScriptLanguageSpecTest {
    private static Path node;
    private static Path typescript;

    @TempDir
    private Path root;
    private Sidecar sidecar;

    @BeforeAll
    static void download() throws IOException {
        try (Fetch fetch = new Fetch(new RunArgs())) {
            node = TypeScriptLanguageSpec.node(NoopLog.FACTORY, fetch).resolve("bin").resolve("node");
            typescript = TypeScriptLanguageSpec.typescript(NoopLog.FACTORY, fetch);
        }
    }
    @BeforeEach
    void start() throws IOException {
        sidecar = new Sidecar(node, typescript);
    }
    @AfterEach
    void stop() throws IOException {
        sidecar.close();
    }
    @Test
    void aComponentATestAndAMethodAreUnits() throws IOException {
        Map<String, SourceUnit> units = units("cart.tsx", """
                import { memo } from 'react'
                export const LIMIT = 3
                export const Cart = memo(({ items }: Props) => {
                  const save = () => post(items)
                  return items.length > LIMIT ? <Full /> : <button onClick={save}>Save</button>
                })
                class Store {
                  load(id: string, force = false) { return force || cache.has(id) }
                }
                describe('Cart', () => {
                  it('adds an item', () => { expect(add(1)).toBe(1) })
                })
                """);

        assertEquals(List.of("Cart", "Cart.it(\"adds an item\")", "Store.load"), units.keySet().stream().sorted().toList());
        assertEquals(2, units.get("Store.load").getArity());
        assertEquals(2, units.get("Cart").metrics().cyclo());
        assertTrue(units.get("Cart").getUnit().getNameAt() >= 0);
        assertEquals(-1, units.get("Cart.it(\"adds an item\")").getUnit().getNameAt(), "nothing can refer to a test");
    }
    @Test
    void branchesAreCountedByTheirNumberTheirDepthAndTheirPaths() throws IOException {
        Map<String, SourceUnit> units = units("branches.ts", """
                export function walk(rows, open) {
                  if (rows) { open() } else if (open) { rows() } else { return 1 }
                  for (const row of rows) { if (row && open) { continue } }
                  return open ? 1 : 2
                }
                export function pick(kind) {
                  try {
                    switch (kind) {
                      case 'a': return 1
                      case 'b': return 2
                      default: throw new Error(kind)
                    }
                  } catch (error) { return 0 }
                }
                export function scan(rows) {
                  outer: for (const row of rows) {
                    while (row.a || row.b || row.c && row.d) { continue outer }
                  }
                }
                """);

        CodeBlockMetrics walk = units.get("walk").metrics();
        assertEquals(7, walk.cyclo(), "if, else if, for, if, &&, ?: and the function itself");
        assertEquals(8, walk.cognitive(), "the if inside the loop costs 2, each other branch, the else and the && one");
        assertEquals(24, walk.npath(), "3 ways through the first if, 4 through the loop, 2 through the return");

        CodeBlockMetrics pick = units.get("pick").metrics();
        assertEquals(5, pick.cyclo(), "two cases, a throw, a catch and the function itself: a default is no branch");
        assertEquals(2, pick.cognitive(), "a switch costs one however many cases it has");
        assertEquals(4, pick.npath(), "three clauses and the catch");

        CodeBlockMetrics scan = units.get("scan").metrics();
        assertEquals(6, scan.cyclo(), "two loops, three operators and the function itself");
        assertEquals(6, scan.cognitive(), "1 and 2 for the loops, one for each run of one operator, one for the jump to a label");
        assertEquals(6, scan.npath(), "5 through the inner loop with its three operators, one past the labelled loop");
    }
    @Test
    void statementsCallsAndImportedNamesAreCounted() throws IOException {
        CodeBlockMetrics panel = units("panel.tsx", """
                import { memo, useState } from 'react'
                import type { Row } from './row'
                import * as api from './api'
                export const Panel = memo(({ open }: Row) => {
                  const [first, setFirst] = useState(0)
                  const save = () => api.rows.filter(Boolean).map((row) => (row && first) || open)
                  if (first) { save() } else { setFirst(new Date()) }
                  return <Table onSave={save}>{open && <Dialog />}<button type="button" /></Table>
                })
                """).get("Panel").metrics();

        assertEquals(10, panel.ncss(), "the function, its 6 statements, its else and the 2 functions that return an expression");
        assertEquals(4, panel.cognitive(), "the if, its else, the && and the || of save; the && that renders the dialog costs nothing");
        assertEquals(List.of(4, 5, 6, 7, 7, 7, 8, 8), panel.directInvocationLines(), "a chain is one call, a component is one, an element of the page none");
        assertEquals(3, panel.fanOut(), "memo, useState and api: a type is not used when the code runs");
    }
    @Test
    void aLineCanHoldCodeAndAComment() throws IOException {
        CodeBlockMetrics note = units("note.tsx", """
                /** belongs to no unit's lines */
                export function Note() {
                  // a line of its own
                  const link = 'https://example.com' // behind code

                  /* over
                     two lines */
                  return <p>// a text of the page</p>
                }
                """).get("Note").metrics();

        assertEquals(4, note.nonCommentCodeLines());
        assertEquals(4, note.commentLines());
        assertEquals(1, note.declarationCodeLines());
        assertEquals(4, note.bodyCodeLines());
    }
    /** the compiler reads the parts of a JSDoc as nodes, and what follows a link in it as a comment of its own */
    @Test
    void aCommentSignInsideACommentStartsNoOther() throws IOException {
        CodeBlockMetrics open = units("open.ts", """
                export function open() {
                  /**
                   * See {@link save} // the old one
                   * @param {string} // the name
                   * and more
                   */
                  return save
                }
                """).get("open").metrics();

        assertEquals(3, open.nonCommentCodeLines());
        assertEquals(5, open.commentLines());
    }
    @Test
    void aFileThatDoesNotParseIsReportedAndNotRead() throws IOException {
        ReadFile answer = read(write("broken.ts", "export const a = (\n"));

        assertFalse(answer.getError().isEmpty());
        assertTrue(answer.getUnits().isEmpty());
    }
    /** a call hierarchy of calls alone would show no caller of a handler or a component, which is how both are used */
    @Test
    void aUseIsACallAComponentOrAFunctionHandedOnButNoImportExportOrType() throws IOException {
        Path target = write("row.tsx", "export const toRow = (n: number) => { return String(n + 1) }\nexport default toRow\n");
        Path user = write("table.tsx", """
                import { toRow } from './row'
                export { toRow } from './row'
                type Row = ReturnType<typeof toRow>
                export function Table({ rows }) { return rows.map(toRow) }
                export function One() { return toRow(1) }
                """);
        sidecar.ask("open", Map.of("root", root.toString(), "files", List.of(target.toString(), user.toString()), "manifests", strings(write("package.json", "{\"name\": \"table\",}"))));

        ReadUnit unit = read(target).getUnits().iterator().next();
        JsonNode callers = sidecar.ask("callers", Map.of("units", List.of(Map.of("path", target.toString(), "position", unit.getNameAt())))).iterator().next();
        assertEquals(List.of("One", "Table"), callers.valueStream().map(caller -> caller.get("name").asString()).sorted().toList());
    }
    @Test
    void aMentionInACommentIsNoCaller() throws IOException {
        Path target = write("save.ts", "export function save() { return 1 }\n");
        Path first = write("first.ts", "/** see {@link save} */\nimport { save } from './save'\nexport const a = 1\n");
        Path later = write("later.ts", "import { save } from './save'\nexport const a = 1\n/** see {@link save} */\nexport function b() { return 2 }\n");
        Path user = write("user.ts", "import { save } from './save'\nexport function press() { return save() }\n");

        assertEquals(List.of("press"), callerNames(target, target, first, later, user));
    }
    /** a config that only refers to others, one it extends from a workspace package, and one it names without .json */
    @Test
    void anAliasIsFoundThroughReferencesAndSharedConfigs() throws IOException {
        Path target = write("web/src/save.ts", "export function save() { return 1 }\n");
        write("web/package.json", "{\"name\": \"web\"}");
        write("web/tsconfig.json", "{\"files\": [], \"references\": [{\"path\": \"./tsconfig.app.json\"}]}");
        write("web/tsconfig.app.json", "{\"compilerOptions\": {\"paths\": {\"@/*\": [\"./src/*\"]}}}");
        Path user = write("web/src/user.ts", "import { save } from '@/save'\nexport function press() { return save() }\n");
        write("shared/package.json", "{\"name\": \"@acme/config\"}");
        write("shared/base.json", "{\"compilerOptions\": {\"paths\": {\"~/*\": [\"../web/src/*\"]}}}");
        write("admin/tsconfig.json", "{\"extends\": \"@acme/config/base\"}");
        Path other = write("admin/user.ts", "import { save } from '~/save'\nexport function click() { return save() }\n");

        /** the root refers to a package whose aliases are not those of a file outside it */
        write("tsconfig.json", "{\"files\": [], \"references\": [{\"path\": \"./web/tsconfig.app.json\"}]}");
        Path stranger = write("tools/user.ts", "import { save } from '@/save'\nexport function run() { return save() }\n");

        assertEquals(List.of("click", "press"), callerNames(target, target, user, other, stranger));
    }
    @Test
    void anAliasIsFoundInAReferencedConfigOfTheSamePackage() throws IOException {
        Path target = write("web/src/save.ts", "export function save() { return 1 }\n");
        write("web/package.json", "{\"name\": \"web\"}");
        write("web/tsconfig.json", "{\"files\": [], \"references\": [{\"path\": \"./config/tsconfig.app.json\"}]}");
        write("web/config/tsconfig.app.json", "{\"compilerOptions\": {\"paths\": {\"@/*\": [\"../src/*\"]}}}");
        Path user = write("web/src/user.ts", "import { save } from '@/save'\nexport function press() { return save() }\n");

        assertEquals(List.of("press"), callerNames(target, target, user));
    }
    /** JSON leaves U+2028 as it is inside a string, and a Node whose readline ends a line there would cut the request in two */
    @Test
    void aLineSeparatorInsideASourceIsPartOfIt() throws IOException {
        assertFalse(sidecar.ask("tokens", Map.of("path", "a.ts", "text", "export const a = () => 'x\u2028y\u2029z'\n")).isEmpty());
    }
    @Test
    void aReviewersQuestionIsAnsweredByTheCompilerOrRefusedWithWhatToDo() throws IOException {
        write("price.ts", """
                import { round } from 'mathlib'
                export interface Rate { of(n: number): number }
                export class Flat implements Rate { of(n: number) { return round(n) } }
                export const total = (n: number) => { return new Flat().of(n) }
                """);
        write("cart.ts", """
                import { total } from './price'
                // total is in a comment
                export function pay() { return total(2) }
                """);
        write("cart.test.ts", "import { total } from './price'\nit('adds', () => { total(1) })\n");
        write("other.ts", "const total = 3\nexport const same = total\n");
        List<String> files = strings(root.resolve("price.ts"), root.resolve("cart.ts"), root.resolve("cart.test.ts"), root.resolve("other.ts"));
        sidecar.ask("open", Map.of("root", root.toString(), "files", files, "manifests", List.of()));
        CodeNavigation navigation = new TypeScriptNavigation(sidecar, root, file -> TypeScriptLanguageSpec.isTest(root.relativize(file)));

        CodeAnswer callers = navigation.callers("price.ts", 1, "total");
        assertEquals(4, callers.getLine(), "the nearest line that has the name");
        assertEquals(List.of("cart.test.ts:2", "cart.ts:3"), places(callers));
        assertEquals(List.of("cart.ts:3"), places(navigation.references("cart.ts", 3, "total")));
        assertEquals(List.of("price.ts:3"), places(navigation.implementations("price.ts", 2, "Rate")));
        assertEquals(List.of("price.ts:4"), places(navigation.definitions("cart.ts", 3, "total")));

        CodeAnswer named = navigation.definitions("other.ts", 1, "Flat.of");
        assertTrue(named.isByName());
        assertEquals(List.of("price.ts:3"), places(named));

        assertTrue(refusal(() -> navigation.callers("price.ts", 3, "round")).contains("'mathlib'"));
        assertTrue(refusal(() -> navigation.callers("price.ts", 2, "Rate")).contains("find_references"));
        assertTrue(refusal(() -> navigation.callers("cart.ts", 3, "total(2)")).contains("is no name"));
        assertTrue(refusal(() -> navigation.references("cart.ts", 3, "missing")).contains("not written anywhere in cart.ts"));
    }
    @Test
    void onlyAFileThatSharesARunOfTokensIsReadForCopies() throws IOException {
        String body = IntStream.range(0, 20).mapToObj(i -> "  total" + i + " += price * " + i + "\n").collect(Collectors.joining());
        Path changed = write("a.ts", "export function sum(price) {\n" + body + "}\n");
        Path copy = write("b.ts", "const table = [1, 2, 3]\nexport function other(price) {\n" + body + "}\n");
        Path data = write("c.ts", "export const rows = [" + "1, ".repeat(500) + "]\n");
        Path own = write("d.ts", "export function greet(name) { return `hello ${name}` }\n");

        List<String> shared = sidecar.ask("sharing", Map.of("changed", List.of(changed.toString()), "files", strings(changed, copy, data, own), "window", 64), String.class);

        assertEquals(strings(changed, copy), shared);
    }
    /** a clone over two units lies in neither, and a file has no class around them it could be charged to */
    @Test
    void noCloneSpansTwoUnitsAndLiteralsAreAlike() throws IOException {
        JsonNode tokens = sidecar.ask("tokens", Map.of("path", "a.ts", "text", "export const one = () => 'a'\nconst table = [3]\nexport const two = () => 2\n"));

        List<String> images = IntStream.range(0, tokens.size() / 3).mapToObj(i -> tokens.get(i * 3).asString()).toList();
        assertEquals(List.of(
                "a.ts0", "const", "one", "=", "(", ")", "=>", "literal",
                "a.ts47", "const", "two", "=", "(", ")", "=>", "literal"), images, "each unit starts with a token equal to no other");
    }
    private List<String> callerNames(Path target, Path... files) throws IOException {
        Path[] manifests = Stream.of("shared", "web").map(name -> root.resolve(name).resolve("package.json")).filter(Files::exists).toArray(Path[]::new);
        sidecar.ask("open", Map.of("root", root.toString(), "files", strings(files), "manifests", strings(manifests)));
        ReadUnit unit = read(target).getUnits().iterator().next();
        JsonNode callers = sidecar.ask("callers", Map.of("units", List.of(Map.of("path", target.toString(), "position", unit.getNameAt())))).iterator().next();
        return callers.valueStream().map(caller -> caller.path("name").asString("a module")).sorted().toList();
    }
    private static String refusal(Executable question) {
        return assertThrows(IllegalArgumentException.class, question).getMessage();
    }
    private static List<String> places(CodeAnswer answer) {
        return answer.getPlaces().stream().map(place -> place.getPlace() + ":" + place.getLine()).sorted().toList();
    }
    private Map<String, SourceUnit> units(String name, String text) throws IOException {
        Path file = write(name, text);
        return read(file).getUnits().stream().map(unit -> new SourceUnit(file.toFile(), unit, text)).collect(Collectors.toMap(SourceUnit::getSignature, unit -> unit));
    }
    private ReadFile read(Path file) throws IOException {
        return sidecar.ask("units", Map.of("files", List.of(Map.of("path", file.toString()))), ReadFile.class).iterator().next();
    }
    private Path write(String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }
    private static List<String> strings(Path... paths) {
        return Arrays.stream(paths).map(Path::toString).toList();
    }

    private static final class NoopLog implements Log {
        private static final LogFactory FACTORY = _ -> new NoopLog();

        @Override
        public boolean isLoggable(Level level) {
            return false;
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
        }
        @Override
        public int numErrors() {
            return 0;
        }
    }
}
