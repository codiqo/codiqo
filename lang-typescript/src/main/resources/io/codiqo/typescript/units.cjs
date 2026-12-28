'use strict';

/**
 * The code units of one TypeScript or JavaScript file and their metrics, read from the syntax tree alone. Nothing here
 * needs the project's dependencies, its Node version or its own TypeScript, so a commit of any age is read the same way.
 *
 * A unit is a function someone named: a function declaration, a member of a class or of an object bound to a module
 * constant, a constant holding a function or a call that takes one (memo(...), create(...)), and a test or hook of a
 * test file. A function nested in a unit belongs to it, as a lambda belongs to its Java method: a component's handlers
 * are part of the component, and a changed line is billed once.
 */
module.exports = function (ts) {
  const K = ts.SyntaxKind;
  /** calls whose callback groups units instead of being one: their title becomes a step of the units' container */
  const GROUPS = new Set(['describe', 'suite', 'context']);
  const LOOPS = new Set([K.ForStatement, K.ForInStatement, K.ForOfStatement, K.WhileStatement, K.DoStatement]);
  const LITERALS = new Set([K.StringLiteral, K.NumericLiteral, K.BigIntLiteral, K.RegularExpressionLiteral, K.NoSubstitutionTemplateLiteral, K.TemplateHead, K.TemplateMiddle, K.TemplateTail, K.JsxText]);
  const LOGICAL = new Set([K.AmpersandAmpersandToken, K.BarBarToken, K.QuestionQuestionToken]);
  /** counts past this say nothing more, and an unbounded product leaves the range a JSON number holds exactly */
  const NPATH_CAP = 1e9;

  function scriptKind(path) {
    if (/\.[cm]?ts$/.test(path)) return ts.ScriptKind.TS;
    return /\.tsx$/.test(path) ? ts.ScriptKind.TSX : ts.ScriptKind.JSX;
  }
  function source(path, text) {
    return ts.createSourceFile(path, text, ts.ScriptTarget.Latest, true, scriptKind(path));
  }

  const isFunction = (node) => ts.isArrowFunction(node) || ts.isFunctionExpression(node);
  function unwrap(node) {
    while (node && (ts.isParenthesizedExpression(node) || ts.isAsExpression(node) || ts.isSatisfiesExpression(node) || ts.isNonNullExpression(node) || ts.isTypeAssertionExpression(node))) {
      node = node.expression;
    }
    return node;
  }
  /** the function a call takes, straight or through another call: memo(forwardRef(() => ...)) */
  function callback(call) {
    for (const argument of call.arguments ?? []) {
      const value = unwrap(argument);
      if (isFunction(value)) return value;
      if (ts.isCallExpression(value)) {
        const nested = callback(value);
        if (nested) return nested;
      }
    }
    return undefined;
  }
  function literal(node) {
    if (!node) return undefined;
    if (ts.isStringLiteralLike(node)) return node.text;
    return ts.isTemplateExpression(node) ? node.getText().slice(1, -1) : undefined;
  }
  function calleeText(node) {
    if (ts.isIdentifier(node)) return node.text;
    if (ts.isPropertyAccessExpression(node)) return `${calleeText(node.expression)}.${node.name.text}`;
    if (ts.isCallExpression(node)) return calleeText(node.expression);
    if (ts.isTaggedTemplateExpression(node)) return calleeText(node.tag);
    return 'call';
  }
  function memberName(name) {
    if (!name) return undefined;
    if (ts.isComputedPropertyName(name)) return `[${name.expression.getText()}]`;
    return ts.isStringLiteralLike(name) || ts.isNumericLiteral(name) ? name.text : name.getText();
  }

  function collect(sf) {
    const found = [];
    const add = (kind, name, container, range, fn, body, nameNode) => found.push({ kind, name, container, range, fn, body: body ?? range, nameNode });

    function classMembers(node, name, container) {
      const inner = [...container, name];
      for (const member of node.members) {
        if (ts.isConstructorDeclaration(member) && member.body) {
          add('CONSTRUCTOR', 'constructor', inner, member, member, member.body, member);
        } else if ((ts.isMethodDeclaration(member) || ts.isAccessor(member)) && member.body) {
          const accessor = ts.isGetAccessor(member) ? 'get ' : ts.isSetAccessor(member) ? 'set ' : '';
          add('METHOD', accessor + memberName(member.name), inner, member, member, member.body, member.name);
        } else if (ts.isClassStaticBlockDeclaration(member)) {
          add('METHOD', 'static', inner, member, undefined, member.body);
        } else if (ts.isPropertyDeclaration(member) && member.initializer) {
          value(member.initializer, memberName(member.name), inner, member, member.name, 'METHOD');
        }
      }
    }
    function objectMembers(node, container) {
      for (const member of node.properties) {
        if ((ts.isMethodDeclaration(member) || ts.isAccessor(member)) && member.body) {
          add('METHOD', memberName(member.name), container, member, member, member.body, member.name);
        } else if (ts.isPropertyAssignment(member)) {
          value(member.initializer, memberName(member.name), container, member, member.name, 'METHOD');
        }
      }
    }
    /** what a name is bound to; range is the whole statement or member, so its modifiers and its name are billed to it */
    function value(node, name, container, range, nameNode, kind) {
      const bound = unwrap(node);
      if (isFunction(bound)) {
        add(kind, name, container, range, bound, bound.body, nameNode);
      } else if (ts.isClassExpression(bound)) {
        classMembers(bound, name, container);
      } else if (ts.isObjectLiteralExpression(bound)) {
        objectMembers(bound, [...container, name]);
      } else if (ts.isCallExpression(bound) || ts.isNewExpression(bound)) {
        const fn = callback(bound);
        if (fn) {
          add(kind, name, container, range, fn, bound, nameNode);
        } else {
          for (const argument of bound.arguments ?? []) {
            const inner = unwrap(argument);
            if (ts.isObjectLiteralExpression(inner)) objectMembers(inner, [...container, name]);
          }
        }
      }
    }
    function statement(node, container) {
      if (ts.isFunctionDeclaration(node)) {
        if (node.body) add('FUNCTION', node.name?.text ?? 'default', container, node, node, node.body, node.name ?? node);
      } else if (ts.isClassDeclaration(node)) {
        classMembers(node, node.name?.text ?? 'default', container);
      } else if (ts.isVariableStatement(node)) {
        const single = node.declarationList.declarations.length === 1;
        for (const declaration of node.declarationList.declarations) {
          if (declaration.initializer && ts.isIdentifier(declaration.name)) {
            value(declaration.initializer, declaration.name.text, container, single ? node : declaration, declaration.name, 'FUNCTION');
          }
        }
      } else if (ts.isExportAssignment(node)) {
        value(node.expression, 'default', container, node, node, 'FUNCTION');
      } else if (ts.isModuleDeclaration(node) && node.body && ts.isModuleBlock(node.body)) {
        node.body.statements.forEach((inner) => statement(inner, [...container, node.name.text]));
      } else if (ts.isExpressionStatement(node)) {
        call(node, container);
      } else if (ts.isBlock(node) || LOOPS.has(node.kind) || ts.isIfStatement(node)) {
        ts.forEachChild(node, (inner) => { if (ts.isStatement(inner)) statement(inner, container); });
      }
    }
    /** a statement that calls with a callback: a test, a hook, a mock, a route handler */
    function call(node, container) {
      const expression = unwrap(node.expression);
      if (ts.isBinaryExpression(expression) && expression.operatorToken.kind === K.EqualsToken) {
        value(expression.right, expression.left.getText(), container, node, expression.left, 'FUNCTION');
        return;
      }
      if (!ts.isCallExpression(expression)) return;
      const fn = callback(expression);
      if (!fn) return;
      const callee = calleeText(expression.expression);
      const title = literal(expression.arguments[0]);
      if (GROUPS.has(callee.split('.')[0]) && fn.body && ts.isBlock(fn.body)) {
        fn.body.statements.forEach((inner) => statement(inner, [...container, title ?? callee]));
      } else {
        add('FUNCTION', title === undefined ? callee : `${callee}("${title}")`, container, node, fn, fn.body);
      }
    }

    sf.statements.forEach((node) => statement(node, []));
    return found;
  }

  /** the comments of a file, as spans in order: JSX text and string contents are never taken for one */
  function comments(sf) {
    const spans = new Map();
    const read = (position) => {
      for (const range of [...(ts.getLeadingCommentRanges(sf.text, position) ?? []), ...(ts.getTrailingCommentRanges(sf.text, position) ?? [])]) {
        spans.set(range.pos, range.end);
      }
    };
    const visit = (node) => {
      const children = node.getChildren(sf);
      if (children.length === 0) {
        if (node.kind !== K.JsxText) {
          read(node.pos);
          if (node.parent?.kind !== K.JsxText && node.kind !== K.JsxTextAllWhiteSpaces) trailing(node);
        }
        return;
      }
      children.forEach(visit);
    };
    /** a trailing comment after a token whose next sibling is JSX text would be that text */
    const trailing = (node) => {
      if (node.kind !== K.GreaterThanToken && node.kind !== K.CloseBraceToken) {
        for (const range of ts.getTrailingCommentRanges(sf.text, node.end) ?? []) spans.set(range.pos, range.end);
      }
    };
    visit(sf);
    return [...spans].sort((a, b) => a[0] - b[0]);
  }
  /** for each line of the file, whether [from, to) holds code and whether it holds a comment on it */
  function lineCounts(sf, spans, from, to) {
    const starts = sf.getLineStarts();
    const first = sf.getLineAndCharacterOfPosition(from).line;
    const last = sf.getLineAndCharacterOfPosition(to).line;
    let code = 0;
    let comment = 0;
    let index = spans.findIndex((span) => span[1] > from);
    if (index < 0) index = spans.length;
    for (let line = first; line <= last; line++) {
      const start = Math.max(starts[line], from);
      const end = Math.min(starts[line + 1] ?? sf.text.length, to);
      while (index < spans.length && spans[index][1] <= start) index++;
      let hasCode = false;
      let hasComment = false;
      let position = start;
      for (let i = index; i < spans.length && spans[i][0] < end; i++) {
        hasComment = true;
        hasCode ||= /\S/.test(sf.text.slice(position, Math.max(position, spans[i][0])));
        position = Math.max(position, spans[i][1]);
      }
      hasCode ||= position < end && /\S/.test(sf.text.slice(position, end));
      if (hasCode) code++;
      if (hasComment) comment++;
    }
    return [code, comment];
  }

  /** a call whose receiver is a call too continues a fluent chain, which is one operation however long it is */
  function isChained(node) {
    return ts.isPropertyAccessExpression(node.expression) && ts.isCallExpression(unwrap(node.expression.expression));
  }
  const isComponentTag = (tag) => ts.isPropertyAccessExpression(tag) || (ts.isIdentifier(tag) && /^[A-Z]/.test(tag.text));
  const isJsx = (node) => { const inner = unwrap(node); return ts.isJsxElement(inner) || ts.isJsxSelfClosingElement(inner) || ts.isJsxFragment(inner); };

  function measure(sf, unit, imported) {
    let cyclo = 1;
    let cognitive = 0;
    let ncss = 1;
    const invocations = [];
    const uses = new Set();
    const line = (node) => sf.getLineAndCharacterOfPosition(node.getStart(sf)).line + 1;

    function visit(node, nesting) {
      if (ts.isTypeNode(node)) return;
      const kind = node.kind;
      if (ts.isStatement(node) && !ts.isBlock(node) && kind !== K.EmptyStatement) ncss++;
      if (kind === K.Identifier && imported.has(node.text)) uses.add(node.text);

      if (ts.isCallExpression(node) || ts.isNewExpression(node)) {
        if (ts.isNewExpression(node) || !isChained(node)) invocations.push(line(node));
      } else if (ts.isTaggedTemplateExpression(node)) {
        invocations.push(line(node));
      } else if ((ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node)) && isComponentTag(node.tagName)) {
        invocations.push(line(node));
      }

      if (ts.isIfStatement(node)) {
        const isElseIf = ts.isIfStatement(node.parent) && node.parent.elseStatement === node;
        cyclo++;
        cognitive += isElseIf ? 1 : 1 + nesting;
        const inner = isElseIf ? nesting : nesting + 1;
        visit(node.expression, nesting);
        visit(node.thenStatement, inner);
        if (node.elseStatement) {
          if (ts.isIfStatement(node.elseStatement)) {
            visit(node.elseStatement, inner);
          } else {
            ncss++;
            cognitive++;
            visit(node.elseStatement, inner);
          }
        }
        return;
      }
      if (LOOPS.has(kind) || kind === K.ConditionalExpression || kind === K.SwitchStatement || kind === K.CatchClause) {
        if (kind !== K.SwitchStatement) cyclo++;
        if (kind === K.CatchClause) ncss++;
        cognitive += 1 + nesting;
        ts.forEachChild(node, (child) => visit(child, nesting + 1));
        return;
      }
      if (kind === K.CaseClause) cyclo++;
      if (kind === K.CaseClause || kind === K.DefaultClause) ncss++;
      if (kind === K.ThrowStatement) cyclo++;
      if ((ts.isBreakStatement(node) || ts.isContinueStatement(node)) && node.label) cognitive++;
      if (ts.isBinaryExpression(node) && LOGICAL.has(node.operatorToken.kind)) {
        cyclo++;
        const operator = node.operatorToken.kind;
        const outer = node.parent;
        const continues = ts.isBinaryExpression(outer) && outer.operatorToken.kind === operator;
        /** {open && <Dialog/>} is how JSX writes an if without a nesting level, which SonarJS leaves out as well */
        if (!continues && !isJsx(node.right)) cognitive++;
      }
      if (node !== unit.fn && ts.isFunctionLike(node)) {
        ncss += node.body && !ts.isBlock(node.body) ? 1 : 0;
        ts.forEachChild(node, (child) => visit(child, nesting + 1));
        return;
      }
      ts.forEachChild(node, (child) => visit(child, nesting));
    }

    if (unit.fn?.body && !ts.isBlock(unit.fn.body)) ncss++;
    visit(unit.body, 0);
    return { cyclo, cognitive, ncss, npath: Math.min(npath(unit.fn?.body ?? unit.body), NPATH_CAP), fanOut: uses.size, invocations };
  }
  /** the acyclic paths through a statement, as PMD counts them: sequences multiply, branches add */
  function npath(node) {
    if (!node) return 1;
    if (ts.isBlock(node) || ts.isCaseOrDefaultClause(node)) return node.statements.reduce((paths, inner) => Math.min(paths * npath(inner), NPATH_CAP), 1);
    if (ts.isIfStatement(node)) return npath(node.thenStatement) + (node.elseStatement ? npath(node.elseStatement) : 1) + conditions(node.expression);
    if (LOOPS.has(node.kind)) return npath(node.statement) + 1 + conditions(node.expression);
    if (ts.isSwitchStatement(node)) return Math.max(1, node.caseBlock.clauses.reduce((paths, clause) => paths + npath(clause), 0));
    if (ts.isTryStatement(node)) return npath(node.tryBlock) + npath(node.catchClause?.block) * (node.catchClause ? 1 : 0) + (node.finallyBlock ? npath(node.finallyBlock) - 1 : 0);
    return 1 + conditions(node);
  }
  function conditions(node) {
    let count = 0;
    const visit = (inner) => {
      if (!inner || ts.isFunctionLike(inner) || ts.isStatement(inner) && inner !== node) return;
      if (ts.isConditionalExpression(inner) || (ts.isBinaryExpression(inner) && LOGICAL.has(inner.operatorToken.kind))) count++;
      ts.forEachChild(inner, visit);
    };
    visit(node);
    return count;
  }

  function importedNames(sf) {
    const names = new Set();
    for (const node of sf.statements) {
      const clause = ts.isImportDeclaration(node) ? node.importClause : undefined;
      if (!clause || clause.isTypeOnly) continue;
      if (clause.name) names.add(clause.name.text);
      if (clause.namedBindings) {
        if (ts.isNamespaceImport(clause.namedBindings)) names.add(clause.namedBindings.name.text);
        else clause.namedBindings.elements.forEach((element) => names.add(element.name.text));
      }
    }
    return names;
  }
  function modifiers(unit) {
    const holder = ts.canHaveModifiers(unit.range) ? unit.range : undefined;
    const written = holder ? (ts.getModifiers(holder) ?? []).map((modifier) => modifier.getText()) : [];
    if (unit.fn && unit.fn !== unit.range && ts.getModifiers(unit.fn)?.some((modifier) => modifier.kind === K.AsyncKeyword)) written.push('async');
    return written;
  }
  function isDeprecated(unit) {
    return ts.getJSDocTags(unit.range).some((tag) => tag.tagName.text === 'deprecated');
  }

  function read(sf) {
    if (sf.parseDiagnostics.length > 0) {
      const first = sf.parseDiagnostics[0];
      const at = sf.getLineAndCharacterOfPosition(first.start ?? 0);
      return { error: `line ${at.line + 1}: ${ts.flattenDiagnosticMessageText(first.messageText, ' ')}` };
    }
    const spans = comments(sf);
    const imported = importedNames(sf);
    const seen = new Map();
    const units = collect(sf).map((unit) => {
      const from = unit.range.getStart(sf);
      const to = unit.range.end;
      const bodyFrom = unit.body.getStart(sf);
      const start = sf.getLineAndCharacterOfPosition(from);
      const end = sf.getLineAndCharacterOfPosition(to);
      const [codeLines, commentLines] = lineCounts(sf, spans, from, to);
      const [bodyCodeLines, bodyCommentLines] = lineCounts(sf, spans, bodyFrom, unit.body.end);
      /** two units may share a name (a test's title written twice): the later ones are told apart by their order */
      const path = JSON.stringify([unit.container, unit.name]);
      const occurrence = (seen.get(path) ?? 0) + 1;
      seen.set(path, occurrence);
      return {
        kind: unit.kind, name: unit.name, container: unit.container, occurrence,
        parameters: (unit.fn?.parameters ?? []).map((parameter) => parameter.getText(sf).replace(/\s+/g, ' ')),
        modifiers: modifiers(unit), deprecated: isDeprecated(unit),
        from, to, nameAt: unit.nameNode ? unit.nameNode.getStart(sf) : -1,
        startLine: start.line + 1, startColumn: start.character + 1, endLine: end.line + 1, endColumn: end.character + 1,
        codeLines, commentLines, bodyCodeLines, bodyCommentLines,
        declarationCodeLines: bodyFrom > from ? lineCounts(sf, spans, from, bodyFrom)[0] : 0,
        bodyStartLine: sf.getLineAndCharacterOfPosition(bodyFrom).line + 1,
        bodyEndLine: sf.getLineAndCharacterOfPosition(unit.body.end).line + 1,
        ...measure(sf, unit, imported),
      };
    });
    return { units };
  }

  /**
   * The file's tokens for copy-paste detection, as [literal, start, end] triples, literal being 1 for one whose text
   * two copies may differ in and 2 the first token of a unit. Only functions are read: imports,
   * types and constants belong to no unit a clone could be charged to, and tables of data, whose literals all count as
   * equal, repeat themselves without end. No clone spans two units: one that does lies in no unit, and only a class would
   * enclose it, so a whole file copied would be reported for nobody. JSX text is one token.
   */
  function tokens(sf) {
    const ranges = collect(sf).map(({ range }) => [range.getStart(sf), range.end]).sort((a, b) => a[0] - b[0]);
    const out = [];
    let at = 0;
    let gap = true;
    const visit = (node) => {
      while (at < ranges.length && ranges[at][1] <= node.pos) {
        at++;
        gap = true;
      }
      if (at === ranges.length || node.end <= ranges[at][0]) {
        gap = true;
        return;
      }
      if ( node.kind === K.EndOfFileToken || ts.isJSDoc(node)) return;
      const children = node.getChildren(sf);
      if (children.length > 0) {
        children.forEach(visit);
        return;
      }
      const start = node.getStart(sf);
      if (node.end > start && !(node.kind === K.JsxText && node.containsOnlyTriviaWhiteSpaces)) {
        if (start < ranges[at][0]) {
          gap = true;
          return;
        }
        out.push(gap ? 2 : LITERALS.has(node.kind) ? 1 : 0, start, node.end);
        gap = false;
      }
    };
    visit(sf);
    return out;
  }
  return { source, read, tokens, collect };
};
