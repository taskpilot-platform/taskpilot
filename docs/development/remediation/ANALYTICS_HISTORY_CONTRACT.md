# Analytics History Contract (P10.1)

Status: active implementation contract for `feat/project-analytics` (BE base `e1f9e66`, WIP `def34b3`).

## 1. Why `task_workflow_journal` Is Insufficient

`public.task_workflow_journal` records workflow evaluation events (`evaluation accepted` / `evaluation invalidated`) for Adaptive/quality consumers. It does not capture task creation, `TODO -> IN_PROGRESS -> REVIEW` transitions, sprint assignment/carryover/unassign scope changes, soft deletes, or hard deletes. Therefore historical Burndown cannot be reconstructed accurately from `task_workflow_journal` alone.

## 2. Append-Only Observation Model (`V54__project_analytics_history.sql`)

> **Migration coordination note:** `V54` is a candidate checked read-only via `python tools/flyway-team/check.py --env-file D:/HK6-UIT/DA1/taskpilot/.env` on `2026-12-20T15:35:46Z` (`deployed=52`, `main=53`, `local=54`, `next=55`, `number_reserved=false`). Recheck before merge.

Tables (explicitly `public`-qualified, `REVOKE ALL ... FROM PUBLIC`, RLS enabled with `deny_all` policy):

- `public.project_analytics_history_epoch(id INTEGER PRIMARY KEY CHECK (id = 1), started_at TIMESTAMPTZ NOT NULL)`
  - Stores the exact migration-time instant `started_at` when history observation began. Returned as `coverage.availableSince`.
- `public.task_analytics_history(id BIGINT IDENTITY PK, project_id BIGINT NOT NULL REFERENCES public.projects(id) ON DELETE CASCADE, task_id BIGINT NOT NULL, task_version BIGINT NOT NULL, sprint_id BIGINT, status VARCHAR(32) NOT NULL, evidence_status VARCHAR(32), deleted BOOLEAN NOT NULL, event_kind VARCHAR(16) CHECK (event_kind IN ('BASELINE','WRITE','DELETE')), occurred_at TIMESTAMPTZ NOT NULL, UNIQUE (task_id, task_version, event_kind))`
  - Deliberately has **no foreign key on `task_id`** so hard-deleting a task preserves its historical observations for project analytics.
  - Has `ON DELETE CASCADE` on `project_id` so permanent project purge removes its analytics history atomically.
  - Indexes: `idx_task_analytics_project_task_time (project_id, task_id, occurred_at DESC, id DESC)` and `idx_task_analytics_project_time (project_id, occurred_at, id)`.

### Migration-Time Baseline (No Backdating)

On upgrade from V53 to V54, pre-existing tasks with `project_id IS NOT NULL` receive a single row with `event_kind = 'BASELINE'` and `occurred_at = project_analytics_history_epoch.started_at`. Historical dates before `started_at` are **never backdated** from `tasks.created_at` or current task status.

## 3. Event Capture Mapping

`TaskAnalyticsHistoryListener` is registered via `@EntityListeners` on `TaskEntity` and performs same-transaction `JdbcTemplate` inserts (avoiding recursive Hibernate session flush and ensuring atomic rollback with the enclosing transaction).

Observed state tuple: `(projectId, sprintId, status, completionEvidenceStatus, deleted)`.

| Transition / Command | `event_kind` | Recorded Fields |
|---|---|---|
| Task create (`@PostPersist`) | `WRITE` | Initial `projectId`, `sprintId`, `status`, `evidence_status`, `deleted=false`, `task_version` |
| Metadata-only update (title, description, position, dueDate, assignee, etc.) | *(none)* | Skipped when observed tuple equals transient `analyticsObservedState` loaded on `@PostLoad` / prior `@PostPersist`/`@PostUpdate` |
| Status change (`TODO`, `IN_PROGRESS`, `REVIEW`, `DONE`) | `WRITE` | New status & evidence status |
| Submission / independent review accept / self-attest / legacy recovery | `WRITE` | `DONE` with `INDEPENDENT_ACCEPTED`, `SELF_ATTESTED`, or `LEGACY_UNVERIFIED` |
| Reopen / withdraw / return / evaluation invalidation | `WRITE` | Reverted status & updated `evidence_status` |
| Sprint move / sprint complete carryover | `WRITE` | New `sprint_id` (target sprint or `NULL` for backlog) |
| Planning sprint deletion (`SprintService.deleteSprint`) | `WRITE` | Entity writes set `sprint_id = NULL` (replaced bulk `clearSprintId` call) |
| Soft delete (`deleted_at` set) | `WRITE` | `deleted = true` |
| Hard delete (`@PreRemove`) | `DELETE` | `deleted = true`; history retained after `tasks` row disappears |
| Project purge (`ProjectServiceImpl.deleteProject`) | *(cascade)* | `projects` row deletion cascades to `task_analytics_history` |
| Rolled-back transaction | *(rolled back)* | Same JDBC transaction rolls back the history row cleanly |

Idempotency: `ON CONFLICT (task_id, task_version, event_kind) DO NOTHING` prevents duplicate rows on retry/replay.

## 4. Bulk Write Audit (Repository-Wide)

Audit executed against `taskpilot-*/src/main/java/*.java`:

