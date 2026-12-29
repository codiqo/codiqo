'use strict';

/**
 * Answers the questions the review's agents ask about one symbol, from the work tree as one TypeScript program: who uses
 * it, where it is declared, what implements it. A question names a file, a line and a name as written there. One that
 * cannot be answered is refused with what the agent can do instead, never answered with an empty list: "nothing calls
 * it" has to mean that the compiler looked and found nothing.
 */
module.exports = function (ts) {
  const LINES_BEFORE = 3;
  /** enough for a function of ordinary length to show whole */
  const LINES_AFTER = 40;
  const MAX_LINE_LENGTH = 240;
  const MAX_BY_NAME = 20;
  const NAME = /^(?:(.+)\.)?(#?[\p{ID_Start}$_][\p{ID_Continue}$]*)$/u;

  /** @param known the absolute paths of the repository's own sources; @param callers the callers of a unit by its name's position */
  return function navigation(service, known, callers) {
    const source = (path) => service.getProgram().getSourceFile(path);
    const lineOf = (sf, position) => sf.getLineAndCharacterOfPosition(position).line + 1;

    function parts(symbol) {
      const match = NAME.exec(symbol.trim());
      if (!match) throw refused(`\`${symbol}\` is no name: give the symbol's name alone, or after its qualifier as in \`order.total\`, without arguments, brackets or operators`);
      return { qualifier: match[1], name: match[2] };
    }
    /** the name nearest to the line asked about: an agent counts lines from a diff or an older listing, and is often a few off */
    function locate(path, line, symbol) {
      const { qualifier, name } = parts(symbol);
      const sf = source(path);
      let best;
      (function visit(node) {
        if ((ts.isIdentifier(node) || ts.isPrivateIdentifier(node)) && node.text === name) {
          const start = node.getStart(sf);
          if (!qualifier || sf.text.slice(0, start).replace(/\s*\??\.\s*$/, '.').endsWith(`${qualifier}.`)) {
            const away = Math.abs(lineOf(sf, start) - line);
            if (!best || away < best.away) best = { sf, node, start, away, line: lineOf(sf, start) };
          }
        }
        ts.forEachChild(node, visit);
      })(sf);
      return best;
    }
    function located(path, line, symbol) {
      const at = locate(path, line, symbol);
      if (!at) throw refused(`\`${symbol}\` is not written anywhere in ${path} outside its comments and strings: name a symbol as the file writes it`);
      return at;
    }
    /**
     * Where the repository declares the symbol. A name that comes from a package or from the language itself has no
     * declaration here, and a search from it would find this file's own uses and pass them for all of them.
     */
    function declared(at, symbol) {
      const found = (service.getDefinitionAtPosition(at.sf.fileName, at.start) ?? []).filter(({ fileName, textSpan }) => known.has(fileName) && !isImported(fileName, textSpan.start));
      if (found.length > 0) return found;
      const from = importedFrom(at);
      const where = from ? `is imported from '${from}', which is no source of this repository: read the package under node_modules, where the install put it,` : 'is declared by no source of this repository:';
      throw refused(`\`${symbol}\` ${where} or grep the repository for its name`);
    }
    const declaredAt = (at, symbol) => new Set(declared(at, symbol).map(({ fileName, textSpan }) => `${fileName}:${textSpan.start}`));
    function isImported(path, position) {
      return Boolean(ts.findAncestor(nodeAt(source(path), position), ts.isImportDeclaration));
    }
    function importedFrom({ sf, node }) {
      let root = node;
      while (ts.isPropertyAccessExpression(root.parent) && root.parent.name === root) root = root.parent.expression;
      for (const statement of sf.statements) {
        if (!ts.isImportDeclaration(statement) || !statement.importClause) continue;
        let names = false;
        (function visit(inner) {
          if (ts.isIdentifier(inner) && inner.text === root.text) names = true;
          ts.forEachChild(inner, visit);
        })(statement.importClause);
        if (names) return statement.moduleSpecifier.text;
      }
      return undefined;
    }
    function nodeAt(sf, position) {
      let found = sf;
      for (;;) {
        const child = found.getChildren(sf).find((inner) => inner.getStart(sf) <= position && position < inner.end);
        if (!child) return found;
        found = child;
      }
    }
    function isType(path, position) {
      const { parent } = nodeAt(source(path), position);
      if (!parent) return false;
      return ts.isInterfaceDeclaration(parent) || ts.isTypeAliasDeclaration(parent) || ts.isTypeParameterDeclaration(parent);
    }
    function place(path, line, member, before, after) {
      const lines = source(path).text.split(/\r?\n/);
      const excerpt = lines.slice(Math.max(0, line - 1 - before), line + after).map((text) => text.slice(0, MAX_LINE_LENGTH)).join('\n');
      return { path, line, member, excerpt: before + after === 0 ? excerpt.trim() : excerpt };
    }
    const shown = ({ fileName, textSpan }) => place(fileName, lineOf(source(fileName), textSpan.start), undefined, LINES_BEFORE, LINES_AFTER);

    /** a name the file does not hold, looked for among everything the repository declares, a member as {Type.member} */
    function byName(symbol) {
      const { qualifier, name } = parts(symbol);
      return service.getNavigateToItems(name, undefined, undefined, true)
        .filter((item) => item.name === name && item.matchKind === 'exact' && known.has(item.fileName))
        .filter((item) => !qualifier || item.containerName === qualifier)
        .slice(0, MAX_BY_NAME)
        .map(shown);
    }
    const questions = {
      callers(at, symbol) {
        const from = declared(at, symbol);
        if (from.every(({ fileName, textSpan }) => isType(fileName, textSpan.start))) throw refused(`\`${symbol}\` is a type, so nothing calls it: find_references lists where it is used`);
        return from.flatMap(({ fileName, textSpan }) => callers(fileName, textSpan.start))
          .flatMap((caller) => caller.callSites.map(({ startLine }) => place(caller.path, startLine, [...caller.container, caller.name].filter(Boolean).join('.') || undefined, 0, 0)));
      },
      /** an import names the symbol for the uses below it, which are listed, and would double every file */
      references(at, symbol) {
        const own = declaredAt(at, symbol);
        const lines = new Map();
        for (const { references } of service.findReferences(at.sf.fileName, at.start) ?? []) {
          for (const { fileName, textSpan } of references) {
            if (own.has(`${fileName}:${textSpan.start}`) || !known.has(fileName) || isImported(fileName, textSpan.start)) continue;
            const found = place(fileName, lineOf(source(fileName), textSpan.start), undefined, 0, 0);
            lines.set(`${fileName}:${found.line}`, found);
          }
        }
        return [...lines.values()];
      },
      implementations(at, symbol) {
        const own = declaredAt(at, symbol);
        return (service.getImplementationAtPosition(at.sf.fileName, at.start) ?? [])
          .filter(({ fileName, textSpan }) => known.has(fileName) && !own.has(`${fileName}:${textSpan.start}`))
          .map(({ fileName, textSpan }) => place(fileName, lineOf(source(fileName), textSpan.start), undefined, 0, 0));
      },
      definitions: (at, symbol) => declared(at, symbol).map(shown),
    };

    return function ask({ question, path, line, symbol }) {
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
        throw error;
      }
    };
  };

  function refused(message) {
    return Object.assign(new Error(message), { refusal: true });
  }
};
