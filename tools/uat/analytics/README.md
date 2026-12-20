# P10.1 Project Analytics — Guarded Local Demo Seeder

Strictly guarded local demo/test fixture builder for verifying P10.1 Burndown, Velocity, and Workload end-to-end against a real local Spring Boot backend and an isolated local PostgreSQL 17 database.

## Safety Guards (Fail-Closed)

`seed.py` refuses to run unless ALL of the following hold:
1. `ANALYTICS_DEMO_PROFILE=analytics-demo`
2. `ANALYTICS_DEMO_BACKEND_URL` uses `http://127.0.0.1:<port>` or `http://localhost:<port>`
3. `ANALYTICS_DEMO_DB_URL` uses `127.0.0.1` or `localhost` AND a DB name starting with `taskpilot_uat` or `taskpilot_analytics_demo`
4. Never reads `.env` or shared/production credentials
5. Never backfills production history from current status — all seeded `task_analytics_history` rows are strictly labeled local demo/test fixtures and recorded in `analytics-demo-manifest.json`

## Seeded Scenarios

- **3 closed sprints:**
  - `Sprint 1 (Legacy Pre-Snapshot)`: no closure snapshot (`MISSING_SNAPSHOT`, `null` counts)
  - `Sprint 2 (Alpha Delivery)`: `3` accepted DONE, `1` legacy DONE, `1` self-attested DONE, `1` carried over
  - `Sprint 3 (Beta Delivery)`: `4` accepted DONE, `1` legacy DONE, `0` self-attested DONE, `2` carried over, plus `1` separate `AUDITED_CORRECTION` correction
- **1 active sprint (`Sprint 4 (Current Demo)`):**
  - 8-day window ending today (`Asia/Ho_Chi_Minh`)
  - Days 0–1 precede `project_analytics_history_epoch.started_at` (`PARTIAL` coverage, `null` counts)
  - Days 2–7 demonstrate scope addition, scope move/soft-delete, `INDEPENDENT_ACCEPTED`, reopen, `LEGACY_UNVERIFIED`, and `SELF_ATTESTED`
- **Distinct current team workload:**
  - An Nguyen: `4` open (`2` overdue)
  - Minh Tran: `2` open (`0` overdue)
  - Linh Pham: `1` open (`1` overdue)
  - Unassigned: `2` open (`1` overdue)

## Usage

```powershell
$env:ANALYTICS_DEMO_PROFILE = "analytics-demo"
$env:ANALYTICS_DEMO_BACKEND_URL = "http://127.0.0.1:18090"
$env:ANALYTICS_DEMO_DB_URL = "postgresql://uat:LocalUatOnly!2026@127.0.0.1:55432/taskpilot_analytics_demo"
$env:ANALYTICS_DEMO_PG_CONTAINER = "<local-pg-container-name>"
python tools/uat/analytics/seed.py --manifest D:/HK6-UIT/DA1/scratch/p10-analytics-demo/manifest.json --reset
```

Use `--reset` only on the guarded disposable local demo DB to cleanly delete and recreate the `Analytics Demo Project` fixture.
