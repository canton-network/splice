---
name: ci-triage-pickup
description: 'Pick up one triaged cn-test-failures issue and explore it in conversation - load only that issue''s part of the triage dataset (packet, flake family, earlier fix attempts, comments), give a short brief, then answer questions, show the proof, weigh disagreement against the evidence, and write every correction and fix attempt back to the dataset at once. For the person who takes an issue or was suggested as its owner and wants to understand it before fixing it. Use for "pick up 12410", "walk me through 12410", "what do we know about 12410", "/ci-triage-pickup 12410".'
argument-hint: '<ref> [repo=DACH-NY/cn-test-failures] [branch=app-dev/ci-triage] [dir=cn-test-failures] [access=ro|rw]'
---

# Pick up a triaged CI failure

Context, access and conventions: `<D>/CLAUDE.md` in the triage dataset. Where the dataset is, its arguments
(`repo`, `branch`, `dir`, `access`; given here: $ARGUMENTS), setup, commits and hand-over: section Dataset of the
`ci-triage` skill (`.claude/skills/ci-triage/SKILL.md`); `<D>` is `<dir>/ci-triage`. Set the clone up first; the
rest of `<D>/CLAUDE.md` is only needed for access problems. Recipes: `.claude/skills/ci-triage/references/recipes.md`.

The user is about to own this issue and did not triage it. The dataset holds what the triage found; this skill
turns it into a conversation instead of a document to read. The triage can be wrong: the user knows the code, so
their doubt is a lead, not an objection to answer away.

## 1. Load the slice

```
.claude/skills/ci-triage-pickup/scripts/issue_slice.py <ref> --dataset <D>
```

Read what it lists under packets, families (only the line ranges given), fix attempts and comment bodies, and the
issue live (recipe 11: state, assignees, comments since the triage, closing PRs; it also tells which of the comment
bodies were posted). `index row: none` is fine, older rounds did not write one: skip the INDEX row in step 4. Do not
read the related refs, the other packets that name the ref or the files under "also mentioned in" yet; they are for
step 3. No packet and no family: say so and offer the `ci-triage` skill instead.

## 2. Brief

At most ten short lines, one per point below plus one for anything else that matters, then stop and let the user
choose where to go. What the slice does not tell, say as "not checked" instead of looking it up now.
- what fails: suite, test and job, since when, how often (duplicates, refs of the family);
- the cause in two sentences, with the one log line that decides it;
- how sure: which parts the packet proves (a command and its verbatim output) and which are inferred;
- what was tried, with the result and the conditions it ran under, and which options are open;
- whether the live issue has moved since the triage (new comments, an assignee, a PR).

Do not paste the packet. One closing line with what can be explored: the proof, the family, the code, the options.

## 3. Explore

- Answer from the slice first and point at it (`<file>:<line>`). Mark every statement as proven by the packet,
  checked just now, or inferred; an inference is never stated as a fact.
- "Show me": rerun the packet's command on the freshly fetched job log (recipe 1) and show the output. If the run
  has expired, say so and show the packet's recorded output as recorded.
- Read the code the cause points to before answering a question about it; quote `file:line`.
- The family: for questions about frequency, variants, earlier fixes or whether this is really the same failure,
  read the family section and the related refs that the question needs, not all of them.
- Disagreement: find what decides it (a log line, the code, a test run) and go and get it. Say plainly when the
  user is right. Keep the triage's position only while the evidence supports it, and show that evidence.
- New evidence costs something: say what a check needs (a log download, a local test run) before starting a long one.

## 4. Write back, at once

The dataset is the memory of this conversation. Record each of these when it happens, not at the end:

- **Correction**: a statement in the packet or the family section is wrong or imprecise. Fix the text in place, and
  add a line under `## Corrections` at the end of the packet: date, the user's GitHub login, what was wrong, what
  decides it (command and output, or `file:line`). Fix the same claim in the family section and the INDEX row.
- **New finding**: a section in the packet, as a command and its verbatim output (packet rules of `ci-triage`).
- **Fix attempt or rejected idea**: an entry in `<D>/fixes/<ref>.md`, newest first, at most ten lines: date, login,
  the change (branch, or the diff in a few lines), the conditions of the run (fresh or reused Canton, how many
  runs), the result with its decisive output line, why it failed or was dropped, and what that rules out. Logs and
  patches stay out; name the branch or paste the few lines that matter.

Commit every write-back straight away with the Dataset commit rule, subject `<ref>: <what changed>`, and hand over as
the Dataset section says: with `access=rw` push to `<branch>`, with `access=ro` give the bundle commands. The dataset
takes direct commits on its branch, never pull requests. Tell the user in one line what was recorded.

If a correction contradicts a root-cause comment already posted on the issue, give the corrected comment as text
for the user to review and post. This skill posts nothing, assigns nobody and changes no board status.

## 5. Next

- The user wants to fix it: the `ci-triage-fix` skill with the same ref and arguments; it has the commands to take
  the issue and writes the branch and the PR text. Its failed attempts go to `<D>/fixes/<ref>.md` as above.
- The user concludes it is not theirs: record why (a correction or a finding) and say whom the evidence points to
  and on what basis (the fix of the same kind, the owner of the code). Suggest, do not assign.
