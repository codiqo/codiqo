package io.codiqo.core.typescript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.util.Fetch;
import tools.jackson.databind.JsonNode;

/**
 * Reads real sources with the real compiler. The Node and TypeScript it runs on are the ones an analysis on this machine
 * already unpacked: a unit test must not download, so a machine that never ran one skips these.
 */
class TypeScriptLanguageSpecTest {
    @TempDir
    private Path root;
    private Sidecar sidecar;

    @BeforeEach
    void start() throws IOException {
        Path unpacked = Fetch.CACHE.resolve("unpacked");
        Path typescript = unpacked.resolve("typescript-" + RunArgs.TYPESCRIPT_VERSION).resolve("package/lib/typescript.js");
        assumeTrue(Files.isDirectory(unpacked) && Files.isRegularFile(typescript), "TypeScript was never downloaded here");
        try (var nodes = Files.list(unpacked)) {
            Path node = nodes.filter(dir -> dir.getFileName().toString().startsWith("node-v" + RunArgs.ANALYSIS_NODE_VERSION)).findFirst().orElseThrow();
            sidecar = new Sidecar(node.resolve(node.getFileName()).resolve("bin/node"), typescript);
        }
    }
    @AfterEach
    void stop() throws IOException {
        if (Objects.nonNull(sidecar)) {
            sidecar.close();
        }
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
    void noCloneSpansTwoUnits() throws IOException {
        JsonNode tokens = sidecar.ask("tokens", Map.of("path", "a.ts", "text", "export const one = () => 1\nexport const two = () => 2\n"));

        List<Integer> starts = IntStream.range(0, tokens.size() / 3).filter(i -> tokens.get(i * 3).asInt() == 2).map(i -> tokens.get(i * 3 + 1).asInt()).boxed().toList();
        assertEquals(List.of(0, 27), starts, "each unit starts with a token equal to no other");
    }
    private List<String> callerNames(Path target, Path... files) throws IOException {
        sidecar.ask("open", Map.of("root", root.toString(), "files", strings(files), "manifests", strings(Stream.of("shared", "web").map(name -> root.resolve(name).resolve("package.json")).filter(Files::exists).toArray(Path[]::new))));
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
}
