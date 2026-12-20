#!/usr/bin/env python3
"""
Strictly guarded local UAT seed for TaskPilot P9 Adaptive Batch Learning (C2).

Safety guarantees (fail-closed):
- Requires ADAPTIVE_UAT_PROFILE=adaptive-uat
- Requires ADAPTIVE_UAT_BACKEND_URL to point to localhost/127.0.0.1 over http
- Requires ADAPTIVE_UAT_DB_URL to point to localhost/127.0.0.1 AND a database named taskpilot_uat*
- NEVER loads .env or connects to shared/production hosts
- NEVER disables SYNTHETIC_EXCLUDED
- NEVER mutates SQL timestamps (uses genuine UTC wall-clock chronology across cutoff)
"""

from __future__ import annotations

import argparse
import json
import os
import random
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

SEED = 20261216
ALLOWED_LOOPBACK_HOSTS = {"127.0.0.1", "localhost"}


def fail(msg: str) -> None:
    print(f"[adaptive-uat-seed] BLOCKED: {msg}", file=sys.stderr)
    sys.exit(2)


def validate_guards() -> tuple[str, str, str, str, str]:
    profile = os.environ.get("ADAPTIVE_UAT_PROFILE", "").strip()
    if profile != "adaptive-uat":
        fail("ADAPTIVE_UAT_PROFILE must be exactly 'adaptive-uat'.")

    backend_url = os.environ.get("ADAPTIVE_UAT_BACKEND_URL", "").strip().rstrip("/")
    if not backend_url:
        fail("ADAPTIVE_UAT_BACKEND_URL is required.")
    parsed_backend = urllib.parse.urlparse(backend_url)
    if parsed_backend.scheme != "http" or parsed_backend.hostname not in ALLOWED_LOOPBACK_HOSTS:
        fail(f"ADAPTIVE_UAT_BACKEND_URL must be http://127.0.0.1:<port> or http://localhost:<port>, got: {backend_url}")

    db_url = os.environ.get("ADAPTIVE_UAT_DB_URL", "").strip()
    if not db_url:
        fail("ADAPTIVE_UAT_DB_URL is required.")
    parsed_db = urllib.parse.urlparse(db_url)
    db_name = parsed_db.path.lstrip("/")
    if parsed_db.hostname not in ALLOWED_LOOPBACK_HOSTS:
        fail(f"ADAPTIVE_UAT_DB_URL host must be loopback (127.0.0.1/localhost), got: {parsed_db.hostname}")
    if not db_name.startswith("taskpilot_uat"):
        fail(f"ADAPTIVE_UAT_DB_URL database name must start with 'taskpilot_uat', got: '{db_name}'")

    db_user = parsed_db.username or "uat"
    local_password = os.environ.get("ADAPTIVE_UAT_LOCAL_PASSWORD", "LocalUatOnly!2026")
    return backend_url, db_url, db_user, db_name, local_password


