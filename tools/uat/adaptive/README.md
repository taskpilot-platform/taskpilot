# P9 Adaptive Batch Learning — Isolated Local UAT Seeder

This directory contains the strictly guarded local UAT seeder for verifying P9 Adaptive Batch Learning end-to-end against a real local Spring Boot backend and an isolated local PostgreSQL 17 database.

## Safety Guards (Fail-Closed)
`seed.py` refuses to run unless ALL of the following are satisfied:
1. `ADAPTIVE_UAT_PROFILE=adaptive-uat`
2. `ADAPTIVE_UAT_BACKEND_URL` points to `http://127.0.0.1:<port>` or `http://localhost:<port>`
3. `ADAPTIVE_UAT_DB_URL` points to `127.0.0.1` or `localhost` AND targets a database whose name starts with `taskpilot_uat`
4. Never reads `.env` or shared/production credentials
5. Never disables `SYNTHETIC_EXCLUDED`
6. Never mutates SQL timestamps (`cutoffAt` and `evalAsOf` are real UTC wall-clock boundaries)

## Seeded Scenarios (Fixed Seed `20261216`)
- **Scope 0 (Insufficient):** 4 completed cycles (<20 train threshold)
- **Scope 1 (Improvement):** 20 TRAIN + 5 VALIDATION real workflow cycles where PM1 overrides baseline toward the high-fit specialist, plus distractors (different PM, `REJECT`-only, manual assignment, and `synthetic=true` row) and an unassigned live comparison task
- **Scope 2 (No-Improvement):** 20 TRAIN + 5 VALIDATION real workflow cycles where PM2 accepts baseline #1, evaluated to `NO_IMPROVEMENT`

## Limitations
- Local UAT data demonstrates deterministic batch learning mechanics and preference alignment on small exploratory samples (`20 train + 5 holdout`), **not** real-world engineering quality or productivity gains.

