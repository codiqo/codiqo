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
  const EXTENSIONS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs', '.d.ts'];
  const EMITTED = /\.(d\.[cm]?ts|[cm]?jsx?)$/;
  /** where a package's build puts what its sources directory holds: dist/index.js, dist/types/index.d.ts, dist/esm/index.js */
  const OUTPUT = /^(dist|build|lib|out)\/((types|esm|cjs|client|server)\/)?/;
  const CONFIGS = ['tsconfig.json', 'jsconfig.json'];
  /**
   * Where a name stands without a use of what it names: an import and a re-export only pass it on, a class is used by the
   * super() of the one that extends it, </Card> closes a use already counted, and a comment runs nothing. Counted, each
   * would name a caller that calls nothing. import sum = Tools.sum is no import: the compiler does not lead from the new
   * name to the function, so nothing else tells of the calls behind it.
   */
  const MENTIONS = new Set([K.ImportDeclaration, K.ExternalModuleReference, K.ExportDeclaration, K.HeritageClause, K.JsxClosingElement, K.JSDoc]);

  /** @param files the tracked sources, absolute; @param manifests the tracked package.json files, absolute */
  return function open(root, files, manifests) {
    const known = new Set(files);
    const packages = new Map();
    for (const manifest of manifests) {
      const content = manifestAt(manifest);
      if (content?.name) packages.set(content.name, { directory: nodePath.dirname(manifest), content });
    }

    /** none for a manifest that is no valid JSON: a commit can break one, and nothing can import its package by name then */
    function manifestAt(path) {
      try {
        return JSON.parse(fs.readFileSync(path, 'utf8'));
      } catch (error) {
        if (error instanceof SyntaxError) return undefined;
        throw error;
      }
    }
    function sourceAt(base) {
      if (known.has(base)) return base;
      const stem = base.replace(EMITTED, '');
      for (const candidate of new Set([base, stem])) {
        for (const extension of EXTENSIONS) if (known.has(candidate + extension)) return candidate + extension;
      }
      for (const extension of EXTENSIONS) if (known.has(`${base}/index${extension}`)) return `${base}/index${extension}`;
      return undefined;
    }
    /** every file an exports entry names, whatever its condition: any of them can be the one that maps onto a source */
    function targets(entry) {
      if (typeof entry === 'string') return [entry];
      if (Array.isArray(entry)) return entry.flatMap(targets);
      return entry ? Object.values(entry).flatMap(targets) : [];
    }
    function exported(content, subpath) {
      const key = subpath ? `./${subpath}` : '.';
      const { exports } = content;
      if (!exports) return subpath ? [subpath] : [content.types, content.module, content.main, 'index'].filter(Boolean);
      if (typeof exports === 'string' || Array.isArray(exports) || !Object.keys(exports)[0]?.startsWith('.')) return subpath ? [] : targets(exports);
      if (exports[key]) return targets(exports[key]);
      for (const [pattern, entry] of Object.entries(exports)) {
        const star = pattern.indexOf('*');
        if (star >= 0 && key.startsWith(pattern.slice(0, star)) && key.endsWith(pattern.slice(star + 1))) {
          const matched = key.slice(star, key.length - (pattern.length - star - 1));
          return targets(entry).map((target) => target.replaceAll('*', matched));
        }
      }
      return [];
    }
    function inPackage({ directory, content }, subpath) {
      const candidates = [];
      for (const target of exported(content, subpath)) {
        const relative = target.replace(/^\.\//, '');
        candidates.push(relative, relative.replace(OUTPUT, 'src/'), relative.replace(/^(dist|build|lib|out)\//, 'src/'), relative.replace(OUTPUT, ''));
      }
      candidates.push(`src/${subpath || 'index'}`);
      for (const candidate of candidates) {
        const path = nodePath.join(directory, candidate);
        /** a bundler may name its output after a directory: dist/button.js of src/button/index.ts */
        const found = sourceAt(path) ?? sourceAt(path.replace(EMITTED, ''));
        if (found) return found;
      }
      return undefined;
    }

    const packageDirectories = new Set(manifests.map((manifest) => nodePath.dirname(manifest)));
    function packageOf(directory) {
      let at = directory;
      while (at !== root && at.startsWith(root) && !packageDirectories.has(at)) at = nodePath.dirname(at);
      return at;
    }
    /** a config may extend one of a workspace package, which an install links into node_modules and a checkout does not have */
    const linked = (path) => path.replace(/^.*\/node_modules\/((?:@[^/]+\/)?[^/]+)/, (at, name) => packages.get(name)?.directory ?? at);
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
        parsed.set(path, { aliases: aliasesIn(options), files: new Set(fileNames), references: projectReferences.map((reference) => ts.resolveProjectReferencePath(reference)) });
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
      const found = Object.entries(paths ?? {})
        .map(([pattern, to]) => ({ pattern, to: [to].flat().filter((path) => typeof path === 'string').map((path) => nodePath.resolve(baseUrl ?? pathsBasePath, path)) }));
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
      if (specifier.startsWith('.')) return sourceAt(nodePath.resolve(nodePath.dirname(from), specifier));
      for (const { pattern, to } of aliasesOf(from)) {
        const star = pattern.indexOf('*');
        const matches = star < 0 ? specifier === pattern : specifier.startsWith(pattern.slice(0, star)) && specifier.endsWith(pattern.slice(star + 1));
        if (matches) {
          const matched = star < 0 ? '' : specifier.slice(star, specifier.length - (pattern.length - star - 1));
          for (const path of to) {
            const found = sourceAt(path.replace('*', matched));
            if (found) return found;
          }
        }
      }
      const steps = specifier.split('/');
      const name = steps.slice(0, specifier.startsWith('@') ? 2 : 1).join('/');
      const owner = packages.get(name);
      return owner ? inPackage(owner, steps.slice(name.split('/').length).join('/')) : undefined;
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
      getScriptSnapshot: (path) => (known.has(path) || nodePath.basename(path).startsWith('lib.')) && fs.existsSync(path) ? snapshotOf(path) : undefined,
      getCurrentDirectory: () => root,
      getCompilationSettings: () => options,
      getDefaultLibFileName: (settings) => nodePath.join(nodePath.dirname(require.resolve(process.argv[2])), ts.getDefaultLibFileName(settings)),
      fileExists: (path) => known.has(path),
      readFile: () => undefined,
      resolveModuleNameLiterals: (literals, from) => literals.map(({ text }) => {
        const found = resolve(text, from);
        return { resolvedModule: found && { resolvedFileName: found, extension: found.endsWith('.d.ts') ? '.d.ts' : nodePath.extname(found), isExternalLibraryImport: false } };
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
      const { parent } = node;
      /** store.save, const { save } = store and { save } name what they use, every other name is a declaration's own */
      const declares = parent.name === node && !(ts.isPropertyAccessExpression(parent) || ts.isBindingElement(parent) || ts.isShorthandPropertyAssignment(parent));
      if (declares || ts.isConstructorDeclaration(parent) || ts.isExportAssignment(parent)) return false;
      for (let at = node; at; at = at.parent) {
        if (MENTIONS.has(at.kind)) return false;
        /** the compiler counts save<Order> as a type, with or without a call around it */
        if (ts.isTypeNode(at) && !ts.isExpressionWithTypeArguments(at)) return false;
        if (ts.isCallExpression(at) || ts.isStatement(at)) return true;
      }
      return true;
    }
    const read = new Map();
    function unitsOf(path) {
      if (!read.has(path)) read.set(path, units.collect(service.getProgram().getSourceFile(path)));
      return read.get(path);
    }
    /** the calls of the unit whose name stands at the position, each caller once with every place it calls from */
    function callers(path, position) {
      const byCaller = new Map();
      const names = units.listedBy(units.nodeAt(service.getProgram().getSourceFile(path), position));
      for (const symbol of names.flatMap((name) => service.findReferences(path, name.getStart()) ?? [])) {
        for (const reference of symbol.references) {
          const at = reference.textSpan.start;
          /** module.exports is listed where it is assigned, and not as a definition */
          if (reference.isDefinition || (reference.fileName === path && at === position)) continue;
          const sf = service.getProgram().getSourceFile(reference.fileName);
          const node = units.nodeAt(sf, at);
          /** a /// <reference> to a file is listed for what the file exports as a whole, and no token stands there */
          if (!ts.isToken(node) || !uses(node)) continue;
          const unit = unitsOf(reference.fileName).filter(({ range }) => range.getStart(sf) <= at && at < range.end).at(-1);
          if (reference.fileName === path && unit && unit.nameNode?.getStart(sf) === position) continue;
          const key = `${reference.fileName}\0${unit ? unit.range.getStart(sf) : ''}`;
          if (!byCaller.has(key)) {
            const range = unit?.range ?? sf;
            byCaller.set(key, {
              path: reference.fileName, name: unit?.name, container: unit?.container ?? [], kind: unit?.kind ?? 'MODULE',
              ...span(sf, range.getStart(sf), range.end), callSites: [],
            });
          }
          byCaller.get(key).callSites.push(span(sf, at, at + reference.textSpan.length));
        }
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
