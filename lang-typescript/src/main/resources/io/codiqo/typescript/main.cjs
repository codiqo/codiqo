'use strict';

/**
 * The process the analysis reads TypeScript and JavaScript with: one JSON request per line on standard input, one JSON
 * answer per line on standard output, in order. It runs on codiqo's own Node with codiqo's own TypeScript
 * (process.argv[2]); nothing of the analysed project is executed here.
 */
const fs = require('node:fs');
const readline = require('node:readline');
const ts = require(process.argv[2]);
const units = require('./units.cjs')(ts);
const openProject = require('./project.cjs')(ts, units);

let project;
/** the units that copy-paste detection reads, by file: the numbers they have in it */
let chosen;
const methods = {
  /** the units of files read from disk, or of the texts given, one answer per file in the order asked */
  units: ({ files }) => files.map(({ path, text }) => units.read(units.source(path, text ?? fs.readFileSync(path, 'utf8')))),
  /** the tokens of the file's chosen units */
  tokens: ({ path, text }) => units.tokens(units.source(path, text)).filter((_, number) => chosen.get(path).includes(number)).flat(),
  /**
   * Chooses the units that have a run of {window} tokens in common with a changed one, the changed ones included, and
   * answers with the files that hold them. {changed} says by file where its changed units start.
   */
  sharing: ({ changed, files, window }) => {
    const letters = new Map();
    const read = (path) => units.tokens(units.source(path, fs.readFileSync(path, 'utf8')));
    const wanted = new Set();
    for (const [path, starts] of Object.entries(changed)) {
      for (const tokens of read(path).filter(([, start]) => starts.includes(start))) {
        runs(tokens, window, letters).forEach((run) => wanted.add(run));
      }
    }
    chosen = new Map();
    for (const path of files) {
      const numbers = read(path).flatMap((tokens, number) => (runs(tokens, window, letters).some((run) => wanted.has(run)) ? [number] : []));
      if (numbers.length > 0) chosen.set(path, numbers);
    }
    return [...chosen.keys()];
  },
  open: ({ root, files, manifests }) => {
    project = openProject(root, files, manifests);
    return files.length;
  },
  navigate: (asked) => project.navigate(asked),
  callers: ({ units: asked }) => asked.map(({ path, position }) => project.callers(path, position)),
};

/** a token's image, where it starts and where it ends */
const TOKEN_FIELDS = 3;

/**
 * Every run of {window} tokens of a unit, as a string with one letter per token. A token has the same letter in every
 * file. Two tokens share one when a repository has more of them than there are letters: a unit is then read for
 * nothing, and none is missed.
 */
function runs(tokens, window, letters) {
  let text = '';
  for (let i = 0; i < tokens.length; i += TOKEN_FIELDS) {
    if (!letters.has(tokens[i])) letters.set(tokens[i], String.fromCharCode(letters.size));
    text += letters.get(tokens[i]);
  }
  return Array.from({ length: Math.max(0, text.length - window + 1) }, (_, i) => text.slice(i, i + window));
}

const input = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
input.on('line', (line) => {
  const { method, params } = JSON.parse(line);
  let answer;
  try {
    answer = { result: methods[method](params) };
  } catch (error) {
    answer = { error: error.stack };
  }
  process.stdout.write(`${JSON.stringify(answer)}\n`);
});
