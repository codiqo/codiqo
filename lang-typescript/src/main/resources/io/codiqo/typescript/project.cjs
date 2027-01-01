'use strict';

const fs = require('node:fs');
const nodePath = require('node:path');

/**
 * The work tree as one TypeScript program, which answers who calls a unit. It holds only the repository's own sources
 * and TypeScript's standard library: a package of the workspace resolves to its sources, never to its build output,
 * which a checkout does not have, and a package from a registry stays unresolved. Callers are code of this repository,
 * so nothing they need is missing, and the answer does not depend on whether an old lockfile can still be installed.
 */
module.exports = function (ts, units) {
  const navigation = require('./navigation.cjs')(ts, units);
  const K = ts.SyntaxKind;
  const EXTENSIONS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs', '.d.ts', '.d.mts', '.d.cts'];
  const EMITTED = /\.(d\.[cm]?ts|[cm]?jsx?)$/;
  /** where a package's build puts what its sources directory holds: dist/index.js, dist/types/index.d.ts, dist/esm/index.js */
  const OUTPUT = /^(dist|build|lib|out)\/((types|esm|cjs|client|server)\/)?/;
  const OUTPUT_DIRECTORY = /^(dist|build|lib|out)\//;
  const CONFIGS = ['tsconfig.json', 'jsconfig.json'];
  /**
   * Where a name stands without a use of what it names: an import and a re-export only pass it on, a class is used by the
   * super() of the one that extends it, </Card> closes a use already counted, and a comment runs nothing. Counted, each
   * would name a caller that calls nothing. import sum = Tools.sum is no import: the compiler does not lead from the new
   * name to the function, so nothing else tells of the calls behind it.
   */
  const MENTIONS = new Set([K.ImportDeclaration, K.ExternalModuleReference, K.ExportDeclaration, K.HeritageClause, K.JsxClosingElement, K.JSDoc]);
  /** what a name has in place of the star of a pattern, none when it does not fit: @/* and @/chart/bar give chart/bar */
  function starOf(pattern, name) {
    const [before, after] = pattern.split('*');
    if (after === undefined) return name === pattern ? '' : undefined;
    const fits = name.startsWith(before) && name.endsWith(after) && name.length >= before.length + after.length;
    return fits ? name.slice(before.length, name.length - after.length) : undefined;
  }

  /** @param files the tracked sources, absolute; @param manifests the tracked package.json files, absolute */
  return function open(root, files, manifests) {
    const known = new Set(files);
    /** what each manifest says, by the directory of its package */
    const packages = new Map(manifests.map((manifest) => [nodePath.dirname(manifest), manifestAt(manifest)]));
    /**
     * The directories of the packages with a name, the nearest to the root first: the others are fixtures and templates. A
     * workspace's root can have the name of the package it is about, though, and holds none of its sources then.
     */
    const depth = (directory) => directory.split(nodePath.sep).length;
    const directories = Map.groupBy([...packages.keys()].sort((one, other) => depth(one) - depth(other)), (directory) => packages.get(directory).name);

    /** empty for a manifest that is no valid JSON: a commit can break one, and nothing can import its package by name then */
    function manifestAt(path) {
      try {
        return JSON.parse(fs.readFileSync(path, 'utf8')) ?? {};
      } catch (error) {
        if (error instanceof SyntaxError) return {};
        throw error;
      }
    }
    function fileAt(base) {
      if (known.has(base)) return base;
      const stem = base.replace(EMITTED, '');
      for (const candidate of new Set([base, stem])) {
        for (const extension of EXTENSIONS) if (known.has(candidate + extension)) return candidate + extension;
      }
      return undefined;
    }
    const sourceAt = (base) => fileAt(base) ?? fileAt(`${base}/index`);
    /** every file an entry of a manifest names, whatever its condition: any of them can be the one that maps onto a source */
    function targets(entry) {
      if (typeof entry === 'string') return [entry];
      if (Array.isArray(entry)) return entry.flatMap(targets);
      return entry ? Object.values(entry).flatMap(targets) : [];
    }
    /** what the entry for a name leads to: of several patterns that fit, the most specific one counts, wherever the package writes it */
    function entryOf(entries, name) {
      if (entries[name]) return targets(entries[name]);
      const pattern = Object.keys(entries).filter((key) => key.includes('*') && starOf(key, name) !== undefined).sort(ts.comparePatternKeys)[0];
      return pattern ? targets(entries[pattern]).map((target) => target.replaceAll('*', () => starOf(pattern, name))) : [];
    }
    function exported({ exports, types, module, main }, subpath) {
      if (!exports) return subpath ? [subpath] : [types, module, main, 'index'].filter(Boolean).flatMap(targets);
      /** what is written without a subpath is the package's own entry: "exports": "./src/index.ts", or { "import": ... } */
      const entries = Object.keys(exports).some((key) => key.startsWith('.')) ? exports : { '.': exports };
      return entryOf(entries, subpath ? `./${subpath}` : '.');
    }
    /** what a manifest's targets are written in: of a script and the declarations beside it, the script is what its callers reach */
    function sourceOf(directory, named) {
      const candidates = named
        .map((target) => target.replace(/^\.\//, ''))
        .flatMap((target) => [target, target.replace(OUTPUT, 'src/'), target.replace(OUTPUT_DIRECTORY, 'src/'), target.replace(OUTPUT, '')]);
      let declared;
      for (const candidate of candidates) {
        const path = nodePath.join(directory, candidate);
        /** a bundler may name its output after a directory: dist/button.js of src/button/index.ts */
        const found = sourceAt(path) ?? sourceAt(path.replace(EMITTED, ''));
        if (found && !ts.isDeclarationFileName(found)) return found;
        declared ??= found;
      }
      return declared;
    }
    const inPackage = (directory, subpath) => sourceOf(directory, exported(packages.get(directory), subpath)) ?? sourceOf(directory, [`src/${subpath || 'index'}`]);

    function packageOf(directory) {
      let at = directory;
      while (at !== root && at.startsWith(root) && !packages.has(at)) at = nodePath.dirname(at);
      return at;
    }
    /** a config may extend one of a workspace package, which an install links into node_modules and a checkout does not have */
    function linked(path) {
      const installed = path.split('/node_modules/').at(-1);
      if (installed === path) return path;
      const { name, file } = packageAndFile(installed);
      return (directories.get(name) ?? []).map((directory) => nodePath.join(directory, file)).find((source) => ts.sys.fileExists(source)) ?? path;
    }
    /** @acme/ui/button is button in the package @acme/ui */
    function packageAndFile(specifier) {
      const steps = specifier.split('/');
      const name = steps.splice(0, specifier.startsWith('@') ? 2 : 1).join('/');
      return { name, file: steps.join('/') };
    }
    const configHost = {
      useCaseSensitiveFileNames: true,
      getCurrentDirectory: () => root,
      fileExists: (path) => ts.sys.fileExists(linked(path)),
      readFile: (path) => ts.sys.readFile(linked(path)),
      readDirectory: ts.sys.readDirectory,
      realpath: linked,
      onUnRecoverableConfigFileDiagnostic: () => {},
    };
    const parsed = new Map();
    function configAt(path) {
      if (!parsed.has(path)) {
        const { options, fileNames, projectReferences = [] } = ts.getParsedCommandLineOfConfigFile(path, undefined, configHost);
        parsed.set(path, {
          aliases: aliasesIn(options),
          files: new Set(fileNames),
          references: projectReferences.map((reference) => ts.resolveProjectReferencePath(reference)),
        });
      }
      return parsed.get(path);
    }
    const configs = new Map();
    /** what can compile the files of a directory: the nearest config and those it refers to, none of another package */
    function configsFor(directory) {
      if (!configs.has(directory)) {
        const nearest = CONFIGS.map((name) => nodePath.join(directory, name)).find((path) => ts.sys.fileExists(path));
        let found = [];
        if (nearest) found = withReferences(nearest);
        else if (directory !== root && directory.startsWith(root)) found = configsFor(nodePath.dirname(directory));
        configs.set(directory, found);
      }
      return configs.get(directory);
    }
    /** each after those it refers to, which compile what it lists as well: a config without files or include lists all there are */
    function withReferences(nearest) {
      const seen = new Set();
      const found = [];
      (function visit(path) {
        if (seen.has(path) || !ts.sys.fileExists(path) || packageOf(nodePath.dirname(path)) !== packageOf(nodePath.dirname(nearest))) return;
        seen.add(path);
        const config = configAt(path);
        config.references.forEach((reference) => visit(reference));
        found.push(config);
      })(nearest);
      return found;
    }
    /** the one with most of it before the star comes first, which is the one TypeScript takes of several that fit a name */
    function aliasesIn({ baseUrl, paths, pathsBasePath }) {
      const found = Object.entries(paths ?? {}).map(([pattern, to]) => ({
        pattern,
        to: [to].flat().filter((path) => typeof path === 'string').map((path) => nodePath.resolve(baseUrl ?? pathsBasePath, path)),
      }));
      /** any other name is looked for below the baseUrl too, before it is taken for a package's */
      if (baseUrl) found.push({ pattern: '*', to: [nodePath.join(baseUrl, '*')] });
      const fixed = ({ pattern }) => pattern.split('*')[0].length;
      return found.sort((one, other) => fixed(other) - fixed(one));
    }
    /**
     * Those of the config that compiles the file. One that no config lists, such as a test the build leaves out, still
     * runs with the aliases of its project, so all are tried, beginning with those of the nearest config, found last.
     */
    function aliasesOf(file) {
      const candidates = configsFor(nodePath.dirname(file));
      const owner = candidates.find(({ files }) => files.has(file));
      return owner ? owner.aliases : [...candidates.slice(-1), ...candidates].flatMap(({ aliases }) => aliases);
    }

    function resolve(specifier, from) {
      if (specifier.startsWith('.')) return relative(specifier, nodePath.resolve(nodePath.dirname(from), specifier));
      for (const { pattern, to } of aliasesOf(from)) {
        const star = starOf(pattern, specifier);
        const found = star !== undefined && to.map((path) => sourceAt(path.replace('*', () => star))).find(Boolean);
        if (found) return found;
      }
      if (!specifier.startsWith('#')) return inWorkspace(specifier);
      /** #lib/save is a name that the importing package gives to a file or to another package, in its own manifest */
      const own = packageOf(nodePath.dirname(from));
      const named = entryOf(packages.get(own)?.imports ?? {}, specifier);
      return named.map((target) => target.startsWith('.') ? sourceOf(own, [target]) : inWorkspace(target)).find(Boolean);
    }
    /** ./ui is a file rather than a directory if there are both, ./ui/ and .. are directories, whose manifest may name where they start */
    function relative(specifier, path) {
      const file = /(^|\/)\.{0,2}$/.test(specifier) ? undefined : fileAt(path);
      return file ?? (packages.has(path) ? inPackage(path, '') : undefined) ?? fileAt(`${path}/index`);
    }
    function inWorkspace(specifier) {
      const { name, file } = packageAndFile(specifier);
      return (directories.get(name) ?? []).map((directory) => inPackage(directory, file)).find(Boolean);
    }

    /** the sources as they are written, which is what an agent is shown of them */
    const written = new Map();
    /**
     * The whole repository is one program here, and there a script's declare module '@acme/api' { ... } is that package
     * for every file: a stub for the tests of one would hide the sources from all others. A space in place of its first
     * letter makes the name one that nothing imports, and moves no position.
     */
    function snapshotOf(path) {
      let text = fs.readFileSync(path, 'utf8');
      written.set(path, text);
      for (const name of modulesDeclaredIn(path, text).filter((declared) => isModule(resolve(declared.text, path)))) {
        const first = name.getStart() + 1;
        text = `${text.slice(0, first)} ${text.slice(first + 1)}`;
      }
      return ts.ScriptSnapshot.fromString(text);
    }
    /** none for a module, where the same only adds to the package, and none is parsed without a sign of one */
    function modulesDeclaredIn(path, text) {
      if (!/declare\s+module\b/.test(text)) return [];
      const sf = units.source(path, text);
      if (ts.isExternalModule(sf)) return [];
      return sf.statements.filter((node) => ts.isModuleDeclaration(node) && ts.isStringLiteral(node.name)).map(({ name }) => name);
    }
    /** a declaration file that is a script exports nothing: a package whose types are one is what a script declares */
    function isModule(path) {
      if (!path) return false;
      const sf = units.source(path, fs.readFileSync(path, 'utf8'));
      return !sf.isDeclarationFile || ts.isExternalModule(sf);
    }

    const options = {
      allowJs: true, checkJs: false, noEmit: true, skipLibCheck: true, strict: true, types: [],
      target: ts.ScriptTarget.ESNext, module: ts.ModuleKind.ESNext, moduleResolution: ts.ModuleResolutionKind.Bundler,
      jsx: ts.JsxEmit.Preserve, lib: ['lib.esnext.d.ts', 'lib.dom.d.ts'], maxNodeModuleJsDepth: 0,
    };
    let deadline = Infinity;
    const service = ts.createLanguageService({
      getCancellationToken: () => ({ isCancellationRequested: () => performance.now() > deadline }),
      getScriptFileNames: () => files,
      getScriptVersion: () => '1',
      /** the work tree does not change while it is open: without this, every question makes the compiler look at each of its files again */
      getProjectVersion: () => '1',
      getScriptSnapshot: (path) => (known.has(path) || nodePath.basename(path).startsWith('lib.')) && fs.existsSync(path) ? snapshotOf(path) : undefined,
      getCurrentDirectory: () => root,
      getCompilationSettings: () => options,
      getDefaultLibFileName: (settings) => nodePath.join(nodePath.dirname(require.resolve(process.argv[2])), ts.getDefaultLibFileName(settings)),
      fileExists: (path) => known.has(path),
      readFile: () => undefined,
      resolveModuleNameLiterals: (literals, from) => literals.map(({ text }) => {
        const found = resolve(text, from);
        return { resolvedModule: found && { resolvedFileName: found, extension: ts.extensionFromPath(found), isExternalLibraryImport: false } };
      }),
      resolveTypeReferenceDirectiveReferences: (references) => references.map(() => ({ resolvedTypeReferenceDirective: undefined })),
    });

    /**
     * Whether a reference uses the unit rather than names it: a call, a rendered component, and a function handed on
     * ({onClick={save}}, items.map(toRow)), which a call hierarchy of calls alone would miss and which is how most
     * functions of a component tree are reached. An import, a re-export, a type and a mention in a comment, as in
     * {@link save}, are no use of it, and neither is the name of another declaration, which the compiler lists for what
     * the unit implements or overrides.
     */
    function uses(node) {
      /** a /// <reference> to a file is listed for what the file exports as a whole, and no token stands there */
      if (!ts.isToken(node)) return false;
      /** ['save']() { ... } names a member as save() { ... } does */
      const name = ts.isStringLiteralLike(node) && ts.isComputedPropertyName(node.parent) ? node.parent : node;
      const { parent } = name;
      /** store.save, const { save } = store and { save } name what they use, every other name is a declaration's own */
      const declares = parent.name === name && !(ts.isPropertyAccessExpression(parent) || ts.isBindingElement(parent) || ts.isShorthandPropertyAssignment(parent));
      if (declares || ts.isConstructorDeclaration(parent) || ts.isExportAssignment(parent)) return false;
      for (let at = node; at; at = at.parent) {
        if (MENTIONS.has(at.kind)) return false;
        /** the compiler counts save<Order> as a type, with or without a call around it */
        if (ts.isTypeNode(at) && !ts.isExpressionWithTypeArguments(at)) return false;
        if (ts.isCallExpression(at) || ts.isStatement(at)) return true;
      }
      return true;
    }
    const sourceFile = (path) => service.getProgram().getSourceFile(path);
    const read = new Map();
    function unitsOf(path) {
      if (!read.has(path)) read.set(path, units.collect(sourceFile(path)));
      return read.get(path);
    }
    /** the calls of the unit whose name stands at the position, each caller once with every place it calls from */
    function callers(path, position) {
      const names = units.listedBy(units.nodeAt(sourceFile(path), position));
      const references = names.flatMap((name) => service.findReferences(path, name.getStart()) ?? []).flatMap((symbol) => symbol.references);
      const byCaller = new Map();
      for (const { fileName, textSpan, isDefinition } of references) {
        const isTheUnit = (start) => fileName === path && start === position;
        const sf = sourceFile(fileName);
        const from = textSpan.start;
        /** module.exports is listed where it is assigned, and not as a definition */
        if (isDefinition || isTheUnit(from) || !uses(units.nodeAt(sf, from))) continue;
        const unit = unitsOf(fileName).filter(({ range }) => range.getStart(sf) <= from && from < range.end).at(-1);
        if (isTheUnit(unit?.nameNode?.getStart(sf))) continue;
        /** what stands outside every unit is called by the file */
        const caller = unit?.range ?? sf;
        if (!byCaller.has(caller)) {
          const { name, container = [], kind = 'MODULE' } = unit ?? {};
          byCaller.set(caller, { path: fileName, name, container, kind, ...span(sf, caller.getStart(sf), caller.end), callSites: [] });
        }
        byCaller.get(caller).callSites.push(span(sf, from, from + textSpan.length));
      }
      return [...byCaller.values()];
    }
    function span(sf, from, to) {
      const start = sf.getLineAndCharacterOfPosition(from);
      const end = sf.getLineAndCharacterOfPosition(to);
      return { startLine: start.line + 1, startColumn: start.character + 1, endLine: end.line + 1, endColumn: end.character + 1 };
    }
    const ask = navigation(service, known, written, callers);
    /**
     * An agent's question is given up after its timeout. The compiler looks at each use of a name to say what implements
     * it, which took it over a minute for a member named type in Excalidraw's sources and more than three for one named
     * code in ESLint's, and every other question of the review and of the analysis waits for this one process.
     */
    function navigate(asked) {
      deadline = performance.now() + asked.timeout;
      try {
        return ask(asked);
      } finally {
        deadline = Infinity;
      }
    }
    service.getProgram();
    return { callers, navigate };
  };
};
