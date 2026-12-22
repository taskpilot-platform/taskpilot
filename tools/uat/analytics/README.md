# P10.1 Project Analytics — Guarded Local Demo Seeder

Strictly guarded local demo/test fixture builder for verifying P10.1 Burndown, Velocity, and Workload end-to-end against a real local Spring Boot backend and an isolated local PostgreSQL 17 database.

## Safety Guards (Fail-Closed)

`seed.py` refuses to run unless ALL of the following hold:
1. `ANALYTICS_DEMO_PROFILE=analytics-demo`
2. `ANALYTICS_DEMO_BACKEND_URL` uses plain `http://127.0.0.1:<port>` or `http://localhost:<port>` with no query, fragment, or userinfo
3. `ANALYTICS_DEMO_DB_URL` uses `postgresql://` or `postgres://`, host `127.0.0.1` or `localhost`, no query/fragment, and DB name matching `^(taskpilot_uat|taskpilot_analytics_demo)[a-zA-Z0-9_]*$`
4. HTTP ↔ SQL target identity is proven **before** any SQL account activation or destructive `--reset` deletion (via a temporary UUID probe project deleted in `finally` when PM can log in, or via fresh `EMAIL_VERIFY` token delta / registration delta before activating PM)
5. Global `project_analytics_history_epoch` is **never** modified unless `--backdate-demo-epoch` is explicitly passed **and** zero unrelated projects exist in the database
6. `--reset` requires a valid UUID `fixtureMarker` in `--manifest` (legacy manifests without `fixtureMarker` fail closed) and verifies exact `kind`, `databaseName`, `projectName`, `description`, `fixtureMarker`, and PM ownership on **both** HTTP and SQL before deleting
7. Never reads `.env` or shared/production credentials; never backfills production history

## Seeded Scenarios

- **3 closed sprints:**
  - `Sprint 1 (Legacy Pre-Snapshot)`: no closure snapshot (`MISSING_SNAPSHOT`, `null` counts)
  - `Sprint 2 (Alpha Delivery)`: `3` accepted DONE, `1` legacy DONE, `1` self-attested DONE, `1` carried over
  - `Sprint 3 (Beta Delivery)`: `4` accepted DONE, `1` legacy DONE, `0` self-attested DONE, `2` carried over, plus `1` separate `AUDITED_CORRECTION` correction
- **1 active sprint (`Sprint 4 (Current Demo)`):**
  - 8-day window ending today (`Asia/Ho_Chi_Minh`)
  - When `--backdate-demo-epoch` is used on an empty disposable DB, days 0–1 precede `project_analytics_history_epoch.started_at` (`PARTIAL` coverage, `null` counts)
  - Every `public.tasks` row (including backlog tasks, soft-deleted `t7`, and reopened/re-accepted `t1` at version `3`) has exact 1:1 parity with its latest `task_analytics_history` row so normal API workflows (e.g. reopen `t1`) advance version cleanly and update burndown accurately
- **Distinct current team workload:**
  - An Nguyen: `4` open (`2` overdue)
  - Minh Tran: `2` open (`0` overdue)
  - Linh Pham: `1` open (`1` overdue)
  - Unassigned: `2` open (`1` overdue)

## Usage

On a **fresh empty disposable local DB**:

```powershell
$env:ANALYTICS_DEMO_PROFILE = "analytics-demo"
$env:ANALYTICS_DEMO_BACKEND_URL = "http://127.0.0.1:18090"
$env:ANALYTICS_DEMO_DB_URL = "postgresql://uat:LocalDemoOnly!2026@127.0.0.1:55434/taskpilot_analytics_demo"
$env:ANALYTICS_DEMO_PG_CONTAINER = "<local-pg-container-name>"
python -B tools/uat/analytics/seed.py --manifest D:/HK6-UIT/DA1/scratch/p10-analytics-demo/manifest.json --backdate-demo-epoch
```

Pass `--reset` to replace only the previously recorded manifest fixture project. On a populated DB with unrelated projects, omit `--backdate-demo-epoch` so global history coverage stays untouched.
