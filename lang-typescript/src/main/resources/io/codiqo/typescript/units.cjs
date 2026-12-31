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
  /** what adds a path through the code, besides the logical operators */
  const BRANCHES = new Set([...LOOPS, K.IfStatement, K.ConditionalExpression, K.CatchClause, K.CaseClause, K.ThrowStatement]);
  /** what makes a branch inside it cost more to follow */
  const NESTING = new Set([...LOOPS, K.IfStatement, K.ConditionalExpression, K.CatchClause, K.SwitchStatement]);
  /** the compiler ends a line at Unicode's two separators as well */
  const LINE_BREAK = /[\r\n\u2028\u2029]/;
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
  /**
   * The node the compiler finds a unit's uses from. A declaration can start with something else: Card.preload = ... with
   * Card, whose uses are not preload's, ['save'](), private constructor() and export default () => ... with a token that
   * nothing refers to. module.exports is listed by its first word. What is assigned to Card[key] has no name to find.
   */
  function nameWithin(node) {
    if (ts.isBinaryExpression(node)) return nameWithin(node.left);
    if (isModuleExports(node)) return node.expression;
    if (ts.isPropertyAccessExpression(node)) return node.name;
    if (ts.isElementAccessExpression(node)) return ts.isStringLiteralLike(node.argumentExpression) ? node.argumentExpression : undefined;
    if (ts.isComputedPropertyName(node) && ts.isStringLiteralLike(node.expression)) return node.expression;
    if (ts.isConstructorDeclaration(node)) return node.getChildren().find(({ kind }) => kind === K.ConstructorKeyword);
    if (ts.isExportAssignment(node) || ts.isFunctionDeclaration(node) || ts.isClassDeclaration(node)) {
      return (node.modifiers ?? node.getChildren()).find(({ kind }) => kind === K.DefaultKeyword) ?? node.getFirstToken();
    }
    return node;
  }
  const isModuleExports = (node) => ts.isPropertyAccessExpression(node) && node.expression.getText() === 'module' && node.name.text === 'exports';
  /**
   * The tokens the compiler lists a unit's uses by, given the one that names it. A function that is all a module exports,
   * as in module.exports = function save() { ... }, has two: a require used where it stands, as in require('./save')(),
   * is listed by module.exports, and the uses of what a require or an import is bound to by the function's own name.
   */
  function listedBy(name) {
    const { parent } = name;
    let whole;
    if (ts.isExportAssignment(parent) && parent.isExportEquals) whole = unwrap(parent.expression);
    if (isModuleExports(parent)) whole = unwrap(parent.parent.right);
    return whole && isFunction(whole) && whole.name ? [name, whole.name] : [name];
  }
  function memberName(member) {
    const name = nameWithin(member.name);
    if (ts.isComputedPropertyName(name)) return `[${name.expression.getText()}]`;
    return ts.isStringLiteralLike(name) || ts.isNumericLiteral(name) ? name.text : name.getText();
  }

  function collect(sf) {
    const found = [];
    const add = (kind, name, container, range, fn, body, nameNode) => found.push({ kind, name, container, range, fn, body: body ?? range, nameNode: nameNode && nameWithin(nameNode) });

    function classMembers(node, name, container) {
      const inner = [...container, name];
      for (const member of node.members) {
        if (ts.isConstructorDeclaration(member) && member.body) {
          add('CONSTRUCTOR', 'constructor', inner, member, member, member.body, member);
        } else if ((ts.isMethodDeclaration(member) || ts.isAccessor(member)) && member.body) {
          const accessor = ts.isGetAccessor(member) ? 'get ' : ts.isSetAccessor(member) ? 'set ' : '';
          add('METHOD', accessor + memberName(member), inner, member, member, member.body, member.name);
        } else if (ts.isClassStaticBlockDeclaration(member)) {
          add('METHOD', 'static', inner, member, undefined, member.body);
        } else if (ts.isPropertyDeclaration(member) && member.initializer) {
          value(member.initializer, memberName(member), inner, member, member.name, 'METHOD');
        }
      }
    }
    function objectMembers(node, container) {
      for (const member of node.properties) {
        if ((ts.isMethodDeclaration(member) || ts.isAccessor(member)) && member.body) {
          add('METHOD', memberName(member), container, member, member, member.body, member.name);
        } else if (ts.isPropertyAssignment(member)) {
          value(member.initializer, memberName(member), container, member, member.name, 'METHOD');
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
      } else if (ts.isModuleDeclaration(node) && node.body) {
        /** the body of namespace A.B { ... } is another declaration, of B inside A */
        const inside = ts.isModuleBlock(node.body) ? node.body.statements : [node.body];
        inside.forEach((inner) => statement(inner, [...container, node.name.text]));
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
    const visit = (node) => {
      /** the parts of a JSDoc are nodes too, and a // after a link in it would be found as a comment within the comment */
      if (ts.isJSDoc(node)) return;
      const children = node.getChildren(sf);
      children.forEach(visit);
      if (children.length > 0 || node.kind === K.JsxText) return;
      for (const range of [...(ts.getLeadingCommentRanges(sf.text, node.pos) ?? []), ...(ts.getTrailingCommentRanges(sf.text, node.pos) ?? [])]) {
        spans.set(range.pos, range.end);
      }
    };
    visit(sf);
    return [...spans].sort((a, b) => a[0] - b[0]);
  }
  /** how many lines of [from, to) hold code, and how many hold a comment: one line can count as both */
  function lineCounts(sf, spans, from, to) {
    const lineOf = (position) => sf.getLineAndCharacterOfPosition(position).line;
    const commented = new Set();
    let code = '';
    let position = from;
    for (const [start, end] of spans.filter((span) => span[1] > from && span[0] < to)) {
      for (let line = lineOf(Math.max(start, from)); line <= lineOf(Math.min(end, to) - 1); line++) commented.add(line);
      /** of a comment only its line breaks are kept, so what stands before it and after it stays on lines of its own */
      code += sf.text.slice(position, start) + sf.text.slice(start, end).replace(/./g, '');
      position = end;
    }
    code += sf.text.slice(position, to);
    return [code.split(LINE_BREAK).filter((line) => /\S/.test(line)).length, commented.size];
  }

  /** a call whose receiver is a call too continues a fluent chain, which is one operation however long it is */
  function isChained(node) {
    return ts.isPropertyAccessExpression(node.expression) && ts.isCallExpression(unwrap(node.expression.expression));
  }
  const isComponentTag = (tag) => ts.isPropertyAccessExpression(tag) || (ts.isIdentifier(tag) && /^[A-Z]/.test(tag.text));
  const isJsx = (node) => { const inner = unwrap(node); return ts.isJsxElement(inner) || ts.isJsxSelfClosingElement(inner) || ts.isJsxFragment(inner); };

  const isLogical = (node) => ts.isBinaryExpression(node) && LOGICAL.has(node.operatorToken.kind);
  const isElseIf = (node) => ts.isIfStatement(node) && ts.isIfStatement(node.parent) && node.parent.elseStatement === node;
  const hasElse = (node) => ts.isIfStatement(node) && node.elseStatement !== undefined && !ts.isIfStatement(node.elseStatement);
  const isCountedStatement = (node) => ts.isStatement(node) && !ts.isBlock(node) && !ts.isEmptyStatement(node);
  const isClause = (node) => ts.isCaseOrDefaultClause(node) || ts.isCatchClause(node);
  /** a name that stands for a value: not the member in map.get, the key in { get: 1 } or what a declaration names */
  const isReference = (node) => ts.isIdentifier(node)
    && (ts.isShorthandPropertyAssignment(node.parent) || (node.parent.name !== node && node.parent.propertyName !== node));
  const returnsExpression = (node) => ts.isFunctionLike(node) && node.body !== undefined && !ts.isBlock(node.body);
  function isInvocation(node) {
    if (ts.isCallExpression(node)) return !isChained(node);
    if (ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node)) return isComponentTag(node.tagName);
    return ts.isNewExpression(node) || ts.isTaggedTemplateExpression(node);
  }

  function measure(sf, unit, imported) {
    const nodes = executed(unit.body);
    const count = (counted) => nodes.filter(counted).length;
    /** the unit's own function is one of the nodes when a call takes it, as in memo(() => ...), and lies around them otherwise */
    const returning = new Set([unit.fn, ...nodes].filter(returnsExpression));
    return {
      cyclo: 1 + count((node) => BRANCHES.has(node.kind) || isLogical(node)),
      cognitive: cognitive(unit, unit.body, 0),
      ncss: 1 + count(isCountedStatement) + count(hasElse) + count(isClause) + returning.size,
      npath: Math.min(npath(unit.fn?.body ?? unit.body), NPATH_CAP),
      fanOut: new Set(nodes.filter(isReference).map((node) => node.text).filter((name) => imported.has(name))).size,
      invocations: nodes.filter(isInvocation).map((node) => sf.getLineAndCharacterOfPosition(node.getStart(sf)).line + 1),
    };
  }
  /** a node and everything below it that runs, in source order: types are left out */
  function executed(root) {
    const found = [];
    const visit = (node) => {
      if (ts.isTypeNode(node)) return;
      found.push(node);
      ts.forEachChild(node, visit);
    };
    visit(root);
    return found;
  }
  /** SonarSource's cognitive complexity: a branch costs one, and one more for each branch or function it stands in */
  function cognitive(unit, node, nesting) {
    if (ts.isTypeNode(node)) return 0;
    let cost = 0;
    let inner = nesting;
    if (isElseIf(node)) {
      cost = 1;
    } else if (NESTING.has(node.kind)) {
      cost = 1 + nesting;
      inner = nesting + 1;
    } else if (ts.isFunctionLike(node) && node !== unit.fn) {
      inner = nesting + 1;
    } else if (startsCondition(node) || (ts.isBreakOrContinueStatement(node) && node.label)) {
      cost = 1;
    }
    if (hasElse(node)) cost++;
    ts.forEachChild(node, (child) => {
      cost += cognitive(unit, child, ts.isIfStatement(node) && child === node.expression ? nesting : inner);
    });
    return cost;
  }
  /**
   * Whether a run of one logical operator starts here: a && b && c is one condition. {open && <Dialog/>} is how JSX
   * writes an if without a nesting level, which SonarJS leaves out as well.
   */
  function startsCondition(node) {
    return isLogical(node) && node.parent.operatorToken?.kind !== node.operatorToken.kind && !isJsx(node.right);
  }
  /**
   * The acyclic paths through a statement: what runs one after the other multiplies, what excludes each other adds. The
   * count PMD makes for Java also ends a path at a return, so a run of early returns has fewer paths there than here.
   */
  function npath(node) {
    if (ts.isBlock(node) || ts.isCaseOrDefaultClause(node)) return node.statements.reduce((paths, inner) => Math.min(paths * npath(inner), NPATH_CAP), 1);
    if (ts.isIfStatement(node)) return npath(node.thenStatement) + (node.elseStatement ? npath(node.elseStatement) : 1) + conditions(node.expression);
    if (LOOPS.has(node.kind)) return npath(node.statement) + 1 + conditions(node.expression);
    if (ts.isLabeledStatement(node)) return npath(node.statement);
    if (ts.isSwitchStatement(node)) return Math.max(1, node.caseBlock.clauses.reduce((paths, clause) => paths + npath(clause), 0));
    if (ts.isTryStatement(node)) return (npath(node.tryBlock) + (node.catchClause ? npath(node.catchClause.block) : 0)) * (node.finallyBlock ? npath(node.finallyBlock) : 1);
    return 1 + conditions(node);
  }
  function conditions(node) {
    let count = 0;
    const visit = (inner) => {
      if (!inner || ts.isFunctionLike(inner) || ts.isStatement(inner) && inner !== node) return;
      if (ts.isConditionalExpression(inner) || isLogical(inner)) count++;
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
        declarationCodeLines: lineCounts(sf, spans, from, bodyFrom)[0],
        bodyStartLine: sf.getLineAndCharacterOfPosition(bodyFrom).line + 1,
        bodyEndLine: sf.getLineAndCharacterOfPosition(unit.body.end).line + 1,
        ...measure(sf, unit, imported),
      };
    });
    return { units };
  }

  /**
   * The tokens of the file's units for copy-paste detection, as [image, start, end] triples: two tokens are the same to
   * it when their images are. Every literal has one image, so a copy with other texts and numbers is found. The first
   * token of a unit has an image of its own, so no clone spans two units: it would lie in neither, and nobody could be
   * charged for it. What stands outside the units is left out, since a table of data repeats itself without end.
   */
  function tokens(sf) {
    const out = [];
    for (const { range } of collect(sf)) {
      const first = range.getStart(sf);
      const visit = (node) => {
        if (ts.isJSDoc(node)) return;
        const children = node.getChildren(sf);
        children.forEach(visit);
        const start = node.getStart(sf);
        if (children.length > 0 || node.end === start || (node.kind === K.JsxText && node.containsOnlyTriviaWhiteSpaces)) return;
        const image = LITERALS.has(node.kind) ? 'literal' : sf.text.slice(start, node.end);
        out.push(start === first ? sf.fileName + start : image, start, node.end);
      };
      visit(range);
    }
    return out;
  }
  /**
   * The innermost node below the given one whose text covers the position, or the given one. A name in a JSDoc is one as
   * well: JavaScript declares its types there, as in @property {() => void} save.
   */
  function nodeAt(sf, position, node = sf) {
    const child = node.getChildren(sf).find((inner) => inner.getStart(sf, true) <= position && position < inner.end);
    return child ? nodeAt(sf, position, child) : node;
  }
  return { source, read, tokens, collect, nodeAt, nameWithin, listedBy, isFunction };
};