- `TaskRepository.clearSprintId` (`@Modifying` JPQL bulk update): **0 callers remaining**; replaced in `SprintService.deleteSprint` with locked entity updates (`saveAllAndFlush`). Do not invoke `clearSprintId` in production workflows without recording analytics history.
- `TaskRepository.deleteByProjectId` (`@Modifying` JPQL bulk delete): called only from `ProjectServiceImpl.deleteProject` fallback branch when purging an entire project (FK cascade deletes history).
- `ProjectServiceImpl.deleteProject` native SQL (`UPDATE public.tasks SET current_submission_id = NULL...`, `DELETE FROM public.tasks WHERE project_id = :projectId`): used solely inside permanent project purge (FK cascade deletes `task_analytics_history`).
- All other task mutations (`TaskCommandService`, `TaskWorkflowService`, `SprintService`, `ProjectAccountLifecycleAdapter`, `ProjectServiceImpl` roster removal) mutate `TaskEntity` through JPA.
- **Known limitation:** External native SQL imports, manual DBA updates, or future `@Modifying` bulk statements bypass JPA entity listeners and are outside listener coverage.

## 5. Historical Query & Coverage Contract

- **Timezone policy:** Default zone uses project timezone via `TaskDatePolicy.effectiveProjectZone(project.getTimezoneId())` (falling back to `Asia/Ho_Chi_Minh`). Explicit `?zone=` overrides are validated with `TaskDatePolicy.validateZoneId`.
- **Day bucket boundary:** For each inclusive date `d` in `[from, to]`, the snapshot cutoff is `dayEnd = d.plusDays(1).atStartOfDay(zone).toInstant()`. A task's effective state for day `d` is its latest event with `occurred_at < dayEnd`, ordered by `(occurred_at ASC, id ASC)`.
- **Historical query:** Single bounded bulk query per request (`latest_before` via `DISTINCT ON (task_id)` for `occurred_at < fromInclusive`, `UNION ALL` events in `[fromInclusive, toExclusive)`), filtered by `project_id` on every branch. No per-day or N+1 queries.
- **Unit:** `TASK_COUNT` (no fabricated story points).
- **Burndown day counts (when covered):**
  - `scopeTasks`: count of tasks whose effective state has `deleted == false && sprintId == requestedSprintId`.
  - `acceptedDoneTasks`: scope tasks with `status == 'DONE'` and `evidence_status == 'INDEPENDENT_ACCEPTED'`.
  - `legacyDoneTasks`: scope tasks with `status == 'DONE'` and `evidence_status == 'LEGACY_UNVERIFIED'`.
  - `selfAttestedDoneTasks`: scope tasks with `status == 'DONE'` and `evidence_status == 'SELF_ATTESTED'`.
  - `remainingTasks`: `scopeTasks - acceptedDoneTasks` (unverified legacy and self-attested DONE remain separate from independently accepted completion).
- **Coverage status:**
  - `NO_HISTORY`: `availableSince == null` or every requested day has `dayEnd <= availableSince` (all day counts are `null`).
  - `PARTIAL`: at least one requested day has `dayEnd <= availableSince` (those day counts are `null`, never zero) and at least one day has `dayEnd > availableSince`, OR history collection began mid-day inside the requested range (`dayStart < availableSince < dayEnd`).
  - `COMPLETE`: `availableSince != null`, every requested day has `dayEnd > availableSince`, and no day starts before `availableSince`.
  - `gaps[]`: explicit list of uncovered date/interval descriptions (e.g. dates before collection started; mid-day collection start note when `dayStart < availableSince < dayEnd`; default >90-day range clamp note).
  - `source`: `TASK_ANALYTICS_HISTORY` (burndown), `SPRINT_CLOSURE_SNAPSHOTS` (velocity), `CURRENT_TASK_STATE` (workload).
- **Security & RLS (Supabase-style defaults):** Matching `V44`–`V53`, both tables apply `REVOKE ALL ... FROM PUBLIC`, `ENABLE ROW LEVEL SECURITY`, and a `FOR ALL TO PUBLIC USING (false) WITH CHECK (false)` policy. Verified on PG17 with `ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO anon, authenticated`: `SET LOCAL ROLE anon` reads `0` rows and `SET LOCAL ROLE authenticated` inserts fail with `new row violates row-level security policy`. Because `sql_policy.py` intentionally disallows procedural `DO $$` blocks, explicit `REVOKE ... FROM anon, authenticated` (covering non-RLS privileges like `TRUNCATE`/`REFERENCES`/`TRIGGER`) is tracked as a repo-wide Supabase hardening item rather than a single-table deviation in V54.
- **Velocity source:** Reads immutable `SprintClosureSnapshotEntity.snapshotPayloadJson` (never current task status) and reports `SprintClosureCorrectionEntity` entries separately. Every element in `snapshotPayloadJson` must be a JSON object with supported `status` (`TODO|IN_PROGRESS|REVIEW|DONE`), matching `closureAction` (`DONE -> RETAINED_DONE`, others `-> CARRIED_OVER`), and valid `completionEvidenceStatus` on `DONE` rows (`null`/missing allowed for legacy completion -> `legacyDoneTasks`; non-textual or unknown strings/elements like `[null]`/`[{}]` yield `INVALID_SNAPSHOT` with `null` counts and do not advance `availableSince`). Closed sprints lacking closure snapshots are reported as `MISSING_SNAPSHOT` (`null` counts, `PARTIAL`/`NO_HISTORY`), never zero.
- **Workload source:** Delegates directly to `MemberAnalyticsPort.getMemberWorkloadForProject(projectId, actorId)` (`CURRENT_TASK_STATE`, operational load only — not personnel quality). `openTasks` and `overdueTasks` are project-scoped, while `activeWorkloadScore` comes from `users.current_workload` (global user workload indicator) and is labeled accordingly in UI/API notes.
