package io.codiqo.core.typescript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import com.google.common.collect.Maps;
import com.google.common.collect.MoreCollectors;

import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.PreviousRevision;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.metrics.CodeBlockMetrics;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeReference;
import io.codiqo.util.Fetch;
import tools.jackson.databind.JsonNode;

/** Reads real sources with the real compiler, on the Node and the TypeScript an analysis downloads. */
class TypeScriptLanguageSpecTest {
    /** where Unicode, and the compiler with it, ends a line as well */
    private static final String LINE_SEPARATOR = Character.toString(Character.codePointOf("LINE SEPARATOR"));
    private static final String PARAGRAPH_SEPARATOR = Character.toString(Character.codePointOf("PARAGRAPH SEPARATOR"));

    @TempDir
    private static Path tools;

    private static Path node;
    private static Path typescript;

    @TempDir
    private Path root;
    private Sidecar sidecar;

    @BeforeAll
    static void download() throws IOException {
        try (Fetch fetch = new Fetch(new RunArgs())) {
            node = Sidecar.node(tools, NoopLog.FACTORY, fetch);
            typescript = Sidecar.typescript(tools, NoopLog.FACTORY, fetch);
        }
    }
    @BeforeEach
    void start() throws IOException {
        sidecar = new Sidecar(Files.createTempDirectory("codiqo-typescript"), node, typescript, new NoopLog());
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
                export function close(rows, open) {
                  try { if (rows) { open() } } catch { return 0 } finally { if (open) { rows() } }
                }
                export function count(rows, open) {
                  for (let i = 0; i < rows && open; i++) { open() }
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
        assertEquals(6, units.get("close").metrics().npath(), "2 ways through the try and one through the catch, each followed by the 2 of the finally");
        assertEquals(3, units.get("count").metrics().npath(), "into the loop, past it, and past it by the second half of its condition");
    }
    @Test
    void aConditionInFrontOfAnElementCostsNothingToFollow() throws IOException {
        CodeBlockMetrics page = units("page.tsx", """
                export function Page({ open, name }) {
                  return <main>{open && <Dialog/>}{open && <p>open</p>}{open && <><Dialog/><p>open</p></>}{open && name}</main>
                }
                """).get("Page").metrics();

        assertEquals(1, page.cognitive(), "only the last one chooses a value");
        assertEquals(5, page.cyclo(), "each of the four is a branch");
    }
    /** which lines a commit pays for: the whole statement when it declares nothing else, so with its export and its name */
    @Test
    void aUnitCoversWhatDeclaresIt() throws IOException {
        Map<String, SourceUnit> units = units("cart.js", """
                export const open = () => 1
                const close = () => 1, toggle = () => 2
                const steps = [() => 1]
                const sum = (() => { const start = 1; return (a) => a + start })()
                class Cart { static { register(Cart) } }
                """);

        assertEquals(Map.of(
                "open", "export const open = () => 1",
                "close", "close = () => 1",
                "toggle", "toggle = () => 2",
                "steps", "() => 1",
                "sum", "return (a) => a + start",
                "Cart.static", "static { register(Cart) }"), Maps.transformValues(units, SourceUnit::getBody));
        assertEquals(1, units.get("Cart.static").metrics().declarationCodeLines());
    }
    /** the handlers of a list, the plugins of a configuration and the hooks given to a call are as much code as a function with a name */
    @Test
    void aFunctionWithoutANameGoesByWhatHoldsIt() throws IOException {
        Map<String, SourceUnit> units = units("setup.ts", """
                export const routes = [
                  { path: '/', load() { return 1 } },
                  http.get('/cart', () => { return 2 }),
                  () => { return 3 },
                  ...pages.map((page) => { return page }),
                ]
                init({ beforeSend(event) { return event } })
                export const { auth } = await createAuth({ callbacks: { session: () => { return 1 } } })
                export const app = new Server().get('/', () => { return 1 }).listen(3000)
                program.command('sync').action(async () => { await sync() }).parse()
                """);

        assertEquals(Set.of("routes", "routes.load", "routes.http.get(\"/cart\")", "routes.pages.map", "init.beforeSend",
                "createAuth.callbacks.session", "app", "program.command.action"), units.keySet());
    }
    @Test
    void anExpressionOfThousandsOfPartsIsRead() throws IOException {
        Map<String, SourceUnit> units = units("page.js", "function page() {\n  return '<html>'\n" + "    + '<p>'\n".repeat(4000) + "}\n"
                + "const routes = () => app" + ".use(1)".repeat(2000) + "\n");

        assertEquals(Set.of("page", "routes"), units.keySet());
    }
    /** a chain can go on after the test it is about, and do its work in more than one function */
    @Test
    void aChainGoesByTheCallThatTakesTheFunctionAndCountsWhatAllItsFunctionsDo() throws IOException {
        Map<String, SourceUnit> units = units("cart.test.js", """
                describe('cart', () => {
                  it('adds', () => { add(1) }).timeout(5000)
                  it('removes', () => { remove(1) }).timeout(5000)
                }).timeout(100)
                load().then((row) => { if (row) { save(row) } }).catch((err) => { report(err) })
                app.get('/cart', (request, next) => { check(request); next() }, (request, reply) => { reply.send(1) })
                """);

        assertEquals(Set.of("cart.it(\"adds\")", "cart.it(\"removes\")", "load.then.catch", "app.get(\"/cart\")"), units.keySet());
        assertEquals(List.of(3), units.get("cart.it(\"removes\")").metrics().directInvocationLines(), "the call of the test itself is no work of it");
        assertEquals(List.of(5, 5, 5), units.get("load.then.catch").metrics().directInvocationLines(), "save, report and the chain that calls them");
        assertEquals(2, units.get("load.then.catch").metrics().cyclo());
        assertEquals(List.of(6, 6, 6, 6), units.get("app.get(\"/cart\")").metrics().directInvocationLines());
    }
    /** (function () { ... })() runs once and where it stands, so its functions are those of the module */
    @Test
    void theFunctionsInsideOneThatIsCalledWhereItStandsAreUnits() throws IOException {
        Map<String, SourceUnit> units = units("cart.js", """
                (function (root, factory) {
                  root.cart = factory()
                })(this, function () {
                  function load() { return 1 }
                  return { load, save() { return 2 } }
                });
                (function () { function first() { return 1 } }).call(this);
                !function () { function second() { return 1 } }();
                const sum = (() => {
                  const round = (a) => { return a }
                  return (a, b) => { return round(a) + round(b) }
                })();
                const bound = function (a) { return a }.bind(this);
                """);

        assertEquals(Set.of("load", "default.save", "first", "second", "sum.round", "sum", "bound"), units.keySet());
        assertEquals(2, units.get("sum").getArity(), "what it returns is what the name stands for");
    }
    @Test
    void aFunctionChosenWhenTheModuleRunsIsAUnit() throws IOException {
        Map<String, SourceUnit> units = units("compat.js", """
                const frame = window.requestAnimationFrame || function (run) { return setTimeout(run, 16) }
                const log = DEBUG ? (text) => { print(text) } : () => {}
                exports = module.exports = function parse(text) { return text }
                exports.cache ??= () => { return {} }
                try {
                  register(() => { return 1 })
                } catch {
                  exports.load = () => { return 2 }
                }
                """);

        assertEquals(Set.of("frame", "log", "module.exports", "exports.cache", "register", "exports.load"), units.keySet());
    }
    @Test
    void aFunctionStaysAUnitBehindWhatOnlyConcernsItsType() throws IOException {
        Map<String, SourceUnit> units = units("handlers.ts", """
                export const one = ((event) => event) as Handler
                export const two = ((event) => event) satisfies Handler
                export const three = ((event) => event)!
                export const four = <Handler>((event) => event)
                """);

        assertEquals(Set.of("one", "two", "three", "four"), units.keySet());
    }
    @Test
    void aGetterAndASetterOfOneNameAreTwoUnits() throws IOException {
        Map<String, SourceUnit> units = units("store.ts", """
                export const store = { get size() { return 1 }, set size(value) { keep(value) } }
                export class Cart { get size() { return 1 } set size(value) { keep(value) } }
                """);

        assertEquals(Set.of("store.get size", "store.set size", "Cart.get size", "Cart.set size"), units.keySet());
    }
    @Test
    void aFunctionInsideANamespaceIsAUnit() throws IOException {
        Map<String, SourceUnit> units = units("names.ts", """
                namespace A { export function plain() { return 1 } }
                namespace A.B.C { export function deep() { return 2 } }
                """);

        assertEquals(Set.of("A.plain", "A.B.C.deep"), units.keySet());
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
    void aRequiredNameIsImportedToo() throws IOException {
        CodeBlockMetrics run = units("run.ts", """
                import client = require('./client')
                import type { Order } from './order'
                const fs = require('node:fs')
                const { join, sep: separator } = require('node:path')
                const table = { fs: 1 }
                export function run(order: Order) { return client.send(fs.readFileSync(join(separator, table)), order) }
                """).get("run").metrics();

        assertEquals(4, run.fanOut(), "client, fs, join and separator");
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
    /** the compiler takes what stands after extends for a type, and mixin<Shop> as well */
    @Test
    void aFunctionCalledForWhatAClassExtendsIsUsed() throws IOException {
        Path mixin = write("mixin.ts", "export function mixin<T>(base: T) { return base }\n");
        Path late = write("late.ts", "import { mixin } from './mixin'\nexport class Late extends mixin(Object) {}\n");
        Path wide = write("wide.ts", "import { mixin } from './mixin'\nexport const wide = () => { return [Object].map(mixin<ObjectConstructor>) }\n");

        assertEquals(List.of("a module", "wide"), callerNames(mixin, mixin, late, wide));
    }
    /** each signature of a constructor is a declaration of it, and what the compiler looks it up by stands after protected */
    @Test
    void aConstructorIsCalledBySuperToo() throws IOException {
        Path shop = write("shop.ts", """
                export class Shop {
                  protected constructor(id: string)
                  protected constructor(id: number)
                  protected constructor(public id: any) {}
                  static open() { return new Shop(1) }
                }
                """);
        Path late = write("late.ts", "import { Shop } from './shop'\nexport class Late extends Shop { constructor() { super(2) } }\n");

        assertEquals(List.of("constructor", "open"), callerNames(shop, shop, late));
        assertEquals(List.of("late.ts:2", "shop.ts:5"), places(navigation("shop.ts", "late.ts").callers("shop.ts", 5, "Shop")));
    }
    /** each is written with something else in front of its name, whose uses are not the function's */
    @Test
    void aUnitIsLookedUpByItsOwnName() throws IOException {
        Path arrow = write("arrow.ts", "export default () => { return 1 }\n");
        Path card = write("card.tsx", "import { memo } from 'react'\nexport default memo(() => { return 1 })\n");
        Path store = write("store.ts", "export class Store { ['save']() { return 1 } }\n");
        Path list = write("list.js", "List.load = () => { return 1 }\nexport function List() { return 2 }\n");
        Path grid = write("grid.js", "Grid['load'] = () => { return 1 }\nexport function Grid() { return 2 }\n");
        Path table = write("table.js", "Table[key] = () => { return 1 }\nexport function Table() { return 2 }\n");
        Path whole = write("whole.js", "module.exports = function print() { return 1 }\n");
        Path user = write("user.tsx", """
                import run from './arrow'
                import Card from './card'
                import { Grid } from './grid'
                import { List } from './list'
                import { Store } from './store'
                import { Table } from './table'
                import print from './whole'
                export function press() { return run() }
                export function Page() { return <Card /> }
                export function keep(store: Store) { return store.save() }
                export function open() { return List.load() }
                export function fill() { return Grid.load() }
                export function draw() { return List() + Grid() + Table() }
                export function show() { return print() }
                """);
        Path[] files = { arrow, card, store, list, grid, table, whole, user };

        assertEquals(List.of("press"), callerNames(arrow, files));
        assertEquals(List.of("Page"), callerNames(card, files));
        assertEquals(List.of("keep"), callerNames(store, files));
        assertEquals(List.of("open"), callerNames(list, files));
        assertEquals(List.of("fill"), callerNames(grid, files));
        assertEquals(List.of("show"), callerNames(whole, files));
        assertEquals(-1, read(table).getUnits().iterator().next().getNameAt(), "a name only known when it runs is nowhere to be looked up");
        assertEquals("save", read(store).getUnits().iterator().next().getName());
    }
    /** the compiler lists a require used where it stands by module.exports, and the uses of what one is bound to by the function's own name */
    @Test
    void aFunctionThatIsAllAModuleExportsIsFoundByBothItsNames() throws IOException {
        Path routes = write("routes.js", "module.exports = function routes(app) { return app ? routes() : 1 }\n");
        Path server = write("server.js", """
                const routes = require('./routes')
                function start() { return routes(1) }
                function reload() { return require('./routes')(2) }
                """);

        assertEquals(List.of("a module", "reload", "start"), callerNames(routes, routes, server), "the require of the first line too, as that of a function without a name");

        write("health.js", "module.exports = (app) => app\n");
        write("tools.js", "module.exports = { stop() { return 1 } }\n");
        write("main.js", "const health = require('./health')\nconst tools = require('./tools')\nhealth(1)\ntools.stop()\n");
        CodeNavigation navigation = navigation("routes.js", "server.js", "health.js", "tools.js", "main.js");
        assertEquals(List.of("server.js:1", "server.js:2", "server.js:3"), places(navigation.callers("routes.js", 1, "routes")));
        assertEquals(List.of("main.js:1"), places(navigation.callers("main.js", 3, "health")),
                "the compiler connects a function without a name with the require alone, and not with the call of what that is bound to");
        assertEquals(List.of("main.js:1", "main.js:3"), places(navigation.references("main.js", 3, "health")), "nor is it a use where it is declared");
        assertEquals(List.of("main.js:2"), places(navigation.callers("main.js", 4, "tools")));
        assertEquals(List.of("main.js:2", "main.js:4"), places(navigation.references("main.js", 4, "tools")));
    }
    /** the compiler does not lead from the second name to the function, so nothing else tells that it is used */
    @Test
    void aSecondNameGivenToAFunctionIsAUse() throws IOException {
        Path tools = write("tools.ts", "export namespace Tools { export function sum() { return 1 } }\n");
        Path user = write("user.ts", "import { Tools } from './tools'\nimport sum = Tools.sum\nexport function pay() { return sum() }\n");

        assertEquals(List.of("a module"), callerNames(tools, tools, user));
        assertEquals(List.of("user.ts:2"), places(navigation("tools.ts", "user.ts").callers("user.ts", 3, "sum")));
    }
    /** the compiler lists the directive for what the file exports as a whole, and no name stands there */
    @Test
    void aReferenceDirectiveIsNoCaller() throws IOException {
        Path whole = write("whole.js", "module.exports = () => 1\n");
        Path types = write("types.d.ts", "/// <reference path=\"./whole.js\" />\n");

        assertEquals(List.of(), callerNames(whole, whole, types));
    }
    /** two scripts give a global the same member, and the compiler lists either place among the uses of both */
    @Test
    void theAssignmentThatMakesAMemberIsNoCaller() throws IOException {
        Path make = write("make.js", "target.lint = () => { return 1 }\n");
        Path copy = write("copy.js", "target.lint = () => { return 2 }\ntarget.all = () => { return target.lint() }\n");

        assertEquals(List.of("target.all"), callerNames(make, make, copy));
    }
    /** the name leads to what the function returns that is called there */
    @Test
    void aFunctionMadeBehindAConditionHasItsCallers() throws IOException {
        Path sum = write("sum.js", "export const sum = globalThis.sum ?? (() => { const start = 1; return (a) => a + start })()\n");
        Path user = write("use.js", "import { sum } from './sum'\nexport function press() { return sum(1) }\n");

        assertEquals(List.of("press"), callerNames(sum, sum, user));
    }
    /** the compiler lists what a method implements, what overrides it and what implements the same, TypeScript's library included */
    @Test
    void aDeclarationOfTheSameMemberIsNoCaller() throws IOException {
        Path store = write("store.ts", """
                export class DbStore implements Store { save() { return 1 } }
                export interface Store { save(): number }
                export class CachedStore extends DbStore { save() { return super.save() + 1 } }
                export const memory: Store = { save: () => 2 }
                export class LoudStore extends DbStore { ['save']() { return 3 } }
                """);
        Path user = write("user.ts", "import { Store } from './store'\nexport function press(store: Store) { return store.save() }\n");
        Path failure = write("failure.ts", "export class Failure extends Error { toString() { return 'failed' } }\n");

        assertEquals(List.of("press", "save"), callerNames(store, store, user), "the second is the call of super.save()");
        assertEquals(List.of(), callerNames(failure, failure));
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
    /**
     * As in an editor: what checks the tests or the build scripts of a package has other aliases than its sources. The
     * first config names no files, which makes it list them all, and still leaves them to those it refers to.
     */
    @Test
    void anAliasIsThatOfTheConfigThatCompilesTheFile() throws IOException {
        Path target = write("web/src/api/save.ts", "export function save() { return 1 }\n");
        Path mock = write("web/mocks/api/save.ts", "export function save() { return 2 }\n");
        Path script = write("web/scripts/shared.ts", "export function save() { return 3 }\n");
        Path shared = write("shared/index.ts", "export function save() { return 4 }\n");
        write("shared/package.json", "{\"name\": \"shared\"}");
        write("web/package.json", "{\"name\": \"web\"}");
        write("web/tsconfig.json", """
                {"references": [{"path": "./tsconfig.node.json"}, {"path": "./config/tsconfig.app.json"}, {"path": "./tsconfig.test.json"}]}
                """);
        write("web/tsconfig.node.json", "{\"include\": [\"vite.config.ts\"], \"compilerOptions\": {\"baseUrl\": \"scripts\"}}");
        write("web/config/tsconfig.app.json", "{\"include\": [\"../src\"], \"compilerOptions\": {\"paths\": {\"@/*\": [\"../src/*\"]}}}");
        write("web/tsconfig.test.json", "{\"include\": [\"tests\"], \"compilerOptions\": {\"paths\": {\"@/*\": [\"./src/*\"], \"@/api/*\": [\"./mocks/api/*\"]}}}");
        Path user = write("web/src/user.ts", """
                import { save } from '@/api/save'
                import { save as other } from 'shared'
                export function press() { return save() }
                export function click() { return other() }
                """);
        Path test = write("web/tests/user.test.ts", "import { save } from '@/api/save'\nexport function check() { return save() }\n");
        Path[] files = { target, mock, script, shared, user, test };

        assertEquals(List.of("press"), callerNames(target, files));
        assertEquals(List.of("check"), callerNames(mock, files));
        assertEquals(List.of("click"), callerNames(shared, files));
        assertEquals(List.of(), callerNames(script, files));
    }
    /** a test that the build leaves out runs with the aliases of the project all the same */
    @Test
    void aFileThatNoConfigListsHasTheAliasesOfAll() throws IOException {
        Path target = write("web/src/save.ts", "export function save() { return 1 }\n");
        Path test = write("web/src/save.test.ts", "import { save } from '@/save'\nexport function check() { return save() }\n");
        write("web/package.json", "{\"name\": \"web\"}");
        write("web/tsconfig.node.json", "{\"include\": [\"vite.config.ts\"], \"compilerOptions\": {\"baseUrl\": \".\"}}");
        String app = "\"compilerOptions\": {\"paths\": {\"@/*\": [\"./src/*\"]}}, \"exclude\": [\"**/*.test.ts\"]";

        write("web/tsconfig.json", "{" + app + ", \"references\": [{\"path\": \"./tsconfig.node.json\"}]}");
        assertEquals(List.of("check"), callerNames(target, target, test));

        write("web/tsconfig.app.json", "{" + app + "}");
        write("web/tsconfig.json", "{\"files\": [], \"references\": [{\"path\": \"./tsconfig.node.json\"}, {\"path\": \"./tsconfig.app.json\"}]}");
        assertEquals(List.of("check"), callerNames(target, target, test));
    }
    /** which leaves out what has the wrong type, and lets a shared config name the directory of the one that extends it */
    @Test
    void aConfigIsReadAsTypeScriptReadsIt() throws IOException {
        Path target = write("web/src/save.ts", "export function save() { return 1 }\n");
        write("base.json", "{\"compilerOptions\": {\"paths\": {\"@/*\": [\"${configDir}/src/*\"], \"~/*\": \"./src/*\", \"#/*\": [null]}}}");
        write("web/tsconfig.json", "{\"extends\": [null, \"../base.json\"], \"references\": [{\"path\": 1}]}");
        Path user = write("web/src/user.ts", "import { save } from '@/save'\nexport function press() { return save() }\n");

        assertEquals(List.of("press"), callerNames(target, target, user));
    }
    /** an alias is written relative to it as well, whichever config of the chain sets it */
    @Test
    void anImportIsFoundBelowTheBaseUrl() throws IOException {
        Path target = write("web/src/util/save.ts", "export function save() { return 1 }\n");
        write("web/package.json", "{\"name\": \"web\"}");
        write("web/base.json", "{\"compilerOptions\": {\"baseUrl\": \"src\"}}");
        write("web/tsconfig.json", "{\"extends\": \"./base.json\", \"compilerOptions\": {\"paths\": {\"@/*\": [\"util/*\"]}}}");
        Path user = write("web/src/user.ts", "import { save } from 'util/save'\nexport function press() { return save() }\n");
        Path other = write("web/src/other.ts", "import { save } from '@/save'\nexport function click() { return save() }\n");

        assertEquals(List.of("click", "press"), callerNames(target, target, user, other));

        Path local = write("web/src/chart/index.ts", "export function draw() { return 1 }\n");
        Path page = write("web/src/page.ts", "import { draw } from 'chart.js'\nexport function show() { return draw() }\n");
        assertEquals(List.of(), callerNames(local, local, page), "a package of that name, and not the project's own directory");
    }
    /**
     * A manifest names what a build writes, which a checkout does not have. A bundler may name that after a directory, and
     * dist/client can hold what is built for browsers as well as what lies in src/client.
     */
    @Test
    void anImportOfAPackageLeadsToItsSources() throws IOException {
        Path button = write("shared/src/inputs/button/index.ts", "export function press() { return 1 }\n");
        Path client = write("shared/src/client/start.ts", "export function start() { return 1 }\n");
        write("shared/package.json", """
                {"name": "@acme/ui", "exports": {
                  "./button": {"types": "./dist/types/inputs/button.d.ts", "import": "./dist/esm/inputs/button.js"},
                  "./client": "./dist/client/start.js"
                }}
                """);
        Path user = write("web/user.ts", """
                import { press } from '@acme/ui/button'
                import { start } from '@acme/ui/client'
                export function page() { return press() }
                export function main() { return start() }
                """);

        assertEquals(List.of("page"), callerNames(button, button, client, user));
        assertEquals(List.of("main"), callerNames(client, button, client, user));
    }
    /** dist/types/start.d.ts and dist/esm/start.js are both built from src/start.ts */
    @Test
    void whatABuildCallsAPartOfItsOutputIsNoDirectoryOfTheSources() throws IOException {
        Path target = write("shared/src/start.ts", "export function start() { return 1 }\n");
        Path user = write("web/user.ts", "import { start } from '@acme/ui'\nexport function page() { return start() }\n");

        for (String output : List.of("dist", "build", "lib", "out")) {
            for (String part : List.of(StringUtils.EMPTY, "types/", "esm/", "cjs/", "client/", "server/")) {
                String built = output + "/" + part + "start.js";
                write("shared/package.json", "{\"name\": \"@acme/ui\", \"exports\": \"./" + built + "\"}");
                assertEquals(List.of("page"), callerNames(target, target, user), built);
            }
        }
    }
    @Test
    void anEntryWithoutASubpathIsThePackagesOwn() throws IOException {
        Path target = write("shared/src/start.ts", "export function start() { return 1 }\n");
        Path user = write("web/user.ts", "import { start } from '@acme/ui'\nexport function page() { return start() }\n");

        List<String> manifests = """
                {"name": "@acme/ui", "exports": "./src/start.ts"}
                {"name": "@acme/ui", "exports": ["./src/start.ts"]}
                {"name": "@acme/ui", "exports": {"import": "./src/start.ts"}}
                {"name": "@acme/ui", "exports": {".": "./src/start.ts"}}
                """.lines().toList();
        for (String manifest : manifests) {
            write("shared/package.json", manifest);
            assertEquals(List.of("page"), callerNames(target, target, user), manifest);
        }
    }
    /** a package of plain JavaScript has its types written beside it, and names them first */
    @Test
    void aSourceIsTakenBeforeItsDeclarations() throws IOException {
        Path target = write("shared/lib/api.js", "exports.load = () => { return 1 }\n");
        Path types = write("shared/lib/types/index.d.ts", "export function load(): number\n");
        write("shared/package.json", "{\"name\": \"@acme/api\", \"exports\": {\".\": {\"types\": \"./lib/types/index.d.ts\", \"default\": \"./lib/api.js\"}}}");
        Path user = write("web/user.ts", "import { load } from '@acme/api'\nexport function press() { return load() }\n");

        assertEquals(List.of("press"), callerNames(target, target, types, user));
    }
    /** a manifest gives names of its own to the package's sources and to other packages */
    @Test
    void anImportOfANameFromTheManifestIsFound() throws IOException {
        Path target = write("web/src/lib/save.ts", "export function save() { return 1 }\n");
        Path shared = write("shared/src/index.ts", "export function send() { return 1 }\n");
        write("shared/package.json", "{\"name\": \"@acme/api\"}");
        write("web/package.json", "{\"imports\": {\"#lib/*\": {\"node\": \"./dist/lib/*.js\"}, \"#api\": \"@acme/api\"}}");
        Path user = write("web/src/pages/user.ts", """
                import { send } from '#api'
                import { save } from '#lib/save'
                export function press() { return save() }
                export function click() { return send() }
                """);

        assertEquals(List.of("press"), callerNames(target, target, shared, user));
        assertEquals(List.of("click"), callerNames(shared, target, shared, user));
    }
    /** a fixture or a template often has the name of the package it stands for */
    @Test
    void ofTwoPackagesWithOneNameTheOneNearerToTheRootIsMeant() throws IOException {
        Path target = write("shared/src/index.ts", "export function save() { return 1 }\n");
        Path fixture = write("web/tests/fixtures/shared/src/index.ts", "export function save() { return 2 }\n");
        write("shared/package.json", "{\"name\": \"@acme/api\"}");
        write("web/tests/fixtures/shared/package.json", "{\"name\": \"@acme/api\"}");
        Path user = write("web/user.ts", "import { save } from '@acme/api'\nexport function press() { return save() }\n");

        assertEquals(List.of("press"), callerNames(target, target, fixture, user));
        assertEquals(List.of(), callerNames(fixture, target, fixture, user));
    }
    /** the root is only what the packages lie in then, and no import means it */
    @Test
    void aPackageMayHaveTheNameOfTheWorkspaceAroundIt() throws IOException {
        Path target = write("packages/core/src/index.ts", "export function save() { return 1 }\n");
        Path aliased = write("web/src/lib/send.ts", "export function send() { return 1 }\n");
        write("package.json", "{\"name\": \"acme\", \"private\": true}");
        write("packages/core/package.json", "{\"name\": \"acme\"}");
        write("packages/core/tsconfig.base.json", "{\"compilerOptions\": {\"paths\": {\"@/*\": [\"../../web/src/*\"]}}}");
        write("web/tsconfig.json", "{\"extends\": \"acme/tsconfig.base.json\"}");
        Path user = write("web/src/user.ts", """
                import { save } from 'acme'
                import { send } from '@/lib/send'
                export function press() { return save() }
                export function click() { return send() }
                """);

        assertEquals(List.of("press"), callerNames(target, target, aliased, user));
        assertEquals(List.of("click"), callerNames(aliased, target, aliased, user));
    }
    /** ./ui is the file if there is one, ./ui/ and .. are only ever directories, and the manifest of one may say where it starts */
    @Test
    void aRelativeImportOfADirectoryIsFound() throws IOException {
        Path file = write("web/ui.ts", "export function draw() { return 1 }\n");
        Path index = write("web/ui/index.ts", "export function draw() { return 2 }\n");
        Path start = write("web/ui/chart/src/start.ts", "export function draw() { return 3 }\n");
        write("web/ui/chart/package.json", "{\"main\": [\"./dist/start.js\"]}");
        Path page = write("web/page.ts", """
                import { draw as one } from './ui'
                import { draw as two } from './ui/'
                import { draw as three } from './ui/chart'
                export function first() { return one() }
                export function second() { return two() }
                export function third() { return three() }
                """);
        Path row = write("web/ui/row.ts", "import { draw } from '.'\nexport function fourth() { return draw() }\n");
        Path cell = write("web/ui/parts/cell.ts", "import { draw } from '..'\nexport function fifth() { return draw() }\n");
        Path[] files = { file, index, start, page, row, cell };

        assertEquals(List.of("first"), callerNames(file, files));
        assertEquals(List.of("fifth", "fourth", "second"), callerNames(index, files));
        assertEquals(List.of("third"), callerNames(start, files));
    }
    /** which JavaScript's own replacement of a star would read as a sign */
    @Test
    void aDollarInTheNameOfAFileIsPartOfIt() throws IOException {
        Path target = write("web/src/$$save.ts", "export function save() { return 1 }\n");
        Path shared = write("shared/src/$$send.ts", "export function send() { return 1 }\n");
        write("web/tsconfig.json", "{\"compilerOptions\": {\"paths\": {\"@/*\": [\"./src/*\"]}}}");
        write("shared/package.json", "{\"name\": \"@acme/api\", \"exports\": {\"./*\": \"./src/*.ts\"}}");
        Path user = write("web/src/user.ts", """
                import { send } from '@acme/api/$$send'
                import { save } from '@/$$save'
                export function press() { return save() }
                export function click() { return send() }
                """);

        assertEquals(List.of("press"), callerNames(target, target, shared, user));
        assertEquals(List.of("click"), callerNames(shared, target, shared, user));
    }
    /** the order a package writes its patterns in means nothing */
    @Test
    void thePatternThatSaysMostIsTaken() throws IOException {
        Path general = write("shared/src/forms/input.ts", "export function press() { return 1 }\n");
        Path specific = write("shared/src/controls/input.ts", "export function press() { return 2 }\n");
        write("shared/package.json", "{\"name\": \"@acme/ui\", \"exports\": {\"./*\": \"./src/*.ts\", \"./forms/*\": \"./src/controls/*.ts\"}}");
        Path user = write("web/user.ts", "import { press } from '@acme/ui/forms/input'\nexport function page() { return press() }\n");

        assertEquals(List.of("page"), callerNames(specific, general, specific, user));
        assertEquals(List.of(), callerNames(general, general, specific, user));
    }
    /** what a package for both kinds of modules has beside its .mjs and its .cjs */
    @Test
    void aDeclarationFileOfEitherKindIsFound() throws IOException {
        write("lib/client.d.mts", "export function send(): number\n");
        write("lib/server.d.cts", "export function serve(): number\n");
        write("use.mts", """
                import { send } from './lib/client.mjs'
                import { serve } from './lib/server.cjs'
                export const press = () => { return send() }
                export const start = () => { return serve() }
                """);
        CodeNavigation navigation = navigation("lib/client.d.mts", "lib/server.d.cts", "use.mts");

        assertEquals(List.of("lib/client.d.mts:1"), places(navigation.definitions("use.mts", 3, "send")));
        assertEquals(List.of("use.mts:4"), places(navigation.callers("lib/server.d.cts", 1, "serve")));
    }
    /** one that a script declares is the package itself for the whole program, which every project of the repository is part of here */
    @Test
    void aStubOfAPackageDoesNotHideItsSources() throws IOException {
        write("shared/package.json", "{\"name\": \"@acme/api\"}");
        write("shared/src/index.ts", "export { save } from './save'\n");
        write("shared/src/save.ts", "export function save(version: string) { return version }\n");
        write("web/globals.d.ts", "declare const VERSION: import('./version').Version\ndeclare module '@acme/api' { export const save: any }\n");
        write("web/user.ts", "import { save } from '@acme/api'\nexport function press() { return save(VERSION) }\n");
        CodeNavigation navigation = navigation("shared/src/index.ts", "shared/src/save.ts", "web/globals.d.ts", "web/user.ts");

        assertEquals(List.of("web/user.ts:2"), places(navigation.callers("shared/src/save.ts", 1, "save")));
        assertEquals(List.of("shared/src/save.ts:1"), places(navigation.definitions("web/user.ts", 2, "save")));
        assertEquals(List.of("web/globals.d.ts:1"), places(navigation.definitions("web/user.ts", 2, "VERSION")));
        String excerpt = navigation.definitions("web/user.ts", 2, "VERSION").getPlaces().iterator().next().getExcerpt();
        assertTrue(excerpt.contains("declare module '@acme/api'"), "an agent is shown the file as it is written");
    }
    /** such a script exports nothing, so the module it declares is all there is of the package */
    @Test
    void aPackageMayBeDeclaredByAScriptOfItsOwn() throws IOException {
        write("shared/package.json", "{\"name\": \"legacy\", \"types\": \"index.d.ts\"}");
        write("shared/index.d.ts", "declare module 'legacy' { export function load(): number }\n");
        write("web/user.ts", "import { load } from 'legacy'\nexport function press() { return load() }\n");
        CodeNavigation navigation = navigation("shared/index.d.ts", "web/user.ts");

        assertEquals(List.of("shared/index.d.ts:1"), places(navigation.definitions("web/user.ts", 2, "load")));
        assertEquals(List.of("web/user.ts:2"), places(navigation.callers("web/user.ts", 2, "load")));
    }
    @Test
    void theAliasThatSaysMostIsTaken() throws IOException {
        Path target = write("web/lib/save.ts", "export function save() { return 1 }\n");
        Path other = write("web/src/lib/save.ts", "export function save() { return 2 }\n");
        write("web/package.json", "{\"name\": \"web\"}");
        write("web/tsconfig.json", "{\"compilerOptions\": {\"paths\": {\"@/*\": [\"./src/*\"], \"@/lib/*\": [\"./lib/*\"]}}}");
        Path user = write("web/src/user.ts", "import { save } from '@/lib/save'\nexport function press() { return save() }\n");

        assertEquals(List.of("press"), callerNames(target, target, other, user));
        assertEquals(List.of(), callerNames(other, target, other, user));
    }
    /** JSON leaves these characters as they are inside a string, and a Node whose readline ends a line there would cut the request in two */
    @Test
    void aLineSeparatorInsideASourceIsPartOfIt() throws IOException {
        String text = "export const a = () => 'x" + LINE_SEPARATOR + "y" + PARAGRAPH_SEPARATOR + "z'\n";

        ReadUnit unit = sidecar.ask("units", Map.of("files", List.of(Map.of("path", "a.ts", "text", text))), ReadFile.class).iterator().next().getUnits().iterator().next();
        assertEquals(3, unit.getEndLine(), "the compiler ends a line at each");
        assertEquals(3, unit.getCodeLines());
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
        write("table.js", "const key = 'load'\nfunction Table() {}\nTable[key] = () => 2\nTable.load()\n");
        write("client.ts", "import { create } from 'httplib'\nexport const client = create()\n");
        write("send.ts", "import { client } from './client'\nexport const send = () => { return client.post() }\n");
        CodeNavigation navigation = navigation("price.ts", "cart.ts", "cart.test.ts", "other.ts", "table.js", "client.ts", "send.ts");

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
        assertTrue(refusal(() -> navigation.callers("table.js", 4, "load")).startsWith("`load` has no declaration in this repository"));
        assertTrue(refusal(() -> navigation.callers("send.ts", 2, "post")).startsWith("`post` has no declaration in this repository"), "client.ts is a source of it");
    }
    /** the line alone leads to the other store, which is asked for there as well */
    @Test
    void aNameIsToldByWhatQualifiesIt() throws IOException {
        write("stores.ts", "export const disk = { save() { return 1 } }\nexport const cloud = { save() { return 2 } }\n");
        write("press.ts", "import { cloud, disk } from './stores'\ncloud.save()\ndisk.save()\n");

        CodeNavigation navigation = navigation("stores.ts", "press.ts");
        assertEquals(List.of("stores.ts:2"), places(navigation.definitions("press.ts", 2, "save")));
        assertEquals(List.of("stores.ts:1"), places(navigation.definitions("press.ts", 2, "disk.save")));
    }
    /** an answer lists the first of them and says how many it leaves out, so it has to know them all */
    @Test
    void aNameDeclaredManyTimesIsCountedInFullAndShownBriefly() throws IOException {
        String function = "export function build() {\n" + "  work()\n".repeat(20) + "}\n";
        String[] steps = IntStream.range(0, 50).mapToObj(number -> "step" + number + ".ts").toArray(String[]::new);
        for (String step : steps) {
            write(step, function);
        }
        write("asks.ts", "export const asks = 1\n");

        List<CodeReference> many = navigation(ArrayUtils.add(steps, "asks.ts")).definitions("asks.ts", 1, "build").getPlaces();
        assertEquals(steps.length, many.size());
        assertEquals(Set.of("export function build() {" + "\n  work()".repeat(6)), many.stream().map(CodeReference::getExcerpt).collect(Collectors.toSet()));

        CodeReference only = navigation("step0.ts", "asks.ts").definitions("asks.ts", 1, "build").getPlaces().iterator().next();
        assertEquals(function, only.getExcerpt(), "one that is declared once shows whole");
    }
    @Test
    void twoFunctionsOnALineAreTwoCallers() throws IOException {
        write("run.ts", "export function run() { return 1 }\n");
        write("use.ts", "import { run } from './run'\nexport const open = () => run(), close = () => run()\n");

        List<CodeReference> callers = navigation("run.ts", "use.ts").callers("run.ts", 1, "run").getPlaces();
        assertEquals(List.of("open", "close"), callers.stream().map(CodeReference::getMember).toList());
    }
    @Test
    void anOverloadedFunctionHasEachCallingLineOnce() throws IOException {
        write("format.ts", "export function format(x: string): string\nexport function format(x: number): string\nexport function format(x: any) { return String(x) }\n");
        write("use.ts", "import { format } from './format'\nexport function use() { return format('a') + format(1) }\n");

        CodeNavigation navigation = navigation("format.ts", "use.ts");
        assertEquals(List.of("use.ts:2"), places(navigation.callers("format.ts", 1, "format")));
        for (String file : List.of("format.ts", "use.ts")) {
            assertEquals(List.of("use.ts:2"), places(navigation.references(file, 2, "format")), file + ": the other signatures declare it as well");
        }
    }
    /** the compiler shows such a declaration as a whole or by a name of its own, and lists it by the name or the keyword in front */
    @Test
    void aFunctionIsFoundByWhatItIsBoundTo() throws IOException {
        write("run.ts", "export default () => { return 1 }\n");
        write("config.ts", "export default { load() { return 1 } }\n");
        write("cart.ts", "export default class { constructor(private id: number) {} }\n");
        write("store.ts", "export class Store { load = () => { return 1 }; static ['open']() { return 2 } }\n");
        write("mail.ts", """
                export const send = function post() { return 1 }
                export class Box { seal = function close() { return 2 } }
                export const read = function () { return 3 }.bind(null)
                """);
        write("till.js", "exports.sum = function add() { return 1 }\n");
        write("whole.js", "module.exports = function print() { return 1 }\n");
        write("ship.ts", "export = function ship() { return 1 }\n");
        write("use.ts", """
                import run from './run'
                import config from './config'
                import Cart from './cart'
                import { Store } from './store'
                import { Box, read, send } from './mail'
                import { sum } from './till'
                import print from './whole'
                import ship = require('./ship')
                export const press = () => { return run() }
                export const setup = () => { return config }
                export const order = () => { return new Cart(1) }
                export const fill = (store: Store) => { return store.load() }
                export const start = () => { return Store.open() }
                export const pick = item => item.id
                export const mail = () => { return send() }
                export const pack = (box: Box) => { return box.seal() }
                export const pay = () => { return sum() }
                export const show = () => { return print() }
                export const post = () => { return ship() }
                export const peek = () => { return read() }
                """);
        CodeNavigation navigation = navigation("run.ts", "config.ts", "cart.ts", "store.ts", "mail.ts", "till.js", "whole.js", "ship.ts", "use.ts");

        int line = 9;
        for (String name : List.of("run", "config", "Cart", "load", "open", "item", "send", "seal", "sum", "print", "ship", "read")) {
            List<String> itself = List.of("use.ts:" + line);
            assertEquals(itself, places(navigation.callers("use.ts", line, name)), name);
            assertEquals(itself, places(navigation.references("use.ts", line, name)), name + " is no use where it is declared");
            line++;
        }
    }
    /** a constructor and a default export are named by words of the language, and a member's name can be a string */
    @Test
    void aNameThatIsNoIdentifierIsFound() throws IOException {
        write("store.ts", """
                export class Store {
                  constructor(private id: number) {}
                  ['save']() { return 1 }
                }
                export const table = { 'load': () => 2 }
                const save = 'save'
                """);
        write("format.ts", "export default function (x: number) { switch (x) { default: return x } }\n");
        write("use.ts", """
                import format from './format'
                import { Store, table } from './store'
                export const open = () => { return new Store(1) }
                export const press = (store: Store) => { return store['save']() }
                export const fill = () => { return table['load']() }
                export const show = () => { return format(1) }
                """);
        CodeNavigation navigation = navigation("store.ts", "format.ts", "use.ts");

        assertEquals(List.of("use.ts:3"), places(navigation.callers("store.ts", 2, "constructor")));
        assertEquals(List.of("use.ts:4"), places(navigation.callers("store.ts", 3, "save")));
        assertEquals(List.of("use.ts:5"), places(navigation.callers("store.ts", 5, "load")));
        assertEquals(List.of("use.ts:6"), places(navigation.callers("format.ts", 1, "default")));
        assertEquals(List.of("store.ts:3"), places(navigation.definitions("use.ts", 4, "save")));
        assertEquals(List.of("store.ts:5"), places(navigation.definitions("use.ts", 5, "load")));
        assertTrue(refusal(() -> navigation.callers("use.ts", 1, "./format")).contains("is no name"), "a path is a string too");
    }
    /** the compiler shows the function a factory returns as well, which has no name to look it up by and starts with its parameter */
    @Test
    void aParameterIsNoNameOfItsFunction() throws IOException {
        write("memoize.ts", "export const memoize = (fn: (key: string) => number) => key => fn(key)\n");
        write("total.ts", "import { memoize } from './memoize'\nexport const total = memoize(id => id.length)\n");
        write("use.ts", "import { total } from './total'\nexport const page = () => { return total('a') }\n");
        CodeNavigation navigation = navigation("memoize.ts", "total.ts", "use.ts");

        assertEquals(List.of("use.ts:2"), places(navigation.callers("use.ts", 2, "total")));
        assertEquals(List.of("use.ts:2"), places(navigation.references("use.ts", 2, "total")));
        assertEquals(List.of("total.ts:2"), places(navigation.definitions("use.ts", 2, "total")));
    }
    /** the compiler lists imports, exports and requires, and the paths they name, among what implements a function or a module */
    @Test
    void passingANameOnImplementsNothing() throws IOException {
        write("make.js", "module.exports = function make() { return 1 }\n");
        write("again.js", "module.exports = require('./make')\n");
        write("index.js", "const make = require('./make')\nconst again = require('./again')\nmodule.exports = { make, again }\n");
        write("store.ts", "export function save() { return 1 }\nexport interface Store { load(): number }\n");
        write("bank.ts", "import { save as keep, Store } from './store'\nexport class Bank implements Store { load() { return keep() } }\nexport { save as put } from './store'\n");
        CodeNavigation navigation = navigation("make.js", "again.js", "index.js", "store.ts", "bank.ts");

        assertEquals(List.of(), places(navigation.implementations("make.js", 1, "make")));
        assertEquals(List.of(), places(navigation.implementations("again.js", 1, "module")));
        assertEquals(List.of(), places(navigation.implementations("store.ts", 1, "save")));
        assertEquals(List.of("bank.ts:2"), places(navigation.implementations("store.ts", 2, "load")));
    }
    /** JavaScript declares its types in comments, and the compiler shows a member of such a type there */
    @Test
    void aMemberDeclaredInACommentIsFound() throws IOException {
        write("store.js", """
                /**
                 * @typedef {object} Store
                 * @property {() => number} save
                 */
                /** @returns {Store} what {@link open} opened, to save it */
                export function open() { return { save() { return 1 } } }
                """);
        write("use.js", "import { open } from './store'\nexport const press = () => { return open().save() }\n");
        CodeNavigation navigation = navigation("store.js", "use.js");

        assertEquals(List.of("store.js:3"), places(navigation.definitions("use.js", 2, "save")));
        assertEquals(List.of("use.js:2"), places(navigation.callers("use.js", 2, "save")));
        assertEquals(List.of("use.js:2"), places(navigation.callers("use.js", 2, "open")), "a mention in a comment calls nothing");
    }
    @Test
    void theUsesAreTheSameWhereverTheyAreAskedFrom() throws IOException {
        write("save.ts", "const save = () => 1\nexport const twice = () => save() + save()\nexport default save\n");
        write("use.ts", "import save from './save'\nexport const press = () => { return save() }\n");
        write("bank.ts", "import save from './save'\nexport const bank = { save }\n");
        write("api.ts", "function send() { return 1 }\nexport const api = { send }\napi.send()\nsend()\n");
        write("cart.ts", "import { api } from './api'\nconst { send } = api\nexport const press = () => send()\n");
        CodeNavigation navigation = navigation("save.ts", "use.ts", "bank.ts", "api.ts", "cart.ts");

        for (String file : List.of("save.ts", "use.ts", "bank.ts")) {
            assertEquals(List.of("bank.ts:2", "save.ts:2", "use.ts:2"), places(navigation.callers(file, 2, "save")), file);
            assertEquals(List.of("bank.ts:2", "save.ts:2", "save.ts:3", "use.ts:2"), places(navigation.references(file, 2, "save")), file);
            assertEquals(List.of(), places(navigation.implementations(file, 2, "save")), file + ": an import implements nothing");
        }
        assertEquals(List.of("bank.ts:2", "save.ts:2", "use.ts:2"), places(navigation.callers("save.ts", 3, "default")));
        assertEquals(List.of("save.ts:1"), places(navigation.definitions("save.ts", 3, "default")));
        assertEquals(List.of("api.ts:2", "api.ts:3", "api.ts:4", "cart.ts:2"), places(navigation.callers("api.ts", 3, "send")), "where it is handed on, but not where it is declared");
        assertEquals(List.of("api.ts:3", "cart.ts:2", "cart.ts:3"), places(navigation.references("cart.ts", 2, "send")), "the constant's uses and the property's");
    }
    /** new Second() runs the constructor that Second has from Base, and super() uses Base as new Base() does */
    @Test
    void aClassHasTheUsesOfItsOwnConstructor() throws IOException {
        write("base.ts", "export class Base {\n  constructor(protected id: string) {}\n}\n");
        write("more.ts", """
                import { Base } from './base'
                export class First extends Base { constructor() { super('a') } }
                export class Second extends Base {}
                """);
        write("page.ts", """
                import { Base } from './base'
                import { Second } from './more'
                export const open = () => { return new Base('b') }
                export const press = () => { return new Second('c') }
                """);
        CodeNavigation navigation = navigation("base.ts", "more.ts", "page.ts");

        assertEquals(List.of("more.ts:2", "page.ts:3", "page.ts:4"), places(navigation.callers("base.ts", 1, "Base")));
        assertEquals(List.of("more.ts:2", "page.ts:3", "page.ts:4"), places(navigation.callers("page.ts", 3, "Base")));
        for (String file : List.of("more.ts", "page.ts")) {
            assertEquals(List.of("page.ts:4"), places(navigation.callers(file, 4, "Second")), file);
            assertEquals(List.of("page.ts:4"), places(navigation.references(file, 4, "Second")), file);
        }
        assertEquals(List.of("base.ts:2", "more.ts:3"), places(navigation.definitions("page.ts", 4, "Second")), "the constructor that runs is Base's");
        assertEquals(List.of(), places(navigation.implementations("base.ts", 2, "constructor")), "a subclass overrides no constructor");
    }
    /** the compiler lists nothing for it, which says as little as an empty answer would mislead */
    @Test
    void theConstructorOfAClassExpressionIsAskedForByTheClass() throws IOException {
        write("store.ts", "export const Store = class { constructor(private id: number) {} }\n");
        write("use.ts", "import { Store } from './store'\nexport const open = () => { return new Store(1) }\n");
        CodeNavigation navigation = navigation("store.ts", "use.ts");

        assertTrue(refusal(() -> navigation.callers("store.ts", 1, "constructor")).contains("ask for the name the class is bound to"));
        assertEquals(List.of("use.ts:2"), places(navigation.callers("store.ts", 1, "Store")));
    }
    /** the compiler shows import * as api as the whole file, and an answer for its first line would be that of whatever stands there */
    @Test
    void aWholeFileHasNoCallersOfItsOwn() throws IOException {
        write("api.ts", "export function save() { return 1 }\nexport function load() { return 2 }\n");
        write("use.ts", "import * as api from './api'\nexport const press = () => { return api.save() }\nexport const fill = () => { return api.load() }\n");
        CodeNavigation navigation = navigation("api.ts", "use.ts");

        for (int line : List.of(1, 2)) {
            assertTrue(refusal(() -> navigation.callers("use.ts", line, "api")).startsWith("`api` is everything api.ts exports"), "line " + line);
        }
        assertEquals(List.of("use.ts:3"), places(navigation.callers("use.ts", 3, "load")));
    }
    @Test
    void aQuestionThatTakesTooLongIsGivenUp() throws IOException {
        write("save.ts", "export function save() { return 1 }\n");
        write("use.ts", "import { save } from './save'\nexport const press = () => { return save() }\n");
        CodeNavigation navigation = navigation("save.ts", "use.ts");
        CodeNavigation hurried = new TypeScriptNavigation(sidecar, root, Duration.ZERO, _ -> false);

        assertTrue(refusal(() -> hurried.callers("save.ts", 1, "save")).startsWith("the compiler did not find the callers of `save` within 0 s"));
        assertEquals(List.of("use.ts:2"), places(navigation.callers("save.ts", 1, "save")), "the compiler goes on to answer the next one");
    }
    /** the review's agents and the analysis ask the same process, so a lookup that ends it must not end the analysis */
    @Test
    void aProcessThatEndedIsStartedAgainWithWhatItHeld() throws Exception {
        Path save = write("save.ts", "export function save() { return 1 }\nexport function load() { return 2 }\n");
        write("use.ts", "import { save } from './save'\nexport const press = () => { return save() }\n");
        CodeNavigation navigation = navigation("save.ts", "use.ts");
        List<String> chosen = tokens(save, 0);

        endProcess();
        assertEquals(chosen, chosenTokens(save), "the units chosen for copy-paste detection");
        endProcess();
        assertThrows(IOException.class, () -> navigation.callers("save.ts", 1, "save"), "an agent's lookup runs beside the build, which may have rewritten the sources");
        assertEquals(2, units("save.ts", Files.readString(save)).size());
        assertEquals(List.of("use.ts:2"), places(navigation.callers("save.ts", 1, "save")), "the open program");
    }
    /** a process that could not be given what the last one held must not answer without it */
    @Test
    void aRestartThatFailsIsTriedAgain() throws Exception {
        Path save = write("save.ts", "export function save() { return 1 }\n");
        CodeNavigation navigation = navigation("save.ts");
        tokens(save, 0);
        endProcess();
        String source = Files.readString(save);
        Files.delete(save);

        assertThrows(IOException.class, () -> sidecar.ask("units", Map.of("files", List.of())));
        write("save.ts", source);
        assertEquals(Set.of("save"), units("save.ts", source).keySet());
        assertEquals(List.of(), places(navigation.callers("save.ts", 1, "save")));
    }
    /** a question the process ends on fails, and the next one is answered */
    @Test
    void aProcessThatEndsWhileItAnswersFailsThatQuestionAlone() throws Exception {
        Path save = write("save.ts", "export function save() { return 1 }\n");
        ProcessHandle reader = reader();
        /** stopped, it takes the question and cannot answer it before it is ended */
        assertEquals(0, new ProcessBuilder("kill", "-STOP", String.valueOf(reader.pid())).start().waitFor());
        CompletableFuture<Void> ended = CompletableFuture.runAsync(reader::destroyForcibly, CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS));

        assertThrows(IOException.class, () -> units("save.ts", Files.readString(save)));
        ended.join();
        assertEquals(Set.of("save"), units("save.ts", Files.readString(save)).keySet());
    }
    @Test
    void aClosedProcessIsNotStartedAgain() throws Exception {
        sidecar.close();

        assertThrows(IOException.class, () -> sidecar.ask("units", Map.of("files", List.of())));
        assertTrue(ProcessHandle.current().children().noneMatch(TypeScriptLanguageSpecTest::isReader));
    }
    @Test
    void anAnswerShowsTheLineItNames() throws IOException {
        write("lines.ts", "const a = 1" + LINE_SEPARATOR + "const b = 2" + PARAGRAPH_SEPARATOR + "export function third() { return a + b }\nexport function fourth() { return third() }\n");

        CodeReference caller = navigation("lines.ts").callers("lines.ts", 3, "third").getPlaces().iterator().next();
        assertEquals(4, caller.getLine());
        assertEquals("export function fourth() { return third() }", caller.getExcerpt());
    }
    /** a copy of a library is no user of the project's code, also when a review opens the program before the analysis has listed its files */
    @Test
    void whatLiesInAnExcludedDirectoryIsNoCaller() throws Exception {
        write("price.ts", "export const price = (n: number) => n * 2\n");
        write("ui/cart.ts", "import { price } from '../price'\nexport const total = () => price(2)\n");
        write("vendor/kit/cart.ts", "import { price } from '../../price'\nexport const total = () => price(2)\n");
        RunArgs args = new RunArgs();
        args.setExcludePaths("vendor");
        try (Git git = Git.init().setDirectory(root.toFile()).call(); Fetch fetch = new Fetch(args); TypeScriptLanguageSpec spec = new TypeScriptLanguageSpec(NoopLog.FACTORY, args, fetch)) {
            git.add().addFilepattern(".").call();
            args.setGit(git.getRepository());

            spec.importWorkTree();

            assertEquals(List.of("ui/cart.ts:2"), places(spec.navigation().orElseThrow().callers("price.ts", 1, "price")));
        }
    }
    /** in another order each time, two analyses of one commit would differ */
    @Test
    void whatTheCommitTookOutOfAFileIsListedAsTheFileHadIt() throws IOException {
        Path file = write("store.ts", "export function save(id, force) { return id }\nexport function load() { return 1 }\n");
        List<String> removed = IntStream.range(0, 10).mapToObj(i -> "old" + i).toList();
        String before = "export function load() { return 1 }\n"
                + removed.stream().map(name -> "export function " + name + "() { return 2 }\n").collect(Collectors.joining())
                + "export function save(id) { return id }\n";

        try (Fetch fetch = new Fetch(new RunArgs()); TypeScriptLanguageSpec spec = new TypeScriptLanguageSpec(NoopLog.FACTORY, new RunArgs(), fetch)) {
            Collection<CodeBlockInfo> found = spec.parseRemoved(null, List.of(new PreviousRevision(file.toFile(), "store.ts", before))).get(file.toFile());
            assertEquals(removed, found.stream().map(CodeBlockInfo::getSignature).toList(), "load stands elsewhere and save has another parameter, but both are still there");
        }
    }
    @Test
    void onlyAUnitThatSharesARunOfTokensIsReadForCopies() throws IOException {
        String body = IntStream.range(0, 20).mapToObj(i -> "  total" + i + " += price * " + i + "\n").collect(Collectors.joining());
        Path changed = write("a.ts", "export function sum(price) {\n" + body + "}\n");
        Path copy = write("b.ts", "export function add(a, b) { return a + b }\nexport function other(price) {\n" + body + "}\n");
        Path data = write("c.ts", "export const rows = [" + "1, ".repeat(500) + "]\n");
        Path own = write("d.ts", "export function greet(name) { return `hello ${name}` }\n");

        List<String> shared = sidecar.ask("sharing", Map.of("changed", Map.of(changed.toString(), List.of(0)), "files", strings(changed, copy, data, own), "window", 64), String.class);
        JsonNode tokens = sidecar.ask("tokens", Map.of("path", copy.toString(), "text", Files.readString(copy)));

        assertEquals(strings(changed, copy), shared);
        assertEquals(Files.readString(copy).indexOf("export function other"), tokens.get(1).asInt(), "of the copy's file only the unit that is one is read");
    }
    /** a clone over two units lies in neither, and a file has no class around them it could be charged to */
    @Test
    void noCloneSpansTwoUnits() throws IOException {
        Path file = write("a.ts", "export const one = () => 'a'\nconst table = [3]\nexport const two = () => 2\n");

        assertEquals(List.of(
                file + "0", "const", "one", "=", "(", ")", "=>", "literal",
                file + "47", "const", "two", "=", "(", ")", "=>", "literal"), tokens(file, 0, 47), "each unit starts with a token equal to no other");
    }
    /** a copy with other texts and numbers in it is a copy; the values inside a text in backquotes cut it into parts */
    @Test
    void literalsAreAlike() throws IOException {
        Path file = write("a.tsx", "export const all = (a) => [1, 1n, 'a', /a/, `a`, `a${a}b${a}c`, <p>text</p>]\n");

        assertEquals("const all = ( a ) => [ literal , literal , literal , literal , literal , literal a literal a literal , < p > literal < / p > ]",
                tokens(file, 0).stream().skip(1).collect(Collectors.joining(StringUtils.SPACE)));
    }
    @Test
    void aTestIsKnownByItsNameOrByItsDirectory() {
        for (String test : List.of("web/cart.test.ts", "web/cart.spec.jsx", "web/__tests__/cart.ts", "web/__mocks__/api.ts", "web/tests/setup.ts", "test/server.js", "e2e/checkout.ts")) {
            assertTrue(TypeScriptLanguageSpec.isTest(Path.of(test)), test);
        }
        for (String source : List.of("web/cart.ts", "web/testing/cart.ts", "web/latest.ts", "web/cart.test.css")) {
            assertFalse(TypeScriptLanguageSpec.isTest(Path.of(source)), source);
        }
    }
    /** @param changed where the changed units of the file start */
    private List<String> tokens(Path file, Integer... changed) throws IOException {
        sidecar.ask("sharing", Map.of("changed", Map.of(file.toString(), List.of(changed)), "files", strings(file), "window", 1));
        return chosenTokens(file);
    }
    private List<String> chosenTokens(Path file) throws IOException {
        JsonNode tokens = sidecar.ask("tokens", Map.of("path", file.toString(), "text", Files.readString(file)));
        return IntStream.range(0, tokens.size() / 3).mapToObj(i -> tokens.get(i * 3).asString()).toList();
    }
    private static void endProcess() throws Exception {
        ProcessHandle reader = reader();
        reader.destroyForcibly();
        reader.onExit().get(10, TimeUnit.SECONDS);
    }
    private static ProcessHandle reader() {
        return ProcessHandle.current().children().filter(TypeScriptLanguageSpecTest::isReader).collect(MoreCollectors.onlyElement());
    }
    private static boolean isReader(ProcessHandle process) {
        return process.info().command().filter(command -> Strings.CS.endsWith(command, "/bin/node")).isPresent();
    }
    private CodeNavigation navigation(String... files) throws IOException {
        open(Arrays.stream(files).map(root::resolve).toArray(Path[]::new));
        return new TypeScriptNavigation(sidecar, root, new RunArgs().getLspQueryTimeout(), file -> TypeScriptLanguageSpec.isTest(root.relativize(file)));
    }
    private List<String> callerNames(Path target, Path... files) throws IOException {
        open(files);
        ReadUnit unit = read(target).getUnits().iterator().next();
        JsonNode callers = sidecar.ask("callers", Map.of("units", List.of(Map.of("path", target.toString(), "position", unit.getNameAt())))).iterator().next();
        return callers.valueStream().map(caller -> caller.path("name").asString("a module")).sorted().toList();
    }
    private void open(Path... files) throws IOException {
        try (Stream<Path> found = Files.walk(root)) {
            Path[] manifests = found.filter(path -> path.endsWith("package.json")).sorted().toArray(Path[]::new);
            sidecar.ask("open", Map.of("root", root.toString(), "files", strings(files), "manifests", strings(manifests)));
        }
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
