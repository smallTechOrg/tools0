# Build journal

Harness and runtime friction only. Not an app changelog.

Run started: 2026-11-17 01:24 IST.

- **No `support/` tree and no project-builder agent.** The skill refers to
  `support/agents/*.md`, `support/patterns/*.md` and a project-builder sub-agent; the
  installed skill folder contains only `SKILL.md`. → Ran the spec-writer and scaffold
  roles inline from the skill text. Lesson: the synced skill should ship its support
  tree, or the skill should say up front that inline is the only mode.
- **Intake contradictions needed follow-ups.** Multi-select answers produced two
  contradictions ("Read-only" with "Create Linear/Trello items"; memory answer versus
  the original idea). → Asked one targeted follow-up each. Lesson: mutually exclusive
  options should be single-select questions.
- **Embeddings gap surfaced late.** Choosing Anthropic plus "pre-built index" implied an
  embedding provider that Anthropic does not offer; the user then chose no vector RAG at
  all. Lesson: the technical round should ask the retrieval approach whenever the idea
  is knowledge search.
- **Safety check blocked `cd dir && rm -rf *` in the scratchpad.** → Used a fresh
  timestamped directory instead of cleaning. Lesson: never clean with a relative glob;
  always create a new directory.
- **User pasted the API key in chat mid-build.** → Wrote it to the git-ignored `.env`,
  validated with one call printing only the HTTP status. Lesson: intake should tell the
  user up front to put keys in `.env` rather than in chat.
- **Worktree-isolated workers started from the repo's initial commit, not the build
  branch.** All three reported their worktree was at the first commit with no spec or
  scaffold. → Each fast-forwarded to the pushed scaffold commit named in their brief's
  context and carried on; merges back were clean. Lesson: put the exact base commit in
  every worker brief and tell it to fast-forward first.
- **Slices could not load the full Spring context alone.** Each slice consumed a bean
  another slice was writing. → Fixed contracts in the scaffold, a context-free
  `TestDatabase` helper, a per-worker test database, and gates scoped to the slice's
  packages; the root ran the full suite after each merge. Lesson: decide the test
  isolation story before fanning out.
- **`-q` hides Maven's test summary.** Exit code alone is thin evidence. → Counted tests
  from `target/surefire-reports/*.xml` after every gate. Lesson: the gate command should
  print counts.
- **Connecting Drive was the slowest part of the gate.** A service account sees only
  what is shared with it; the connected Drive account could not share folders it did not
  own, and the gcloud login had no Drive scope. → Asked the owner to share, and started
  a gcloud re-login with Drive access. Lesson: intake should ask who owns the content
  and plan the access grant as a first-class setup step, ideally in the product UI.
- **Service account abandoned mid-build.** The Drive service account was created, keyed
  and wired, then dropped when the owner decided Drive must be connected from the
  dashboard. → Deleted the account and key, rewrote the spec section, rebuilt as an
  OAuth sign-in with a folder picker. Lesson: ask "how will a non-technical admin set
  this up?" during intake; it decides the integration's whole shape.
- **A worker was blocked from listing `.env` variable names.** The safety check stopped
  it and it correctly did not retry. Lesson: briefs should say how to check a variable is
  set (the app's own status page), not just "never open .env".
- **Model switched mid-run (Fable to Sonnet 5.5) at the owner's request.** Context carried
  over through the transcript; no rework needed.
- **Unattended overnight run (owner asleep, told to continue through all phases).** Phases 2–7b
  were each built by one worker and verified by the root (clean full build, test count from
  surefire reports, real-key live checks for the answer path, corrections, classifier and
  repeat-question judge). Lesson: the pattern that worked was one worker per phase with a
  precise brief, a fixed gate, and the root re-running the gate and live checks itself.
- **Validated external API shapes where a public schema existed.** Linear's GraphQL schema
  is public; all queries and the create mutation were validated against it with a GraphQL
  validator. Trello, Grain, Gmail and Slack shapes could only be checked against docs or
  local fakes. Lesson: when a vendor publishes a schema, validate against it in the gate.
- **Keyword-only retrieval limits repeat-question matching.** A paraphrase with no shared
  words ("PTO" vs "vacation days") is never matched. Accepted trade-off for "no vector RAG".
- **Independent audits found real issues the build gates did not.** A security review and a
  docs/correctness review of the final tree found a public-channel leak of private
  documents, a Gmail key SSRF vector, admin sessions outliving removal, unbudgeted model
  calls, and page-cap truncation that could drive deletion. All fixed with tests. Lesson:
  run an independent audit before declaring done; the author's tests do not cover what the
  author did not think of.
- **Parallel isolated worktrees started from the wrong commit** (see earlier entry); later
  phases ran sequentially in the main tree, which avoided merge work entirely.

## 2026-12-10 — SMA-180 Drive document writes (create, copy/clone, move)

- **Start 2026-12-10.** Capability add on branch `sai/sma-180-add-support-for-document-write-operations-clone`
  (user-chosen name, not the harness `feature/<slug>-<ts>` pattern; PR base = main). Flow: spec-writer →
  two code-generator slices ((a) Drive client + OAuth scope, (b) MCP DriveActions + gate) → qa-auditor.
- **Rate limit killed both code slices mid-run (5-hour limit, HTTP 429).** Neither generator had saved
  any files, so nothing was lost but the time. → Re-ran both slices once the limit reset. Lesson: a long
  build can run past the plan's usage window. Commit the spec early (done here) so a restart only redoes code.
- **Parallel slices shared one test database.** Both generators, and another checkout
  (`tools0-standard`), ran surefire against `tools0_test` at the same time. Each truncated the others'
  tables, which showed up as random 401s, foreign-key errors and nulls. → Slice b used its own database
  (`createdb tools0_test_sliceb` + `TOOLS0_TEST_DATABASE_URL`). Lesson: give each parallel slice its own
  test database, and run the final gate alone.
- **The handback was forced before the phase finished.** A `[handback-send-enforce]` prompt arrived while
  slice a was still running, so an interim "not done" report went to the caller. The run then continued:
  slice a reported, then qa-auditor, then the commit. → A second, final handback follows. Lesson: the
  enforcer should not fire while the orchestrator still has live child agents.
- **Audit drift was small and closed in one round.** qa-auditor found 6 Low divergences: 5 were behaviour
  the spec didn't record, and 1 was a not-connected text when the grant is removed mid-call. Spec and code
  fixes ran in parallel on disjoint paths, then the full gate was re-run on a private database.
