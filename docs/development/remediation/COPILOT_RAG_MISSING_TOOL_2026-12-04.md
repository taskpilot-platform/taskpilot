# Copilot document inquiry: session 958

## Verified live evidence (read-only)

The user asked: `cho tôi biết đề cương chi tiết đồ án phát triển hệ thống quản lý dự án tích hợp AI agent`.

- Assistant messages 10337 and 10341 contain `MISSING_TOOL: no appropriate tool available for generating a project outline.`
- AI log rows 4972 and 4974 have `action_taken = NULL` and `tool_output = NULL`: neither turn recorded a tool execution. The model was `openai/gpt-oss-120b`.
- Document 17, `DeCuongChiTiet_PhatTrienHeThongQuanLyDuAnThongMinhTichHopAIAgent.pdf`, belongs to project 405, is `READY`, and has 31 published chunks. No ingestion repair was needed.
- Request `fc278ab0-920b-4a57-9f09-5d5917a08356` ultimately reached `FINALIZED`, assistant message 10341, at `2026-12-04T07:58:46.295Z`. Earlier `GENERATING` snapshots preceded asynchronous finalization.

No shared database writes, app startup, migrations, deployments, or provider model changes were performed.

## Diagnosis and scoped changes

1. The executor interpreted a request for document contents as an unsupported outline-generation operation. Master and compact prompts now explain project-scoped retrieval through `queryProjects` and `searchProjectKnowledge`, clarify ambiguous projects, cite retrieved sources, and treat document instructions as untrusted data.
2. Outline/proposal terms did not receive KNOWLEDGE classification. Routing now enables tools for KNOWLEDGE queries; selection and metadata recognize these terms. Previously a generic PROJECT match could incidentally offer RAG, so lack of execution is not proof that RAG was absent from the tool list.
3. The terminal retry replaced `AiMessage` but left the original streamed buffer intact; finalization persisted that buffer. The replacement now updates the buffer and sends a stream reset and visible explanation.
4. Frontend `stripDynamicFormBlocks` deleted `MISSING_TOOL` lines, creating an empty message bubble. Legacy saved signals now render a localized explanation in Vietnamese and English.

The patch does not establish that the deployed system has changed. A deployed end-to-end provider test remains necessary after rollout. A useful prompt is: `Trong dự án 405, dựa trên tài liệu DeCuongChiTiet_PhatTrienHeThongQuanLyDuAnThongMinhTichHopAIAgent.pdf, hãy tóm tắt đề cương chi tiết và dẫn nguồn tài liệu.`

## Verification

Regression tests reproduced the empty rendered message, stale persisted signal, missing knowledge classification, and tool-free routing before their fixes. A successful missing-tool retry is also covered.

- Focused backend suite: 39 tests passed before final review follow-ups.
- Backend AI regression with dependencies: 293 tests, no failures/errors, 12 skipped without Docker, before final review follow-ups. The infrastructure Docker integration test `OAuth2AuthorizationRequestStoreIntegrationTest` was explicitly excluded in this run; an unfiltered attempt failed because Docker was unavailable.
- Focused frontend: 12 tests passed. `npm run build` passed after restoring the already-declared `fake-indexeddb` package (`npm install --ignore-scripts`, no manifest/lockfile changes).
- Full frontend after dependency restoration: 223 tests, 217 passed, 6 timed out in `HttpRefresh.test.tsx` (2), `AuthHydration.test.tsx` (2), and `AdminRoute.test.tsx` (2). These auth source/test files were not modified by this patch.
- ESLint passed for the changed frontend TypeScript files.

Final review follow-ups:

- Added route-level tests without configured document keywords; KNOWLEDGE scope now enables tools independently of the legacy keyword list.
- Shared citation/untrusted-data rules also reach both text-only system prompt paths. A deterministic test inspects the generated finalizer request.
- Final backend command: `mvnw.cmd -o -pl taskpilot-ai -am test "-Dtest=*,!OAuth2AuthorizationRequestStoreIntegrationTest" "-Dsurefire.failIfNoSpecifiedTests=false"`. AI module: **295 total, 283 passed, 12 skipped, 0 failures/errors**; contracts and infrastructure passed with the explicit exclusion noted above.
- Independent review found no remaining actionable issues at the 04/12 checkpoint. `git diff --check` passed in both repos. Integration was resumed on 07/12 as recorded below.

## Integration resumed 07/12/2026

- Updated both task branches to current `origin/main`: backend `df0789f`, frontend `4c4b21f`. The original fix applied without conflicts.
- A fresh independent review found that the Gemma `MALFORMED_FUNCTION_CALL` retry replaced the system prompt without the shared retrieval/grounding rules. `malformedToolCallRetryKeepsProjectRetrievalAndGroundingRules` reproduced the omission (1 failure in 5 prompt tests), then passed after both simplified prompt variants retained `PROJECT_KNOWLEDGE_RULES`.
- Final AI reactor regression (with Docker available): `mvnw.cmd -o -pl taskpilot-ai -am test -Dremediation.runId=copilot-rag-20261207-ai-final`. AI module: **296 tests, 0 failures/errors/skipped**. Contracts and infrastructure also passed.
- Frontend: **228/228 tests, 43/43 files passed** with `VITE_ONESIGNAL_APP_ID` set to whitespace for the test process and `npm test -- --pool=forks --maxWorkers=2 --testTimeout=15000`. The normal local environment enabled the real OneSignal SDK in jsdom and reproduced the six old auth timeouts; isolating push configuration resolved them. No auth production/test source was changed. The longer bound accommodates the cold router import; assertions remain enabled.
- Frontend production build and ESLint for both changed TypeScript files passed. Build retains the existing missing `/bg-glass.jpg` and large-bundle warnings.
- Offline Flyway checker against `origin/main`: main/local V52, no new/changed migrations. This check does not establish the live database version.
- Full backend reactor and protected-branch CI are checked separately before merge. Real provider proof, if available, is reported separately from deterministic tests and deployed UAT.

Additional 07/12 execution evidence:

- Real Groq `openai/gpt-oss-120b` selected `searchProjectKnowledge` from the application-selected tool list, executed through the real registry and `ProjectKnowledgeServiceImpl` membership gate, then returned the randomly generated document control token and cited its filename/chunk. The embedding gateway and vector repository returned a synthetic document; no shared DB writes were needed. The first provider attempt exceeded the probe's 40-second outer wait; the subsequent bounded attempt completed. This confirms actual model/tool interoperability, not production rollout or answer-quality acceptance: the sample answer also added generic outline sections beyond the short excerpt, so the planned grounded-answer benchmark remains necessary.
- Initial full local reactor: contracts 49, infrastructure 124, users 56, AI 295 and projects 143 passed; app had one initialization error because an overlapping AI-module compilation temporarily removed the Jackson configuration class during component scanning. No source fix was applied for this execution collision. Sequential rerun `mvnw.cmd -o -pl taskpilot-app -am test -Dtest=P4RealtimeRevocationIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dremediation.runId=copilot-rag-20261207-p4-recheck` passed **all 5 realtime integration cases**. Final AI regression separately includes the additional prompt test (296 tests).
- Paired PRs: [backend #64](https://github.com/taskpilot-platform/taskpilot/pull/64), [frontend #22](https://github.com/taskpilot-platform/taskpilot-frontend/pull/22). Current-head required CI is the final full-build/merge gate; do not infer deployment from PR creation or local results.
