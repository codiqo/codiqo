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
  const navigation = require('./navigation.cjs')(ts);
  const K = ts.SyntaxKind;
  const EXTENSIONS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs', '.d.ts'];
  const EMITTED = /\.(d\.[cm]?ts|[cm]?jsx?)$/;
  /** where a package's build puts what its sources directory holds: dist/index.js, dist/types/index.d.ts, dist/esm/index.js */
  const OUTPUT = /^(dist|build|lib|out)\/((types|esm|cjs|client|server)\/)?/;
  const CONFIGS = ['tsconfig.json', 'jsconfig.json'];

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
      for (const extension of EXTENSIONS) if (known.has(`${stem}/index${extension}`)) return `${stem}/index${extension}`;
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
        const found = sourceAt(nodePath.join(directory, candidate));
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
    const configs = new Map();
    /** the path aliases of the nearest tsconfig above a directory, through what it extends; an unreadable one has none */
    function aliases(directory) {
      if (configs.has(directory)) return configs.get(directory);
      let found = [];
      const config = CONFIGS.map((name) => nodePath.join(directory, name)).find((path) => fs.existsSync(path));
      if (config) found = pathsOf(config, new Set());
      else if (directory !== root && directory.startsWith(root)) found = aliases(nodePath.dirname(directory));
      configs.set(directory, found);
      return found;
    }
    function pathsOf(config, visited) {
      if (visited.has(config) || !fs.existsSync(config)) return [];
      visited.add(config);
      const { config: content } = ts.readConfigFile(config, ts.sys.readFile);
      const directory = nodePath.dirname(config);
      const options = content?.compilerOptions ?? {};
      if (options.paths) {
        const base = nodePath.resolve(directory, options.baseUrl ?? '.');
        return Object.entries(options.paths).map(([pattern, to]) => ({ pattern, to: to.map((path) => nodePath.resolve(base, path)) }));
      }
      /**
       * a config may hold nothing but references to the ones that compile its sources, as a new Vite project's does; one
       * of another package has aliases that say nothing of this one
       */
      const others = [content?.extends ?? []].flat().map((parent) => configNamed(parent, directory));
      others.push(...(content?.references ?? []).map(({ path }) => configNamed(`./${path}`, directory)).filter((path) => path && packageOf(nodePath.dirname(path)) === packageOf(directory)));
      for (const other of others) {
        const inherited = other ? pathsOf(other, visited) : [];
        if (inherited.length > 0) return inherited;
      }
      return [];
    }
    /** a config named by its path, a directory or the .json left out included, or as a file of a workspace package */
    function configNamed(name, directory) {
      let path = nodePath.resolve(directory, name);
      if (!name.startsWith('.')) {
        const owner = [...packages.keys()].find((key) => name === key || name.startsWith(`${key}/`));
        if (!owner) return undefined;
        path = nodePath.join(packages.get(owner).directory, name.slice(owner.length));
      }
      return [path, `${path}.json`, nodePath.join(path, 'tsconfig.json')].find((candidate) => fs.statSync(candidate, { throwIfNoEntry: false })?.isFile());
    }

    const resolved = new Map();
    function resolve(specifier, from) {
      const directory = nodePath.dirname(from);
      const key = `${directory}\0${specifier}`;
      if (!resolved.has(key)) resolved.set(key, lookUp(specifier, directory));
      return resolved.get(key);
    }
    function lookUp(specifier, directory) {
      if (specifier.startsWith('.')) return sourceAt(nodePath.resolve(directory, specifier));
      for (const { pattern, to } of aliases(directory)) {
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

    const options = {
      allowJs: true, checkJs: false, noEmit: true, skipLibCheck: true, strict: true, types: [],
      target: ts.ScriptTarget.ESNext, module: ts.ModuleKind.ESNext, moduleResolution: ts.ModuleResolutionKind.Bundler,
      jsx: ts.JsxEmit.Preserve, lib: ['lib.esnext.d.ts', 'lib.dom.d.ts'], maxNodeModuleJsDepth: 0,
    };
    const service = ts.createLanguageService({
      getScriptFileNames: () => files,
      getScriptVersion: () => '1',
      getScriptSnapshot: (path) => (known.has(path) || nodePath.basename(path).startsWith('lib.')) && fs.existsSync(path) ? ts.ScriptSnapshot.fromString(fs.readFileSync(path, 'utf8')) : undefined,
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
     * functions of a component tree are reached. An import, a re-export and a type are no use of it.
     */
    function uses(node) {
      if (ts.isExportAssignment(node.parent)) return false;
      for (let at = node; at; at = at.parent) {
        if (ts.isImportDeclaration(at) || ts.isExportDeclaration(at) || ts.isTypeNode(at) || ts.isJsxClosingElement(at)) return false;
        if (ts.isStatement(at)) return true;
      }
      return true;
    }
    function tokenAt(sf, position) {
      let found = sf;
      for (;;) {
        const child = found.getChildren(sf).find((inner) => inner.getStart(sf) <= position && position < inner.end);
        if (!child) return found;
        found = child;
      }
    }
    const read = new Map();
    function unitsOf(path) {
      if (!read.has(path)) read.set(path, units.collect(service.getProgram().getSourceFile(path)));
      return read.get(path);
    }
    /** the calls of the unit whose name stands at the position, each caller once with every place it calls from */
    function callers(path, position) {
      const byCaller = new Map();
      for (const symbol of service.findReferences(path, position) ?? []) {
        for (const reference of symbol.references) {
          if (reference.isDefinition) continue;
          const sf = service.getProgram().getSourceFile(reference.fileName);
          const node = tokenAt(sf, reference.textSpan.start);
          /** a mention in a comment ({@link save}) is a reference too, but no token stands there, and nothing calls from it */
          if (!ts.isToken(node) || !uses(node)) continue;
          const at = reference.textSpan.start;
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
    service.getProgram();
    return { callers, resolve, navigate: navigation(service, known, callers) };
  };
};
