'use strict';

/**
 * Answers the questions the review's agents ask about one symbol, from the work tree as one TypeScript program: who uses
 * it, where it is declared, what implements it. A question names a file, a line and a name as written there. One that
 * cannot be answered is refused with what the agent can do instead, never answered with an empty list: "nothing calls
 * it" has to mean that the compiler looked and found nothing.
 */
module.exports = function (ts, units) {
  const LINES_BEFORE = 3;
  /** enough for a function of ordinary length to show whole */
  const LINES_AFTER = 40;
  const MAX_LINE_LENGTH = 240;
  /**
   * A name can have hundreds of declarations, an answer lists the first 40, and OpenCode cuts one that is longer than
   * 51,200 bytes. So past the first figure each is shown with the second's lines: an agent sees which one it means, and
   * asks again with its file and line.
   */
  const MAX_SHOWN_WHOLE = 3;
  const LINES_AFTER_OF_MANY = 6;
  /** the compiler's, whose line numbers the answers carry */
  const LINE_BREAK = /\r\n|[\r\n\p{Line_Separator}\p{Paragraph_Separator}]/u;
  /** alone or after what qualifies it: total, order.total, this.#load */
  const NAME = /^(?:(?<qualifier>.+)\.)?(?<name>#?[\p{ID_Start}$_][\p{ID_Continue}$]*)$/u;
  const K = ts.SyntaxKind;
  const PASSING_ON = new Set([ts.ScriptElementKind.alias, ts.ScriptElementKind.moduleElement]);
  /** the words of the language that name what they declare, a constructor and a default export */
  const WORDS = new Set([K.ConstructorKeyword, K.DefaultKeyword]);

  /**
   * @param known the absolute paths of the repository's own sources
   * @param written the text of a source by its path
   * @param callers the callers of a unit by its name's position
   */
  return function navigation(service, known, written, callers) {
    const source = (path) => service.getProgram().getSourceFile(path);
    const lineOf = (sf, position) => sf.getLineAndCharacterOfPosition(position).line + 1;
    const pathOf = (node) => node.getSourceFile().fileName;

    function parts(symbol) {
      const match = NAME.exec(symbol.trim());
      if (match) return match.groups;
      throw refused(`\`${symbol}\` is no name: give the symbol's name alone, or after its qualifier as in \`order.total\`,`
        + ' without arguments, brackets or operators');
    }
    /** the name nearest to the line asked about: an agent counts lines from a diff or an older listing, and is often a few off */
    function locate(path, line, symbol) {
      const { qualifier, name } = parts(symbol);
      const sf = source(path);
      const found = [];
      const visit = (node) => {
        if (ts.isJSDoc(node)) return;
        if (isWritten(node, name) && (!qualifier || isQualified(node, qualifier))) {
          const start = node.getStart(sf);
          found.push({ sf, node, start, line: lineOf(sf, start) });
        }
        node.getChildren(sf).forEach(visit);
      };
      visit(sf);
      const away = (at) => Math.abs(at.line - line);
      return found.sort((a, b) => away(a) - away(b)).at(0);
    }
    /** order?.total, or with the dot on a line of its own, is asked for as order.total */
    function isQualified(node, qualifier) {
      const before = node.getSourceFile().text.slice(0, node.getStart());
      return before.replace(/\s*\??\.\s*$/, '.').endsWith(`${qualifier}.`);
    }
    /**
     * Whether the token is the name as a declaration or a use writes it. A member's name can be a string, as in
     * { 'save': run }, ['save']() { ... } and store['save'].
     */
    function isWritten(node, name) {
      const { parent } = node;
      if (WORDS.has(node.kind)) return node.getText() === name && !ts.isDefaultClause(parent);
      if (ts.isStringLiteralLike(node)) {
        const isMember = ts.isComputedPropertyName(parent) || parent.argumentExpression === node || (parent.name === node && !ts.isModuleDeclaration(parent));
        return isMember && node.text === name;
      }
      return (ts.isIdentifier(node) || ts.isPrivateIdentifier(node)) && node.text === name;
    }
    function located(path, line, symbol) {
      const at = locate(path, line, symbol);
      if (!at) throw refused(`\`${symbol}\` is not written anywhere in ${path} outside its comments and strings: name a symbol as the file writes it`);
      return at;
    }
    /**
     * Where the repository declares the symbol, each time as the token the compiler lists the declaration by. A name that
     * comes from a package or from the language itself has no declaration here, and a search from it would find this
     * file's own uses and pass them for all of them.
     */
    function declared(at, symbol) {
      const names = definitions(at.sf.fileName, at.start).filter((name) => !isImported(name));
      const file = names.find(ts.isSourceFile);
      if (file) throw refused(`\`${symbol}\` is everything ${file.fileName} exports: read that file, or ask for one of the names it exports`);
      if (names.length > 0) return new Set(names);
      const from = importedFrom(at);
      if (from) {
        throw refused(`\`${symbol}\` is imported from '${from}', which is no TypeScript or JavaScript source of this repository:`
          + ' read it there (a package is under node_modules) or grep the repository for its name');
      }
      throw refused(`\`${symbol}\` has no declaration in this repository that the compiler can look it up by: grep the repository for its name`);
    }
    /**
     * The tokens whose uses are those of the symbol. A subclass uses a class by super(), which the compiler lists for the
     * constructor alone. From new Card() it leads to the constructor that runs, which Card can have from another class.
     */
    function usedBy(at, symbol) {
      const names = [...declared(at, symbol)];
      if (at.node.kind === K.ConstructorKeyword && ts.isClassExpression(at.node.parent.parent)) {
        throw refused('the compiler does not lead from the constructor of a class expression to its uses: ask for the name the class is bound to');
      }
      const classes = names.filter(({ parent }) => ts.isClassLike(parent));
      if (classes.length === 0) return names;
      return classes.flatMap((name) => [name, ...name.parent.members.filter(ts.isConstructorDeclaration).slice(0, 1).map(units.nameWithin)]).filter(Boolean);
    }
    /**
     * A use of import * as api leads to that import, and so does { save } to the import of save: only the import itself
     * leads to what it names, or nowhere when that is no source of this repository. So does export default save.
     */
    function definitions(path, position) {
      return shownAt(path, position)
        .map(nameOf)
        .filter(Boolean)
        .flatMap((name) => {
          const isItself = pathOf(name) === path && name.getStart() === position;
          return isPassedOn(name) && !isItself ? definitions(pathOf(name), name.getStart()) : [name];
        });
    }
    /** the declarations in this repository, as the compiler shows them */
    function shownAt(path, position) {
      return (service.getDefinitionAtPosition(path, position) ?? []).filter(({ fileName }) => known.has(fileName));
    }
    /**
     * The compiler lists a function's uses by what it is bound to, but shows the function as a whole, as in a class's
     * load = () => ..., or by a name that only the function itself can use, as in load = function run() { ... }. It shows
     * the function that memoize returns for load = memoize(...) too, which has neither: that one starts with its first
     * parameter, whose uses are not those of load.
     */
    function nameOf({ fileName, textSpan: { start, length } }) {
      const sf = source(fileName);
      const token = units.nodeAt(sf, start);
      const shown = ts.findAncestor(token, (node) => node.getStart(sf) === start && node.end === start + length) ?? token;
      const declaration = shown.parent?.name === shown ? shown.parent : shown;
      if (units.isFunction(declaration)) {
        const name = boundTo(declaration) ?? declaration.name;
        return name && units.nameWithin(name);
      }
      /** of module.exports it shows the second word */
      return units.nameWithin(ts.isPropertyAccessExpression(declaration) ? declaration : shown);
    }
    /** nothing for a function that is only part of what a name holds, as in load = function () { ... }.bind(store) */
    function boundTo(fn) {
      const { parent } = fn;
      if (ts.isExportAssignment(parent)) return parent;
      if (ts.isBinaryExpression(parent) && parent.operatorToken.kind === K.EqualsToken) return parent.left;
      return parent.initializer === fn ? parent.name : undefined;
    }
    /** every signature of an overloaded function names it, and the compiler leads to one of them */
    function signatures(name) {
      if (!ts.isFunctionLike(name.parent)) return [name];
      return name.parent.symbol.declarations.filter(ts.isFunctionLike).map((declaration) => units.nameWithin(declaration.name ?? declaration));
    }
    function isPassedOn(name) {
      return isImported(name) || (name.parent?.expression === name && ts.isExportAssignment(name.parent));
    }
    /** import sum = Tools.sum gives a second name to what the file already has, and imports nothing */
    function isImported(node) {
      return Boolean(ts.findAncestor(node, (at) => ts.isImportDeclaration(at) || (ts.isImportEqualsDeclaration(at) && ts.isExternalModuleReference(at.moduleReference))));
    }
    /** an import, an export or a require, or the path it names; a renamed one has the kind of what it names instead of its own */
    function passesOn(found) {
      const name = nameOf(found);
      return PASSING_ON.has(found.kind) || (name && ts.isImportOrExportSpecifier(name.parent));
    }
    /** what a name, or the value it is a member of, is imported from, unless that is a source of this repository */
    function importedFrom({ sf, node }) {
      let root = node;
      while (ts.isPropertyAccessExpression(root.parent) && root.parent.name === root) root = root.parent.expression;
      return sf.statements
        .filter((statement) => ts.isImportDeclaration(statement) && statement.importClause && holds(statement.importClause, root.text))
        .map((statement) => statement.moduleSpecifier)
        .find((from) => shownAt(sf.fileName, from.getStart()).length === 0)?.text;
    }
    function holds(node, name) {
      return (ts.isIdentifier(node) && node.text === name) || ts.forEachChild(node, (inner) => holds(inner, name));
    }
    function isType({ parent }) {
      return Boolean(parent) && (ts.isInterfaceDeclaration(parent) || ts.isTypeAliasDeclaration(parent) || ts.isTypeParameterDeclaration(parent));
    }
    /** by path, for one question: a name can be declared or used thousands of times in one file */
    const linesOf = new Map();
    function place(path, line, member, before, after) {
      if (!linesOf.has(path)) linesOf.set(path, written.get(path).split(LINE_BREAK));
      const excerpt = linesOf.get(path).slice(Math.max(0, line - 1 - before), line + after).map((text) => text.slice(0, MAX_LINE_LENGTH)).join('\n');
      return { path, line, member, excerpt: before + after === 0 ? excerpt.trim() : excerpt };
    }
    const placeAt = (path, position, before = 0, after = 0) => place(path, lineOf(source(path), position), undefined, before, after);

    /** a name the file does not hold, looked for among everything the repository declares, a member as {Type.member} */
    function byName(symbol) {
      const { qualifier, name } = parts(symbol);
      const found = service.getNavigateToItems(name, undefined, undefined, true)
        .filter((item) => item.name === name && item.matchKind === 'exact' && known.has(item.fileName))
        .filter((item) => !qualifier || item.containerName === qualifier);
      const after = found.length > MAX_SHOWN_WHOLE ? LINES_AFTER_OF_MANY : LINES_AFTER;
      return found.map(({ fileName, textSpan }) => placeAt(fileName, textSpan.start, LINES_BEFORE, after));
    }
    const questions = {
      callers(at, symbol) {
        const names = usedBy(at, symbol);
        if (names.every(isType)) throw refused(`\`${symbol}\` is a type, so nothing calls it: find_references lists where it is used`);
        /** each signature of an overloaded function is a declaration, and all of them have the same callers */
        const lines = new Map();
        for (const caller of names.flatMap((name) => callers(pathOf(name), name.getStart()))) {
          const member = [...caller.container, caller.name].filter(Boolean).join('.') || undefined;
          for (const { startLine } of caller.callSites) {
            const line = [caller.path, startLine, member];
            lines.set(JSON.stringify(line), line);
          }
        }
        return [...lines.values()].map(([path, line, member]) => place(path, line, member, 0, 0));
      },
      references(at, symbol) {
        const names = new Set(usedBy(at, symbol).flatMap(units.listedBy).flatMap(signatures));
        const listed = new Set();
        const lines = new Map();
        for (const node of [at.node, ...names]) {
          /** an import of what export default save names leads to that line alone, and not to the uses of save beside it */
          if (listed.has(node)) continue;
          for (const { fileName, textSpan } of (service.findReferences(pathOf(node), node.getStart()) ?? []).flatMap(({ references }) => references)) {
            if (!known.has(fileName)) continue;
            const token = units.nodeAt(source(fileName), textSpan.start);
            listed.add(token);
            /** an import names the symbol for the uses below it, which are listed, and would double every file */
            if (names.has(token) || WORDS.has(token.kind) || isImported(token)) continue;
            const use = placeAt(fileName, textSpan.start);
            lines.set(JSON.stringify([fileName, use.line]), use);
          }
        }
        return [...lines.values()];
      },
      implementations(at, symbol) {
        const names = declared(at, symbol);
        /** nothing overrides a constructor, and the compiler shows the class for it with every subclass */
        if (at.node.kind === K.ConstructorKeyword) return [];
        return (service.getImplementationAtPosition(at.sf.fileName, at.start) ?? [])
          .filter(({ fileName }) => known.has(fileName))
          .filter((found) => !names.has(nameOf(found)) && !passesOn(found))
          .map(({ fileName, textSpan }) => placeAt(fileName, textSpan.start));
      },
      definitions: (at, symbol) => [...declared(at, symbol)].map((name) => placeAt(pathOf(name), name.getStart(), LINES_BEFORE, LINES_AFTER)),
    };

    return function ask({ question, path, line, symbol, timeout }) {
      try {
        if (!known.has(path)) throw refused(`${path} is no TypeScript or JavaScript source of this repository`);
        if (question === 'definitions' && !locate(path, line, symbol)) {
          const places = byName(symbol);
          if (places.length > 0) return { line: 0, places };
        }
        const at = located(path, line, symbol);
        return { line: at.line, places: questions[question](at, symbol) };
      } catch (error) {
        if (error.refusal) return { refused: error.message };
        if (error instanceof ts.OperationCanceledException) {
          return { refused: `the compiler did not find the ${question} of \`${symbol}\` within ${timeout / 1000} s: grep the repository for its name` };
        }
        throw error;
      } finally {
        linesOf.clear();
      }
    };
  };

  function refused(message) {
    return Object.assign(new Error(message), { refusal: true });
  }
};
