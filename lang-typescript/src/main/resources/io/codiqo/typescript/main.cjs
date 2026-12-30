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
const methods = {
  /** the units of files read from disk, or of the texts given, one answer per file in the order asked */
  units: ({ files }) => files.map(({ path, text }) => units.read(units.source(path, text ?? fs.readFileSync(path, 'utf8')))),
  tokens: ({ path, text }) => units.tokens(units.source(path, text)),
  /** the files that have a run of {window} tokens in common with a changed one, the changed ones included */
  sharing: ({ changed, files, window }) => {
    const letters = new Map();
    const wanted = new Set(changed.flatMap((path) => runs(path, window, letters)));
    return files.filter((path) => changed.includes(path) || runs(path, window, letters).some((run) => wanted.has(run)));
  },
  open: ({ root, files, manifests }) => {
    project = openProject(root, files, manifests);
    return files.length;
  },
  navigate: (asked) => project.navigate(asked),
  callers: ({ units: asked }) => asked.map(({ path, position }) => project.callers(path, position)),
};

/**
 * Every run of {window} tokens of a file, as a string with one letter per token. A token has the same letter in every
 * file. Two tokens share one when a repository has more of them than there are letters: a file is then read for
 * nothing, and none is missed.
 */
function runs(path, window, letters) {
  const tokens = units.tokens(units.source(path, fs.readFileSync(path, 'utf8')));
  let text = '';
  for (let i = 0; i < tokens.length; i += 3) {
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
