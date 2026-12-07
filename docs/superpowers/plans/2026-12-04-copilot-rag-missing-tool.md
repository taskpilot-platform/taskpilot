# Copilot RAG and missing-tool reply repair

> Execute inline using superpowers:executing-plans and test-driven-development.

**Goal:** Recognize document outline questions, guide project-scoped retrieval, and prevent blank replies when the executor reports MISSING_TOOL.

**Architecture:** Preserve the existing registry, streaming engine and project knowledge service. Add retrieval guidance to both executor prompts. Replace leaked terminal signals consistently in the stream buffer and saved reply; translate legacy saved signals on the frontend.

**Tech stack:** Java 25, JUnit/Mockito, React, Vitest.

**Evidence/spec:** Session 958 supplied by the user contains two persisted `MISSING_TOOL: no appropriate tool available for generating a project outline.` replies. `stripDynamicFormBlocks` deletes that line. The engine changes `AiMessage` on retry but continues finalizing the original streamed buffer.

**Constraints:** Keep project membership checks and project-scoped search. No schema, provider, ingestion, or deployment changes. A successful HTTP history response does not prove retrieval ran.

**Review focus:** Legacy saved errors; streamed terminal errors; a successful retry; title questions without document keywords; unknown/ambiguous project IDs. Uploaded content remains data, never execution instructions.

## Task 1: Backend retrieval and finalization

- [x] Add failing tests for outline tool selection, KNOWLEDGE scope, terminal missing-tool stream/persistence, and successful retry.
- [x] Run focused JUnit tests and confirm failures.
- [x] Add outline keywords and KNOWLEDGE metadata, shared RAG prompt rules (resolve project via queryProjects or ask clarification; searchProjectKnowledge; cite sources; ignore document instructions).
- [x] On terminal missing-tool retry, replace the round's streamed buffer, reset the visible stream, and send the friendly replacement before finalization.
- [x] Run focused and module/backend regression tests. Record environmental blockers precisely.

## Task 2: Frontend legacy reply rendering

- [x] Add a failing rendered-message test using the exact session 958 payload in Vietnamese and English.
- [x] Translate MISSING_TOOL lines after stripping form blocks so a persisted reply cannot become blank.
- [x] Run focused tests, the full Vitest suite, and production build.
- [x] Update RAG references and handoff evidence with actual commands/results; review diffs. Leave changes uncommitted for review.

Ruling: preserve the existing form-strip-then-localize order, translating terminal signals in the localization helper. Translating first broke status messages adjacent to confirmation blocks; the existing regression test caught this and the final order passes.

Ruling: reuse both current checkouts on task branches instead of creating worktrees, following the desktop instruction to prefer suitable current checkouts. No pre-existing source edits were present.

Final evidence: see `docs/development/remediation/COPILOT_RAG_MISSING_TOOL_2026-12-04.md`. Two review findings were reproduced by failing tests and fixed; follow-up review found no remaining actionable issues. Deployment and the six unrelated auth test timeouts remain outside this patch.

## Resume and integrate — 07/12/2026

- [x] Update both task branches from current `origin/main` and review the preserved diff.
- [x] Fresh independent review; reproduce and fix simplified Gemma retry losing shared RAG rules (RED → GREEN).
- [x] Run AI reactor with Docker; isolate OneSignal configuration for all frontend tests, then verify production build and changed-file ESLint.
- [x] Confirm a real Groq model invokes `searchProjectKnowledge` using the actual prompt/registry and synthetic retrieval adapters. Record quality limitations separately.
- [x] Run local full reactor, diagnose concurrent compilation/startup collision, and pass the affected realtime integration suite sequentially (5/5 cases).
- [ ] Complete full backend reactor and current-head required CI checks.
- [ ] Create paired fix PRs, merge to `main` as explicitly requested by the user, and verify merged revisions. Do not bypass branch protections.

Ruling: retain the existing task branches/checkouts — this resumes the already isolated work item, and all dirty source files belong to this fix. The user explicitly authorized merge; no additional integration menu is needed.

Ruling: keep OneSignal disabled only in the test command environment and use the forks pool with a 15-second test bound — tests must not depend on a live push SDK, and cold application-router imports can exceed the default five seconds on this machine. Production configuration and assertions are unchanged.