def sql_quote(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


class LocalSqlRunner:
    """Executes small UAT bootstrap SQL against the already-validated local taskpilot_uat* DB."""

    def __init__(self, db_url: str, db_user: str, db_name: str) -> None:
        self.db_url = db_url
        self.db_user = db_user
        self.db_name = db_name
        self.container = os.environ.get("ADAPTIVE_UAT_PG_CONTAINER", "").strip()
        self.psql_bin = shutil.which("psql")

    def query_scalar(self, sql: str) -> str:
        if self.container:
            cmd = [
                "docker",
                "exec",
                "-i",
                self.container,
                "psql",
                "-U",
                self.db_user,
                "-d",
                self.db_name,
                "-tA",
                "-v",
                "ON_ERROR_STOP=1",
                "-c",
                sql,
            ]
        elif self.psql_bin:
            cmd = [self.psql_bin, self.db_url, "-tA", "-v", "ON_ERROR_STOP=1", "-c", sql]
        else:
            fail("Neither psql nor ADAPTIVE_UAT_PG_CONTAINER is available for local UAT DB bootstrap.")
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
        if proc.returncode != 0:
            raise RuntimeError(f"Local UAT SQL failed (exit {proc.returncode}): {proc.stderr.strip()}")
        lines = [line.strip() for line in proc.stdout.splitlines() if line.strip()]
        return lines[0] if lines else ""


def api_call(
    backend_url: str,
    method: str,
    path: str,
    body: dict | None = None,
    jwt: str | None = None,
    extra_headers: dict[str, str] | None = None,
    expected_statuses: tuple[int, ...] = (200, 201),
) -> tuple[int, dict]:
    headers = {"Content-Type": "application/json"}
    if jwt:
        headers["Authorization"] = f"Bearer {jwt}"
    if extra_headers:
        headers.update(extra_headers)
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(f"{backend_url}{path}", data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            status = resp.status
            raw = resp.read().decode("utf-8")
            parsed = json.loads(raw) if raw else {}
    except urllib.error.HTTPError as exc:
        status = exc.code
        raw = exc.read().decode("utf-8")
        try:
            parsed = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            parsed = {"raw": raw}

    if status not in expected_statuses:
        raise RuntimeError(f"HTTP {method} {path} returned {status} (expected {expected_statuses}): {parsed}")
    return status, parsed


def register_and_login(
    backend_url: str,
    sql: LocalSqlRunner,
    email: str,
    full_name: str,
    password: str,
    role: str = "USER",
) -> dict:
    status, _ = api_call(
        backend_url,
        "POST",
        "/api/v1/auth/register",
        {"email": email, "password": password, "fullName": full_name},
        expected_statuses=(200, 201, 409),
    )
    user_id_str = sql.query_scalar(
        f"UPDATE users SET email_verified = true, account_state = 'ACTIVE', status = 'AVAILABLE', "
        f"role = {sql_quote(role)} WHERE email = {sql_quote(email)} RETURNING id;"
    )
    if not user_id_str:
        raise RuntimeError(f"Failed to locate registered UAT user {email} (register status={status})")
    user_id = int(user_id_str)

    _, login_res = api_call(
        backend_url,
        "POST",
        "/api/v1/auth/login",
        {"email": email, "password": password},
        expected_statuses=(200,),
    )
    token = login_res["data"]["token"]
    return {"id": user_id, "email": email, "fullName": full_name, "jwt": token}


def ensure_skill(sql: LocalSqlRunner, user_id: int, skill_name: str, level: int) -> int:
    skill_id_str = sql.query_scalar(f"SELECT id FROM skills WHERE name = {sql_quote(skill_name)};")
    if skill_id_str:
        skill_id = int(skill_id_str)
    else:
        skill_id = int(
            sql.query_scalar(
                f"INSERT INTO skills (name, description, is_active) "
                f"VALUES ({sql_quote(skill_name)}, 'UAT fixture skill', true) RETURNING id;"
            )
        )
    sql.query_scalar(
        f"INSERT INTO user_skills (user_id, skill_id, level) "
        f"VALUES ({user_id}, {skill_id}, {level}) "
        f"ON CONFLICT (user_id, skill_id) DO UPDATE SET level = EXCLUDED.level;"
    )
    return skill_id


def add_project_member(sql: LocalSqlRunner, project_id: int, user_id: int, role: str) -> None:
    sql.query_scalar(
        f"INSERT INTO project_members (project_id, user_id, role, joined_at) "
        f"VALUES ({project_id}, {user_id}, {sql_quote(role)}, NOW()) "
        f"ON CONFLICT (project_id, user_id) DO UPDATE SET role = EXCLUDED.role;"
    )


def create_evidence_file(sql: LocalSqlRunner, project_id: int, uploader_id: int, tag: str) -> int:
    uid = uuid.uuid4().hex[:10]
    file_name = f"uat-{tag}-{uid}.pdf"
    orig_name = f"uat-{tag}-proof.pdf"
    storage_key = f"projects/{project_id}/files/{file_name}"
    return int(
        sql.query_scalar(
            "INSERT INTO project_files (project_id, uploader_id, file_name, original_name, file_size, "
            "content_type, storage_key, storage_bucket, created_at) "
            f"VALUES ({project_id}, {uploader_id}, {sql_quote(file_name)}, {sql_quote(orig_name)}, "
            f"1024, 'application/pdf', {sql_quote(storage_key)}, 'documents', NOW()) RETURNING id;"
        )
    )


def create_task(
    backend_url: str,
    jwt: str,
    project_id: int,
    title: str,
    assignee_id: int | None = None,
    skills: list[str] | None = None,
    skill_ids: list[int] | None = None,
    due_date: str = "2026-12-30",
) -> dict:
    body: dict = {
        "projectId": project_id,
        "title": title,
        "description": "P9 Adaptive UAT local task",
        "difficultyLevel": 5,
        "requestId": str(uuid.uuid4()),
        "dueDate": due_date,
    }
    if assignee_id is not None:
        body["assigneeId"] = assignee_id
    if skills:
        body["requiredSkills"] = skills
    if skill_ids:
        body["requiredSkillIds"] = skill_ids
    _, res = api_call(backend_url, "POST", "/api/v1/tasks", body, jwt=jwt, expected_statuses=(201,))
    return res["data"]


def start_task(backend_url: str, jwt: str, task_id: int, expected_version: int) -> dict:
    _, res = api_call(
        backend_url,
        "PATCH",
        f"/api/v1/tasks/{task_id}",
        {
            "expectedTaskVersion": expected_version,
            "requestId": str(uuid.uuid4()),
            "status": "IN_PROGRESS",
        },
        jwt=jwt,
        expected_statuses=(200,),
    )
    return res["data"]


def run_task_cycle(
    backend_url: str,
    sql: LocalSqlRunner,
    project_id: int,
    manager: dict,
    reviewer: dict,
    chosen: dict,
    title: str,
    decision_type: str,
    quality_rating: int,
) -> dict:
    task = create_task(backend_url, manager["jwt"], project_id, title, skills=["Java"])
    task_id = int(task["id"])
    task_version = int(task["version"])

    _, rec_res = api_call(
        backend_url,
        "POST",
        "/api/v1/ai/auto-assign",
        {
            "projectId": project_id,
            "taskId": task_id,
            "requiredSkills": ["Java"],
            "taskDifficulty": 5,
        },
        jwt=manager["jwt"],
        expected_statuses=(200,),
    )
    rec_data = rec_res["data"]
    snapshot_id = rec_data["snapshotId"]
    top1_id = int(rec_data["candidates"][0]["candidateId"])
    actual_decision_type = "ACCEPT" if top1_id == chosen["id"] else "OVERRIDE"

    _, dec_res = api_call(
        backend_url,
        "POST",
        f"/api/v1/ai/recommendations/{snapshot_id}/decisions",
        {
            "decisionType": actual_decision_type,
            "selectedCandidateId": chosen["id"],
            "taskId": task_id,
            "expectedTaskVersion": task_version,
        },
        jwt=manager["jwt"],
        extra_headers={"Idempotency-Key": str(uuid.uuid4())},
        expected_statuses=(200,),
    )
    decision_id = dec_res["data"]["decisionId"]

    _, task_detail_res = api_call(backend_url, "GET", f"/api/v1/tasks/{task_id}", jwt=manager["jwt"], expected_statuses=(200,))
    assigned_ver = int(task_detail_res["data"]["task"]["version"])
    started = start_task(backend_url, manager["jwt"], task_id, assigned_ver)
    in_prog_ver = int(started["version"])

    proof_id = create_evidence_file(sql, project_id, chosen["id"], f"t{task_id}")
    _, sub_res = api_call(
        backend_url,
        "POST",
        f"/api/v1/tasks/{task_id}/workflow/submit",
        {
            "expectedTaskVersion": in_prog_ver,
            "requestId": str(uuid.uuid4()),
            "summary": f"UAT deliverable for {title}",
            "evidenceProjectFileIds": [proof_id],
        },
        jwt=chosen["jwt"],
        expected_statuses=(200,),
    )
    sub_id = int(sub_res["data"]["submissionId"])
    rev_ver = int(sub_res["data"]["taskVersion"])

    _, rev_res = api_call(
        backend_url,
        "POST",
        f"/api/v1/tasks/{task_id}/workflow/review",
        {
            "submissionId": sub_id,
            "expectedTaskVersion": rev_ver,
            "requestId": str(uuid.uuid4()),
            "decision": "ACCEPT",
            "qualityRating": quality_rating,
            "feedback": "Independent UAT review accepted",
            "evidenceSummary": "Verified UAT proof attachment",
        },
        jwt=reviewer["jwt"],
        expected_statuses=(200,),
    )
    return {
        "taskId": task_id,
        "snapshotId": snapshot_id,
        "decisionId": decision_id,
        "evaluationId": int(rev_res["data"]["evaluationId"]),
    }


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def main() -> None:
    parser = argparse.ArgumentParser(description="Seed local isolated P9 Adaptive Batch Learning UAT environment")
    parser.add_argument("--manifest-out", required=True, help="Output path for non-secret UAT fixture manifest JSON")
    args = parser.parse_args()

    backend_url, db_url, db_user, db_name, local_password = validate_guards()
    sql = LocalSqlRunner(db_url, db_user, db_name)
    rng = random.Random(SEED)
    run_tag = f"uat{rng.randint(1000, 9999)}"

    print(f"[adaptive-uat-seed] Seeding isolated local backend={backend_url} db={db_name} (seed={SEED}, tag={run_tag})...")

    admin = register_and_login(backend_url, sql, f"admin.{run_tag}@uat.local", "UAT System Admin", local_password, role="ADMIN")
    pm1 = register_and_login(backend_url, sql, f"pm1.{run_tag}@uat.local", "PM Improvement Scope", local_password)
    pm1_rev = register_and_login(backend_url, sql, f"rev1.{run_tag}@uat.local", "Independent Reviewer 1", local_password)
    pm_other = register_and_login(backend_url, sql, f"pmother.{run_tag}@uat.local", "Distractor PM", local_password)
    cand_fit = register_and_login(backend_url, sql, f"fit1.{run_tag}@uat.local", "Minh Specialist (Fit 5)", local_password)
    cand_light = register_and_login(backend_url, sql, f"light1.{run_tag}@uat.local", "An Generalist (Low Load)", local_password)

    pm2 = register_and_login(backend_url, sql, f"pm2.{run_tag}@uat.local", "PM No-Improvement Scope", local_password)
    pm2_rev = register_and_login(backend_url, sql, f"rev2.{run_tag}@uat.local", "Independent Reviewer 2", local_password)
    cand_fit2 = register_and_login(backend_url, sql, f"fit2.{run_tag}@uat.local", "Scope2 Specialist", local_password)
    cand_light2 = register_and_login(backend_url, sql, f"light2.{run_tag}@uat.local", "Scope2 Generalist", local_password)

    java_skill_id = ensure_skill(sql, cand_fit["id"], "Java", 5)
    ensure_skill(sql, cand_light["id"], "Java", 2)
    ensure_skill(sql, cand_fit2["id"], "Java", 5)
    ensure_skill(sql, cand_light2["id"], "Java", 2)

    _, p_insuff = api_call(backend_url, "POST", "/api/v1/projects", {"name": f"UAT Insufficient ({run_tag})", "timezoneId": "UTC"}, jwt=pm1["jwt"])
    proj_insuff = int(p_insuff["data"]["id"])
    add_project_member(sql, proj_insuff, pm1_rev["id"], "MANAGER")
    add_project_member(sql, proj_insuff, cand_fit["id"], "MEMBER")
    add_project_member(sql, proj_insuff, cand_light["id"], "MEMBER")

    _, p1 = api_call(backend_url, "POST", "/api/v1/projects", {"name": f"UAT Improvement ({run_tag})", "timezoneId": "UTC"}, jwt=pm1["jwt"])
    proj1 = int(p1["data"]["id"])
    add_project_member(sql, proj1, pm1_rev["id"], "MANAGER")
    add_project_member(sql, proj1, pm_other["id"], "MANAGER")
    add_project_member(sql, proj1, cand_fit["id"], "MEMBER")
    add_project_member(sql, proj1, cand_light["id"], "MEMBER")

    _, p2 = api_call(backend_url, "POST", "/api/v1/projects", {"name": f"UAT No-Improvement ({run_tag})", "timezoneId": "UTC"}, jwt=pm2["jwt"])
    proj2 = int(p2["data"]["id"])
    add_project_member(sql, proj2, pm2_rev["id"], "MANAGER")
    add_project_member(sql, proj2, cand_fit2["id"], "MEMBER")
    add_project_member(sql, proj2, cand_light2["id"], "MEMBER")

    # Background workload (3 active tasks on specialist -> normLoad=0.375; flips cleanly within P9 L1<=0.30 bound)
    for idx in range(3):
        bg1 = create_task(backend_url, pm1["jwt"], proj1, f"BG Load S1 #{idx + 1}", assignee_id=cand_fit["id"], skills=["Java"])
        start_task(backend_url, pm1["jwt"], int(bg1["id"]), int(bg1["version"]))
        bg2 = create_task(backend_url, pm2["jwt"], proj2, f"BG Load S2 #{idx + 1}", assignee_id=cand_fit2["id"], skills=["Java"])
        start_task(backend_url, pm2["jwt"], int(bg2["id"]), int(bg2["version"]))

    # Scope 0: 4 samples (insufficient readiness)
    for idx in range(4):
        run_task_cycle(backend_url, sql, proj_insuff, pm1, pm1_rev, cand_fit, f"Insuff Sample #{idx + 1}", "OVERRIDE", 3)

    # Scope 1: 20 TRAIN cycles (PM1 overrides to specialist)
    scope1_train = []
    for idx in range(20):
        scope1_train.append(
            run_task_cycle(backend_url, sql, proj1, pm1, pm1_rev, cand_fit, f"S1 Train #{idx + 1}", "OVERRIDE", 3)
        )

    # Scope 2: 20 TRAIN cycles (PM2 accepts baseline #1)
    for idx in range(20):
        run_task_cycle(backend_url, sql, proj2, pm2, pm2_rev, cand_light2, f"S2 Train #{idx + 1}", "ACCEPT", 4)

    # Distractors in Scope 1 project (different PM, REJECT, manual, synthetic=true)
    run_task_cycle(backend_url, sql, proj1, pm_other, pm1_rev, cand_light, "Distractor Other PM", "ACCEPT", 4)

    rej_task = create_task(backend_url, pm1["jwt"], proj1, "Distractor Reject Only", skills=["Java"])
    _, rej_rec = api_call(
        backend_url, "POST", "/api/v1/ai/auto-assign",
        {"projectId": proj1, "taskId": int(rej_task["id"]), "requiredSkills": ["Java"], "taskDifficulty": 5},
        jwt=pm1["jwt"],
    )
    api_call(
        backend_url, "POST", f"/api/v1/ai/recommendations/{rej_rec['data']['snapshotId']}/decisions",
        {"decisionType": "REJECT", "taskId": int(rej_task["id"]), "expectedTaskVersion": int(rej_task["version"]), "reason": "Distractor reject"},
        jwt=pm1["jwt"], extra_headers={"Idempotency-Key": str(uuid.uuid4())},
    )

    man_task = create_task(backend_url, pm1["jwt"], proj1, "Distractor Manual Assign", assignee_id=cand_fit["id"], skills=["Java"])
    man_started = start_task(backend_url, pm1["jwt"], int(man_task["id"]), int(man_task["version"]))
    man_proof = create_evidence_file(sql, proj1, cand_fit["id"], "manual")
    _, man_sub = api_call(
        backend_url, "POST", f"/api/v1/tasks/{int(man_task['id'])}/workflow/submit",
        {"expectedTaskVersion": int(man_started["version"]), "requestId": str(uuid.uuid4()), "summary": "Manual work", "evidenceProjectFileIds": [man_proof]},
        jwt=cand_fit["jwt"],
    )
    api_call(
        backend_url, "POST", f"/api/v1/tasks/{int(man_task['id'])}/workflow/review",
        {
            "submissionId": int(man_sub["data"]["submissionId"]),
            "expectedTaskVersion": int(man_sub["data"]["taskVersion"]),
            "requestId": str(uuid.uuid4()),
            "decision": "ACCEPT",
            "qualityRating": 4,
            "feedback": "Manual review",
            "evidenceSummary": "Verified",
        },
        jwt=pm1_rev["jwt"],
    )

    syn_sample = run_task_cycle(backend_url, sql, proj1, pm1, pm1_rev, cand_light, "Distractor Synthetic Row", "ACCEPT", 5)
    api_call(backend_url, "POST", "/api/v1/admin/ai/adaptive/journal/replay?limit=200", jwt=admin["jwt"])
    sql.query_scalar(f"UPDATE recommendation_snapshots SET synthetic = true WHERE snapshot_id = {sql_quote(syn_sample['snapshotId'])};")
    sql.query_scalar(f"UPDATE recommendation_decision_events SET synthetic = true WHERE decision_id = {sql_quote(syn_sample['decisionId'])};")
    sql.query_scalar(f"UPDATE adaptive_reviewed_outcomes SET synthetic = true WHERE decision_id = {sql_quote(syn_sample['decisionId'])};")

    # Genuine UTC wall-clock boundary between TRAIN and VALIDATION (zero SQL timestamp mutation!)
    time.sleep(0.3)
    cutoff_at = utc_now_iso()
    time.sleep(1.1)

    # Scope 1: 5 VALIDATION cycles strictly AFTER cutoff_at
    scope1_val = []
    for idx in range(5):
        scope1_val.append(
            run_task_cycle(backend_url, sql, proj1, pm1, pm1_rev, cand_fit, f"S1 Holdout #{idx + 1}", "OVERRIDE", 3)
        )

    # Scope 2: 5 VALIDATION cycles strictly AFTER cutoff_at
    for idx in range(5):
        run_task_cycle(backend_url, sql, proj2, pm2, pm2_rev, cand_light2, f"S2 Holdout #{idx + 1}", "ACCEPT", 4)

    api_call(backend_url, "POST", "/api/v1/admin/ai/adaptive/journal/replay?limit=200", jwt=admin["jwt"])
    time.sleep(0.3)
    eval_as_of = utc_now_iso()

    # Unassigned live comparison task in Scope 1 for BEFORE/AFTER/ROLLBACK/REOPEN on identical candidate state
    compare_task = create_task(
        backend_url,
        pm1["jwt"],
        proj1,
        "UAT Live Compare Task (Exact Same Candidate State)",
        skills=["Java"],
        skill_ids=[java_skill_id],
    )

    # Pre-generate & evaluate Scope 2 (NO_IMPROVEMENT) so Admin UI immediately shows real NO_IMPROVEMENT scope
    _, gen2 = api_call(
        backend_url, "POST", "/api/v1/admin/ai/adaptive/proposals",
        {
            "projectId": proj2,
            "managerId": pm2["id"],
            "mode": "BALANCED",
            "cutoffAt": cutoff_at,
            "idempotencyKey": str(uuid.uuid4()),
        },
        jwt=admin["jwt"],
    )
    p2_id = gen2["data"]["proposalId"]
    _, eval2 = api_call(
        backend_url, "POST", f"/api/v1/admin/ai/adaptive/proposals/{p2_id}/evaluate",
        {
            "evaluationAsOf": eval_as_of,
            "expectedVersion": gen2["data"]["version"],
            "idempotencyKey": str(uuid.uuid4()),
        },
        jwt=admin["jwt"],
    )

    manifest = {
        "seed": SEED,
        "runTag": run_tag,
        "seededAtUtc": utc_now_iso(),
        "cutoffAt": cutoff_at,
        "evalAsOf": eval_as_of,
        "users": {
            "admin": {"id": admin["id"], "email": admin["email"], "fullName": admin["fullName"]},
            "pm1": {"id": pm1["id"], "email": pm1["email"], "fullName": pm1["fullName"]},
            "pm1Reviewer": {"id": pm1_rev["id"], "email": pm1_rev["email"], "fullName": pm1_rev["fullName"]},
            "pmOther": {"id": pm_other["id"], "email": pm_other["email"], "fullName": pm_other["fullName"]},
            "candFit": {"id": cand_fit["id"], "email": cand_fit["email"], "fullName": cand_fit["fullName"]},
            "candLight": {"id": cand_light["id"], "email": cand_light["email"], "fullName": cand_light["fullName"]},
            "pm2": {"id": pm2["id"], "email": pm2["email"], "fullName": pm2["fullName"]},
        },
        "scopes": {
            "insufficient": {"projectId": proj_insuff, "managerId": pm1["id"], "mode": "BALANCED", "sampleCount": 4},
            "improvement": {
                "projectId": proj1,
                "managerId": pm1["id"],
                "mode": "BALANCED",
                "trainCount": len(scope1_train),
                "validationCount": len(scope1_val),
                "compareTaskId": int(compare_task["id"]),
                "reopenValidationTaskId": int(scope1_val[0]["taskId"]),
                "firstTrainSnapshotId": scope1_train[0]["snapshotId"],
            },
            "noImprovement": {
                "projectId": proj2,
                "managerId": pm2["id"],
                "mode": "BALANCED",
                "proposalId": p2_id,
                "evaluatedStatus": eval2["data"]["status"],
            },
        },
        "limitations": [
            "Seeded on an isolated local PostgreSQL 17 container via real HTTP endpoints to verify deterministic end-to-end mechanics.",
            "Metrics measure historical manager preference alignment on small exploratory samples (20 train + 5 holdout), not proven real-world delivery productivity.",
        ],
    }

    out_path = Path(args.manifest_out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print(f"[adaptive-uat-seed] DONE. Wrote non-secret manifest to {out_path}")


if __name__ == "__main__":
    main()
