# Codiqo engine

The build-tool plugins and libraries that analyse a project's commits on the developer's side, review them with agents
and submit them to Codiqo for scoring.

## Commits

**Commit index**:
The step before a project's per-commit runs. It walks the branch's history over the commit window, publishes it, stores
the exclusion of listed commits by excluded authors, and writes the commits this clone can analyse that still lack an
analysis.
_Avoid_: commit list, indexing step

**Commit outcome**:
What one run does with one commit it analysed: the commit is submitted for scoring, excluded or deferred, or the
project is halted. It is decided by the same rules whichever build tool ran the analysis.
_Avoid_: commit result, commit status

**Build verdict**:
Whose failure a commit's build is, when it failed: the author's, the environment's, a timeout, or Codiqo's own.
_Avoid_: build result, build status

**Maven fork**:
The separate Maven process a commit is built in, run twice: a compile run, then a test run, each at the snapshot time
the time-machine ladder settled on.
_Avoid_: child build, sub-build

**Snapshot pin**:
The private local repository, its settings and the snapshot metadata that pin a commit's build to the snapshots of its
time. The Maven fork holds it once a time-machine run built; the language server and the submitted dependencies read
the same pins.
_Avoid_: pinned repository, time-machine state

**Full analysis**:
The analysis of a commit's code once its build passed, or of the uncommitted changes, from loading the language servers
to the submission it writes. It ends in a submission, or in an exclusion found in the commit's diff.
_Avoid_: deep analysis, code analysis

**Module set**:
The modules of a commit's build that its analysis reads, the modules `codiqo.excludeProjects` left out, and the rule
that gives each file of the work tree its module. The build that compiled the commit makes it; a failed build's
source-only index has one project that owns the whole work tree and leaves out the same modules, and a commit not yet
built has none.
_Avoid_: reactor

**Exclusion**:
A commit recorded as not counting toward the project's figures, with a category and a reason. It counts again when
someone allowed to re-includes it, or when its analysis is deleted and runs again.
_Avoid_: skip, ignored commit

**Halt**:
A project that analyses no further commits, after a failure on Codiqo's or the model provider's side, until an
administrator resumes it.
_Avoid_: pause, block, stop

**Deferred commit**:
A commit whose run failed without halting the project: the run was stopped, a tool it needed could not be downloaded,
or the author's build broke on a run told not to tolerate that. A later run analyses it again.
_Avoid_: skipped commit, retried commit

**Degraded commit**:
A commit whose build the author broke, scored from its source and its local review alone, with penalties and no bonus.
_Avoid_: failed commit, broken commit

**Held score**:
The score of a commit whose test run failed in large part, kept as an exclusion until someone allowed to accepts it.
_Avoid_: pending score, quarantined commit

## Local review

**Local review**:
The agents' review of one commit, run next to its analysis on the developer's side, which judges the commit for the
score.
_Avoid_: LLM review, server review

**Local assessment**:
The judgment a local review gives of a commit, from which its score is computed: the units' labels, the task types,
the quality dimensions, the architecture findings, the blast radius and the triage of the tools' findings. The bugs
the review found are kept beside it.
_Avoid_: prompt response, model answer

**Review verdict**:
How a local review ended: succeeded, failed on the commit, failed on the model provider, failed on Codiqo's side, or
stopped. Only a review that failed on the commit excludes it; a provider or Codiqo failure halts the project.
_Avoid_: review result, review status

**Review session**:
One agent's conversation within a local review: the coordinator's, a reviewer's, or a labelling or triage fork. Each of
its turns ends answered, with an error, stopped on its own, cut off, or out of time.
_Avoid_: OpenCode session, chat

**Settlement**:
How what a review session left behind (how its turn ended, its answer, the provider failures counted while it ran)
becomes a review verdict.
_Avoid_: verdict mapping, failure classification

**Answer kind**:
What one answer tool accepts: its schema, how a call is read, and what it is checked against in the commit (the units
listed for labelling, the findings asked about in the triage). A call it cannot take is refused, each problem named by
its path in the answer.
_Avoid_: answer reader, answer validator

## Runs

**Uncommitted run**:
One run over a developer's uncommitted changes, from the working tree to its score. It never excludes a commit or halts
the project.
_Avoid_: working-tree analysis, dry run

**Setting**:
A value a user gives a run by name, as a Maven parameter, a Gradle property or the Gradle extension, under the same name
in each. A setting left unset keeps its default.
_Avoid_: option, flag, parameter (a Maven parameter is one way to give a setting)

## Files

**File kind**:
What a changed file is to the rules that read its lines: which of its lines change nothing, whether its whitespace is
free-form (a re-indent or a spacing-only change is then cosmetic), how a call looks on one of its lines, and whether a change to it is scored by its units, by its lines or not
at all. Every file is of at most one kind, recognised by its whole name before its extension.
_Avoid_: file type, language (a language is one file kind among others; a build descriptor is another)

**Line price**:
What one changed line of a file costs: a changed line is one deleted and one added line and costs one, a moved line a
fraction of one, and a line whose only change is its layout nothing.
_Avoid_: effective line, line weight
