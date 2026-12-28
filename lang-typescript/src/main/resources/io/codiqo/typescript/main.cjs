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
    const ids = new Map();
    const wanted = new Set();
    changed.forEach((path) => windows(path, window, ids, (hash) => { wanted.add(hash); }));
    const asked = new Set(changed);
    return files.filter((path) => asked.has(path) || windows(path, window, ids, (hash) => wanted.has(hash)));
  },
  open: ({ root, files, manifests }) => {
    project = openProject(root, files, manifests);
    return files.length;
  },
  navigate: (asked) => project.navigate(asked),
  callers: ({ units: asked }) => asked.map(({ path, position }) => project.callers(path, position)),
};

/**
 * Passes the hash of each run of {window} tokens of a file to {found} until it answers true. Two 32-bit hashes make one,
 * so files that only share a hash are rare, and one that does is merely read for nothing.
 */
function windows(path, window, ids, found) {
  const text = fs.readFileSync(path, 'utf8');
  const tokens = units.tokens(units.source(path, text));
  const values = [];
  let [low, high, lowOut, highOut] = [0, 0, 1, 1];
  for (let i = 0; i < window; i++) {
    lowOut = Math.imul(lowOut, 0x01000193);
    highOut = Math.imul(highOut, 0x5bd1e995);
  }
  for (let i = 0; i < tokens.length; i += 3) {
    let value = 0;
    if (tokens[i] !== 1) {
      const image = tokens[i] === 2 ? `${path}:${tokens[i + 1]}` : text.slice(tokens[i + 1], tokens[i + 2]);
      value = ids.get(image) ?? ids.size + 1;
      ids.set(image, value);
    }
    values.push(value);
    const old = values[values.length - 1 - window] ?? 0;
    low = (Math.imul(low, 0x01000193) + value - Math.imul(old, lowOut)) | 0;
    high = (Math.imul(high, 0x5bd1e995) + value - Math.imul(old, highOut)) | 0;
    if (values.length >= window && found((low >>> 0) * 0x200000 + (high >>> 11))) return true;
  }
  return false;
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
