#!/usr/bin/env python3
"""
Strictly guarded local demo/test seeder for TaskPilot P10.1 Project Analytics.

DEMO/TEST FIXTURE ONLY — never used to backfill production history.
Safety guarantees (fail-closed):
- Requires ANALYTICS_DEMO_PROFILE=analytics-demo
- Requires ANALYTICS_DEMO_BACKEND_URL to be plain http loopback without query/userinfo
- Requires ANALYTICS_DEMO_DB_URL scheme postgresql/postgres, loopback host, no query/fragment,
  and DB name matching ^(taskpilot_uat|taskpilot_analytics_demo)[a-zA-Z0-9_]*$
- Proves HTTP and SQL target the exact same database via a non-destructive target probe
  (or fresh auth/challenge delta for an unverified/absent PM) BEFORE any SQL account activation
  or destructive --reset deletion
- NEVER updates global project_analytics_history_epoch unless --backdate-demo-epoch is passed
  AND zero unrelated projects exist in the database (after optional manifest-scoped --reset)
- --reset requires an exact UUID fixtureMarker in --manifest and verifies matching
  kind/databaseName/projectName/description/exact fixtureMarker/PM ownership on BOTH HTTP and SQL
- Derives every public.tasks row directly from its final task_analytics_history event (exact 1:1 parity)
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Callable
from zoneinfo import ZoneInfo

ALLOWED_HOSTS = {"127.0.0.1", "localhost"}
ALLOWED_DB_SCHEMES = {"postgresql", "postgres"}
ALLOWED_DB_NAME_RE = re.compile(r"^(taskpilot_uat|taskpilot_analytics_demo)[a-zA-Z0-9_]*$")
FIXTURE_MARKER_RE = re.compile(
    r"^fixtureToken=[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)
DEMO_PROJECT_NAME = "Analytics Demo Project"
DEMO_KIND = "DEMO_TEST_FIXTURE_NOT_PRODUCTION_HISTORY"
DEMO_DESCRIPTION_PREFIX = "DEMO/TEST FIXTURE for P10.1 Analytics"
PROJECT_TZ = "Asia/Ho_Chi_Minh"
DEMO_PASSWORD = os.environ.get("ANALYTICS_DEMO_PASSWORD", "LocalDemoOnly!2026")
PM_EMAIL = "analytics-pm@demo.local"
DEMO_EMAILS = {
    PM_EMAIL,
    "analytics-an@demo.local",
    "analytics-minh@demo.local",
    "analytics-linh@demo.local",
}


@dataclass(frozen=True)
class ResetTarget:
    project_id: int
    fixture_marker: str


class HttpStatusError(RuntimeError):
    def __init__(self, status: int, method: str, url: str, body: str) -> None:
        super().__init__(f"{method} {url} -> {status}: {body}")
        self.status = status
        self.body = body


@dataclass(frozen=True)
class HistoryEventSpec:
    version: int
    day_offset: int
    hour: int
    sprint_key: str | None  # "active" or None (backlog)
    status: str
    evidence: str | None
    deleted: bool


@dataclass(frozen=True)
class DemoTaskSpec:
    key: str
    title: str
    assignee_key: str | None  # "an" | "minh" | "linh" | None
    due_kind: str  # "overdue" | "future"
    events: tuple[HistoryEventSpec, ...]

    @property
    def final_event(self) -> HistoryEventSpec:
        return self.events[-1]


# Single source of truth: every public.tasks row mirrors final_event exactly (version, sprint, status, evidence, deleted).
DEMO_TASK_SPECS: tuple[DemoTaskSpec, ...] = (
    DemoTaskSpec(
        "t1", "[DEMO] Payment webhook retry", "an", "future",
        (
            HistoryEventSpec(0, 2, 9, "active", "TODO", None, False),
            HistoryEventSpec(1, 3, 14, "active", "DONE", "INDEPENDENT_ACCEPTED", False),
            HistoryEventSpec(2, 5, 10, "active", "IN_PROGRESS", None, False),
            HistoryEventSpec(3, 6, 13, "active", "DONE", "INDEPENDENT_ACCEPTED", False),
        ),
    ),
    DemoTaskSpec(
        "t2", "[DEMO] Auth audit export", "an", "future",
        (
            HistoryEventSpec(0, 2, 9, "active", "IN_PROGRESS", None, False),
            HistoryEventSpec(1, 4, 11, "active", "DONE", "INDEPENDENT_ACCEPTED", False),
        ),
    ),
    DemoTaskSpec(
        "t3", "[DEMO] Legacy invoice import", "linh", "future",
        (HistoryEventSpec(0, 2, 9, "active", "DONE", "LEGACY_UNVERIFIED", False),),
    ),
    DemoTaskSpec(
        "t4", "[DEMO] Mobile toast layout", "minh", "future",
        (HistoryEventSpec(0, 2, 9, "active", "DONE", "SELF_ATTESTED", False),),
    ),
    DemoTaskSpec(
        "t5", "[DEMO] Sprint chart tooltip", "an", "overdue",
        (
            HistoryEventSpec(0, 2, 9, "active", "TODO", None, False),
            HistoryEventSpec(1, 6, 16, "active", "REVIEW", None, False),
        ),
    ),
    DemoTaskSpec(
        "t6", "[DEMO] Query index tuning", "an", "overdue",
        (HistoryEventSpec(0, 3, 15, "active", "IN_PROGRESS", None, False),),
    ),
    DemoTaskSpec(
        "t7", "[DEMO] RBAC regression check", "an", "future",
        (
            HistoryEventSpec(0, 4, 16, "active", "TODO", None, False),
            HistoryEventSpec(1, 5, 15, "active", "TODO", None, True),
        ),
    ),
    DemoTaskSpec(
        "t8", "[DEMO] Alert rule draft", "an", "future",
        (HistoryEventSpec(0, 7, 9, "active", "TODO", None, False),),
    ),
    DemoTaskSpec(
        "t9", "[DEMO] Role matrix verification", "an", "future",
        (HistoryEventSpec(0, 7, 9, None, "IN_PROGRESS", None, False),),
    ),
    DemoTaskSpec(
        "t10", "[DEMO] Search ranking tweak", "minh", "future",
        (HistoryEventSpec(0, 7, 9, None, "IN_PROGRESS", None, False),),
    ),
    DemoTaskSpec(
        "t11", "[DEMO] Docs changelog update", "minh", "future",
        (HistoryEventSpec(0, 7, 9, None, "TODO", None, False),),
    ),
    DemoTaskSpec(
        "t12", "[DEMO] Cleanup job schedule", "linh", "overdue",
        (HistoryEventSpec(0, 7, 9, None, "REVIEW", None, False),),
    ),
    DemoTaskSpec(
        "t13", "[DEMO] Unassigned API rate limit", None, "overdue",
        (HistoryEventSpec(0, 7, 9, None, "TODO", None, False),),
    ),
    DemoTaskSpec(
        "t14", "[DEMO] Unassigned accessibility pass", None, "future",
        (HistoryEventSpec(0, 7, 9, None, "TODO", None, False),),
    ),
)


def fail(msg: str) -> None:
    print(f"[analytics-demo-seed] BLOCKED: {msg}", file=sys.stderr)
    sys.exit(2)


def validate_guards() -> tuple[str, str, str, str]:
    if os.environ.get("ANALYTICS_DEMO_PROFILE", "").strip() != "analytics-demo":
        fail("ANALYTICS_DEMO_PROFILE must be exactly 'analytics-demo'.")

    backend_url = os.environ.get("ANALYTICS_DEMO_BACKEND_URL", "").strip().rstrip("/")
    parsed_be = urllib.parse.urlparse(backend_url)
    if (
        parsed_be.scheme != "http"
        or parsed_be.hostname not in ALLOWED_HOSTS
        or parsed_be.query
        or parsed_be.fragment
        or parsed_be.username
        or parsed_be.password
    ):
        fail(f"ANALYTICS_DEMO_BACKEND_URL must be plain http loopback without query/userinfo, got: {backend_url}")

    db_url = os.environ.get("ANALYTICS_DEMO_DB_URL", "").strip()
    parsed_db = urllib.parse.urlparse(db_url)
    db_name = parsed_db.path.lstrip("/")
    if parsed_db.scheme not in ALLOWED_DB_SCHEMES:
        fail(f"ANALYTICS_DEMO_DB_URL scheme must be postgresql/postgres, got: {parsed_db.scheme}")
    if parsed_db.query or parsed_db.fragment:
        fail("ANALYTICS_DEMO_DB_URL must not contain query parameters or fragments (prevents libpq host/dbname override).")
    if parsed_db.hostname not in ALLOWED_HOSTS:
        fail(f"ANALYTICS_DEMO_DB_URL must be loopback, got: {parsed_db.hostname}")
    if not ALLOWED_DB_NAME_RE.fullmatch(db_name):
        fail(f"Database name must match {ALLOWED_DB_NAME_RE.pattern}, got: {db_name}")

    db_user = parsed_db.username or "uat"
    return backend_url, db_url, db_user, db_name


def has_exact_fixture_marker(description: str, fixture_marker: str) -> bool:
    return bool(re.search(rf"(?:^|\s){re.escape(fixture_marker)}(?:\s|$)", description or ""))


def validate_reset_manifest(manifest_path: Path, db_name: str) -> ResetTarget | None:
    if not manifest_path.is_file():
        return None
    try:
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as err:
        fail(f"Refusing --reset: invalid manifest JSON ({err}).")
    if data.get("kind") != DEMO_KIND:
        fail(f"Refusing --reset: manifest kind mismatch ({data.get('kind')!r}).")
    if data.get("databaseName") != db_name:
        fail(f"Refusing --reset: manifest databaseName ({data.get('databaseName')!r}) != target ({db_name!r}).")
    if data.get("projectName") != DEMO_PROJECT_NAME:
        fail(f"Refusing --reset: manifest projectName mismatch ({data.get('projectName')!r}).")
    pid = data.get("projectId")
    if not isinstance(pid, int) or pid <= 0:
        fail(f"Refusing --reset: invalid manifest projectId ({pid!r}).")
    marker = data.get("fixtureMarker")
    if not isinstance(marker, str) or not FIXTURE_MARKER_RE.fullmatch(marker):
        fail(
            f"Refusing --reset: manifest missing valid UUID fixtureMarker ({marker!r}). "
            "Legacy manifests without exact fixtureMarker fail closed."
        )
    return ResetTarget(project_id=pid, fixture_marker=marker)


def verify_http_sql_same_project(sql_exec: Callable[[str], str], project_id: int, fixture_marker: str) -> None:
    matched = sql_exec(
        f"SELECT count(*) FROM public.projects "
        f"WHERE id = {project_id} AND description LIKE {q('%' + fixture_marker + '%')};"
    ).strip()
    if matched != "1":
        fail(
            "HTTP backend and SQL target do not appear to point to the same database "
            f"(marker project {project_id} not found in SQL). Aborting before any SQL mutation."
        )


def assert_exclusive_for_epoch_backdate(sql_exec: Callable[[str], str], owned_project_id: int | None) -> None:
    if owned_project_id is None:
        other_count = int(sql_exec("SELECT count(*) FROM public.projects;").strip() or "0")
    else:
        other_count = int(
            sql_exec(f"SELECT count(*) FROM public.projects WHERE id <> {owned_project_id};").strip() or "0"
        )
    if other_count > 0:
        fail(
            f"Refusing to backdate global project_analytics_history_epoch: "
            f"{other_count} unrelated project(s) exist in the target database."
        )


def q(val: str) -> str:
    return "'" + val.replace("'", "''") + "'"


class LocalSql:
    def __init__(self, db_url: str, db_user: str, db_name: str) -> None:
        self.db_url = db_url
        self.db_user = db_user
        self.db_name = db_name
        self.container = os.environ.get("ANALYTICS_DEMO_PG_CONTAINER", "").strip()
        self.psql = shutil.which("psql")

    def exec(self, sql: str) -> str:
        if self.container:
            cmd = [
                "docker", "exec", "-i", self.container,
                "psql", "-U", self.db_user, "-d", self.db_name,
                "-v", "ON_ERROR_STOP=1", "-t", "-A",
            ]
        elif self.psql:
            cmd = [self.psql, self.db_url, "-v", "ON_ERROR_STOP=1", "-t", "-A"]
        else:
            fail("Neither ANALYTICS_DEMO_PG_CONTAINER nor psql binary is available.")
        res = subprocess.run(cmd, input=sql, text=True, capture_output=True)
        if res.returncode != 0:
            fail(f"SQL failed: {res.stderr.strip()}")
        return res.stdout.strip()


def http_json(method: str, url: str, payload: dict | None = None, token: str | None = None) -> tuple[int, dict]:
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as err:
        body = err.read().decode("utf-8", errors="replace")
        raise HttpStatusError(err.code, method, url, body) from err


def try_http_json(
    method: str,
    url: str,
    payload: dict | None = None,
    token: str | None = None,
    allow_statuses: tuple[int, ...] = (),
) -> tuple[int, dict | None]:
    try:
        return http_json(method, url, payload, token)
    except HttpStatusError as err:
        if err.status in allow_statuses:
            return err.status, None
        raise


def prove_same_database_via_probe_project(
    backend_url: str,
    sql_exec: Callable[[str], str],
    pm_token: str,
) -> None:
    probe_marker = f"targetProbe={uuid.uuid4()}"
    probe_name = f"Analytics Target Probe {uuid.uuid4().hex[:12]}"
    probe_desc = f"{DEMO_DESCRIPTION_PREFIX} {probe_marker}"
    probe_id: int | None = None
    try:
        _, probe_res = http_json(
            "POST",
            f"{backend_url}/api/v1/projects",
            {
                "name": probe_name,
                "description": probe_desc,
                "heuristicMode": "BALANCED",
                "timezoneId": PROJECT_TZ,
            },
            pm_token,
        )
        probe_id = int(probe_res["data"]["id"])
        matched = sql_exec(
            f"SELECT count(*) FROM public.projects "
            f"WHERE id = {probe_id} AND description = {q(probe_desc)};"
        ).strip()
        if matched != "1":
            fail(
                "HTTP backend and SQL target do not appear to point to the same database "
                f"(probe project {probe_id} not found in SQL). Aborting before any SQL mutation or project deletion."
            )
    finally:
        if probe_id is not None:
            try:
                http_json(
                    "DELETE",
                    f"{backend_url}/api/v1/projects/{probe_id}",
                    {
                        "confirmationText": f"DELETE {probe_id}",
                        "requestId": str(uuid.uuid4()),
                    },
                    pm_token,
                )
            except Exception as err:
                print(
                    f"[analytics-demo-seed] WARN: failed to delete probe project {probe_id}: {err}",
                    file=sys.stderr,
                )


def bootstrap_pm_and_prove_same_db(backend_url: str, sql: LocalSql) -> tuple[int, str]:
    status, login_body = try_http_json(
        "POST",
        f"{backend_url}/api/v1/auth/login",
        {"email": PM_EMAIL, "password": DEMO_PASSWORD},
        allow_statuses=(401,),
    )

    if status == 200 and login_body and (login_body.get("data") or {}).get("token"):
        pm_token = login_body["data"]["token"]
        prove_same_database_via_probe_project(backend_url, sql.exec, pm_token)
        row = sql.exec(
            f"SELECT id || '|' || COALESCE(email_verified::text, 'false') "
            f"FROM public.users WHERE lower(email) = lower({q(PM_EMAIL)}) LIMIT 1;"
        ).strip()
        if not row:
            fail("HTTP backend and SQL target disagree: PM user missing in SQL after probe check.")
        pm_id_str, verified = row.split("|", 1)
        if verified != "true":
            fail("HTTP backend and SQL target disagree on PM verification state.")
        return int(pm_id_str), pm_token

    if status == 200 and login_body and (login_body.get("data") or {}).get("outcome") == "EMAIL_VERIFICATION_REQUIRED":
        row = sql.exec(
            f"SELECT id || '|' || COALESCE(email_verified::text, 'false') "
            f"FROM public.users WHERE lower(email) = lower({q(PM_EMAIL)}) LIMIT 1;"
        ).strip()
        if not row:
            fail(
                "HTTP backend and SQL target disagree: pending PM exists on HTTP but not in SQL. "
                "Aborting before any SQL mutation or reset."
            )
        pm_id_str, verified = row.split("|", 1)
        if verified == "true":
            fail(
                "HTTP backend and SQL target disagree on PM verification state. "
                "Aborting before any SQL mutation or reset."
            )
        pm_id = int(pm_id_str)
        if sql.exec("SELECT to_regclass('public.password_reset_tokens') IS NOT NULL;").strip() != "t":
            fail(
                "Target SQL database is missing public.password_reset_tokens; "
                "cannot prove HTTP/SQL identity before activating pending PM account."
            )
        before_max_id = int(
            sql.exec(
                f"SELECT COALESCE(max(id), 0) FROM public.password_reset_tokens "
                f"WHERE user_id = {pm_id} AND purpose = 'EMAIL_VERIFY';"
            ).strip() or "0"
        )
        http_json("POST", f"{backend_url}/api/v1/auth/verify-email/resend", {"email": PM_EMAIL})
        after_max_id = int(
            sql.exec(
                f"SELECT COALESCE(max(id), 0) FROM public.password_reset_tokens "
                f"WHERE user_id = {pm_id} AND purpose = 'EMAIL_VERIFY';"
            ).strip() or "0"
        )
        if after_max_id <= before_max_id:
            fail(
                "HTTP backend and SQL target do not appear to point to the same database "
                "(verification challenge did not appear in SQL). Aborting before any SQL mutation or reset."
            )
        sql.exec(
            f"UPDATE public.users SET email_verified = true, account_state = 'ACTIVE', status = 'AVAILABLE' "
            f"WHERE id = {pm_id} AND lower(email) = lower({q(PM_EMAIL)});"
        )
        _, verified_login = http_json(
            "POST",
            f"{backend_url}/api/v1/auth/login",
            {"email": PM_EMAIL, "password": DEMO_PASSWORD},
        )
        pm_token = verified_login["data"]["token"]
        prove_same_database_via_probe_project(backend_url, sql.exec, pm_token)
        return pm_id, pm_token

    if status == 401:
        row = sql.exec(
            f"SELECT id || '|' || COALESCE(email_verified::text, 'false') "
            f"FROM public.users WHERE lower(email) = lower({q(PM_EMAIL)}) LIMIT 1;"
        ).strip()
        if row:
            fail(
                f"{PM_EMAIL} exists in SQL but HTTP login returned 401. "
                "Aborting before any SQL mutation or reset."
            )
        before_max_user_id = int(sql.exec("SELECT COALESCE(max(id), 0) FROM public.users;").strip() or "0")
        reg_status, _ = try_http_json(
            "POST",
            f"{backend_url}/api/v1/auth/register",
            {"email": PM_EMAIL, "password": DEMO_PASSWORD, "fullName": "Minh PM"},
            allow_statuses=(409,),
        )
        if reg_status == 409:
            fail(
                "HTTP backend and SQL target do not appear to point to the same database "
                f"({PM_EMAIL} already exists on HTTP but is absent in SQL). Aborting before any SQL mutation."
            )
        after_row = sql.exec(
            f"SELECT id || '|' || COALESCE(email_verified::text, 'false') || '|' || COALESCE(account_state::text, '') "
            f"FROM public.users WHERE lower(email) = lower({q(PM_EMAIL)}) LIMIT 1;"
        ).strip()
        if not after_row:
            fail(
                "HTTP backend and SQL target do not appear to point to the same database "
                "(newly registered PM missing in SQL). Aborting before any SQL mutation."
            )
        pm_id_str, verified, account_state = after_row.split("|", 2)
        pm_id = int(pm_id_str)
        if pm_id <= before_max_user_id or verified != "false" or account_state != "PENDING_EMAIL":
            fail(
                "HTTP backend and SQL target disagree on newly registered PM state. "
                "Aborting before any SQL mutation."
            )
        sql.exec(
            f"UPDATE public.users SET email_verified = true, account_state = 'ACTIVE', status = 'AVAILABLE' "
            f"WHERE id = {pm_id} AND lower(email) = lower({q(PM_EMAIL)});"
        )
        _, verified_login = http_json(
            "POST",
            f"{backend_url}/api/v1/auth/login",
            {"email": PM_EMAIL, "password": DEMO_PASSWORD},
        )
        pm_token = verified_login["data"]["token"]
        prove_same_database_via_probe_project(backend_url, sql.exec, pm_token)
        return pm_id, pm_token

    fail(f"Unexpected HTTP login response while verifying PM identity: status={status}.")


def verify_reset_target_matches_both_http_and_sql(
    backend_url: str,
    sql_exec: Callable[[str], str],
    pm_id: int,
    pm_token: str,
    reset_target: ResetTarget,
) -> bool:
    sql_raw = sql_exec(
        f"SELECT json_build_object("
        f"'name', p.name, "
        f"'description', p.description, "
        f"'isManager', EXISTS ("
        f"SELECT 1 FROM public.project_members m "
        f"WHERE m.project_id = p.id AND m.user_id = {pm_id} AND m.role = 'MANAGER'"
        f"))::text "
        f"FROM public.projects p WHERE p.id = {reset_target.project_id};"
    ).strip()
    http_status, http_body = try_http_json(
        "GET",
        f"{backend_url}/api/v1/projects/{reset_target.project_id}",
        token=pm_token,
        allow_statuses=(404,),
    )
    if not sql_raw and http_status == 404:
        return False
    if not sql_raw or http_status != 200 or not http_body:
        fail(
            f"Refusing --reset: HTTP (status={http_status}) and SQL (present={bool(sql_raw)}) "
            f"disagree on project {reset_target.project_id}."
        )
    sql_proj = json.loads(sql_raw)
    http_proj = http_body.get("data") or {}
    sql_desc = sql_proj.get("description") or ""
    http_desc = http_proj.get("description") or ""
    if (
        sql_proj.get("name") != DEMO_PROJECT_NAME
        or http_proj.get("name") != DEMO_PROJECT_NAME
        or not sql_desc.startswith(DEMO_DESCRIPTION_PREFIX)
        or not http_desc.startswith(DEMO_DESCRIPTION_PREFIX)
        or not has_exact_fixture_marker(sql_desc, reset_target.fixture_marker)
        or not has_exact_fixture_marker(http_desc, reset_target.fixture_marker)
        or sql_desc != http_desc
        or sql_proj.get("isManager") is not True
    ):
        fail(
            f"Refusing --reset: project {reset_target.project_id} failed exact HTTP+SQL "
            "name/description/fixtureMarker/ownership verification."
        )
    return True


def register_or_login(backend_url: str, sql: LocalSql, email: str, full_name: str) -> tuple[int, str]:
    if email not in DEMO_EMAILS:
        fail(f"Unexpected demo email: {email}")
    row = sql.exec(
        f"SELECT id || '|' || COALESCE(email_verified::text, 'false') "
        f"FROM public.users WHERE lower(email) = lower({q(email)}) LIMIT 1;"
    )
    if not row:
        http_json("POST", f"{backend_url}/api/v1/auth/register", {
            "email": email,
            "password": DEMO_PASSWORD,
            "fullName": full_name,
        })
        sql.exec(
            f"UPDATE public.users SET email_verified = true, account_state = 'ACTIVE', status = 'AVAILABLE' "
            f"WHERE lower(email) = lower({q(email)});"
        )
        existing_id = sql.exec(f"SELECT id FROM public.users WHERE lower(email) = lower({q(email)}) LIMIT 1;")
    else:
        existing_id, verified = row.split("|", 1)
        if verified != "true":
            sql.exec(
                f"UPDATE public.users SET email_verified = true, account_state = 'ACTIVE', status = 'AVAILABLE' "
                f"WHERE id = {int(existing_id)} AND lower(email) = lower({q(email)});"
            )
    _, login_body = http_json("POST", f"{backend_url}/api/v1/auth/login", {
        "email": email,
        "password": DEMO_PASSWORD,
    })
    return int(existing_id), login_body["data"]["token"]


def main() -> None:
    parser = argparse.ArgumentParser(description="Seed guarded local Analytics demo project")
    parser.add_argument("--manifest", required=True, help="Output JSON manifest path")
    parser.add_argument("--reset", action="store_true", help="Delete the previous manifest-owned fixture project before seeding")
    parser.add_argument(
        "--backdate-demo-epoch",
        action="store_true",
        help="Backdate global project_analytics_history_epoch by 5 days (only allowed when zero unrelated projects exist)",
    )
    args = parser.parse_args()

    backend_url, db_url, db_user, db_name = validate_guards()
    sql = LocalSql(db_url, db_user, db_name)
    manifest_path = Path(args.manifest)

    reset_target: ResetTarget | None = None
    if args.reset:
        reset_target = validate_reset_manifest(manifest_path, db_name)

    # Prove HTTP and SQL target the exact same DB BEFORE any SQL account activation or destructive reset.
    pm_id, pm_token = bootstrap_pm_and_prove_same_db(backend_url, sql)

    if reset_target is not None:
        if verify_reset_target_matches_both_http_and_sql(backend_url, sql.exec, pm_id, pm_token, reset_target):
            http_json("DELETE", f"{backend_url}/api/v1/projects/{reset_target.project_id}", {
                "confirmationText": f"DELETE {reset_target.project_id}",
                "requestId": str(uuid.uuid4()),
            }, pm_token)

    # Fail closed BEFORE creating any demo project or demo members if caller asks to backdate epoch in a populated DB.
    if args.backdate_demo_epoch:
        assert_exclusive_for_epoch_backdate(sql.exec, None)

    an_id, _ = register_or_login(backend_url, sql, "analytics-an@demo.local", "An Nguyen")
    minh_id, _ = register_or_login(backend_url, sql, "analytics-minh@demo.local", "Minh Tran")
    linh_id, _ = register_or_login(backend_url, sql, "analytics-linh@demo.local", "Linh Pham")

    fixture_marker = f"fixtureToken={uuid.uuid4()}"
    _, proj_res = http_json("POST", f"{backend_url}/api/v1/projects", {
        "name": DEMO_PROJECT_NAME,
        "description": f"{DEMO_DESCRIPTION_PREFIX} (Burndown, Velocity, Workload). Not production history. {fixture_marker}",
        "heuristicMode": "BALANCED",
        "timezoneId": PROJECT_TZ,
    }, pm_token)
    project_id = int(proj_res["data"]["id"])

    # Defense-in-depth confirmation before writing demo rows to the newly created fixture project.
    verify_http_sql_same_project(sql.exec, project_id, fixture_marker)

    if args.backdate_demo_epoch:
        assert_exclusive_for_epoch_backdate(sql.exec, project_id)

    sql.exec(f"UPDATE public.projects SET workflow_mode = 'SCRUM' WHERE id = {project_id};")
    for uid in (an_id, minh_id, linh_id):
        sql.exec(
            f"INSERT INTO public.project_members (project_id, user_id, role, joined_at) "
            f"VALUES ({project_id}, {uid}, 'MEMBER', NOW()) ON CONFLICT DO NOTHING;"
        )

    zone = ZoneInfo(PROJECT_TZ)
    today = datetime.now(zone).date()
    start_active = today - timedelta(days=7)

    epoch_backdated = False
    if args.backdate_demo_epoch:
        epoch_day = today - timedelta(days=5)  # Days 0..1 intentionally lack history -> PARTIAL!
        epoch_instant = datetime(epoch_day.year, epoch_day.month, epoch_day.day, 0, 0, 0, tzinfo=zone).astimezone(timezone.utc)
        sql.exec(
            f"INSERT INTO public.project_analytics_history_epoch (id, started_at) VALUES (1, {q(epoch_instant.isoformat())}) "
            f"ON CONFLICT (id) DO UPDATE SET started_at = EXCLUDED.started_at;"
        )
        epoch_backdated = True
    else:
        existing_epoch = sql.exec("SELECT started_at FROM public.project_analytics_history_epoch WHERE id = 1;").strip()
        epoch_instant = datetime.fromisoformat(existing_epoch.replace(" ", "T")) if existing_epoch else None

    def create_sprint(name: str, s_start: str, s_end: str, status: str, closed_at: str | None = None) -> int:
        closed_sql = q(closed_at) if closed_at else "NULL"
        by_sql = str(pm_id) if closed_at else "NULL"
        out = sql.exec(
            f"INSERT INTO public.sprints (project_id, name, goal, status, start_date, end_date, completed_at, completed_by_user_id, version) "
            f"VALUES ({project_id}, {q(name)}, 'Demo fixture sprint', {q(status)}, {q(s_start)}, {q(s_end)}, {closed_sql}, {by_sql}, 1) "
            f"RETURNING id;"
        )
        return int(out.splitlines()[0])

    s1_end = today - timedelta(days=36)
    s2_end = today - timedelta(days=22)
    s3_end = today - timedelta(days=8)

    s1_id = create_sprint(
        "Sprint 1 (Legacy Pre-Snapshot)",
        (s1_end - timedelta(days=13)).isoformat(),
        s1_end.isoformat(),
        "COMPLETED",
        datetime(s1_end.year, s1_end.month, s1_end.day, 17, 0, tzinfo=zone).astimezone(timezone.utc).isoformat(),
    )
    s2_id = create_sprint(
        "Sprint 2 (Alpha Delivery)",
        (s2_end - timedelta(days=13)).isoformat(),
        s2_end.isoformat(),
        "COMPLETED",
        datetime(s2_end.year, s2_end.month, s2_end.day, 17, 0, tzinfo=zone).astimezone(timezone.utc).isoformat(),
    )
    s3_id = create_sprint(
        "Sprint 3 (Beta Delivery)",
        (s3_end - timedelta(days=13)).isoformat(),
        s3_end.isoformat(),
        "COMPLETED",
        datetime(s3_end.year, s3_end.month, s3_end.day, 17, 0, tzinfo=zone).astimezone(timezone.utc).isoformat(),
    )
    s4_id = create_sprint(
        "Sprint 4 (Current Demo)",
        start_active.isoformat(),
        today.isoformat(),
        "ACTIVE",
        None,
    )

    s2_payload = json.dumps([
        {"taskId": 9001, "status": "DONE", "completionEvidenceStatus": "INDEPENDENT_ACCEPTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9002, "status": "DONE", "completionEvidenceStatus": "INDEPENDENT_ACCEPTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9003, "status": "DONE", "completionEvidenceStatus": "INDEPENDENT_ACCEPTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9004, "status": "DONE", "completionEvidenceStatus": "LEGACY_UNVERIFIED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9005, "status": "DONE", "completionEvidenceStatus": "SELF_ATTESTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9006, "status": "REVIEW", "completionEvidenceStatus": None, "closureAction": "CARRIED_OVER"},
    ])
    s2_closed = datetime(s2_end.year, s2_end.month, s2_end.day, 17, 0, tzinfo=zone).astimezone(timezone.utc).isoformat()
    sql.exec(
        f"INSERT INTO public.sprint_closure_snapshots "
        f"(sprint_id, project_id, sprint_name, sprint_version_at_close, carryover_destination, total_tasks_at_close, "
        f"done_tasks_retained, carried_over_total, carried_over_todo, carried_over_in_progress, carried_over_review, "
        f"snapshot_payload_json, closed_by_user_id, closed_at, request_id) "
        f"VALUES ({s2_id}, {project_id}, 'Sprint 2 (Alpha Delivery)', 1, 'BACKLOG', 6, 5, 1, 0, 0, 1, "
        f"{q(s2_payload)}, {pm_id}, {q(s2_closed)}, {q(str(uuid.uuid4()))});"
    )

    s3_payload = json.dumps([
        {"taskId": 9011, "status": "DONE", "completionEvidenceStatus": "INDEPENDENT_ACCEPTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9012, "status": "DONE", "completionEvidenceStatus": "INDEPENDENT_ACCEPTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9013, "status": "DONE", "completionEvidenceStatus": "INDEPENDENT_ACCEPTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9014, "status": "DONE", "completionEvidenceStatus": "INDEPENDENT_ACCEPTED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9015, "status": "DONE", "completionEvidenceStatus": "LEGACY_UNVERIFIED", "closureAction": "RETAINED_DONE"},
        {"taskId": 9016, "status": "TODO", "completionEvidenceStatus": None, "closureAction": "CARRIED_OVER"},
        {"taskId": 9017, "status": "IN_PROGRESS", "completionEvidenceStatus": None, "closureAction": "CARRIED_OVER"},
    ])
    s3_closed = datetime(s3_end.year, s3_end.month, s3_end.day, 17, 0, tzinfo=zone).astimezone(timezone.utc).isoformat()
    s3_corr_at = (datetime(s3_end.year, s3_end.month, s3_end.day, 17, 0, tzinfo=zone) + timedelta(days=1)).astimezone(timezone.utc).isoformat()
    sql.exec(
        f"INSERT INTO public.sprint_closure_snapshots "
        f"(sprint_id, project_id, sprint_name, sprint_version_at_close, carryover_destination, total_tasks_at_close, "
        f"done_tasks_retained, carried_over_total, carried_over_todo, carried_over_in_progress, carried_over_review, "
        f"snapshot_payload_json, closed_by_user_id, closed_at, request_id) "
        f"VALUES ({s3_id}, {project_id}, 'Sprint 3 (Beta Delivery)', 1, 'SPRINT', 7, 5, 2, 1, 1, 0, "
        f"{q(s3_payload)}, {pm_id}, {q(s3_closed)}, {q(str(uuid.uuid4()))});"
    )
    sql.exec(
        f"INSERT INTO public.sprint_closure_corrections "
        f"(project_id, sprint_id, task_id, correction_type, reason, actor_user_id, occurred_at) "
        f"VALUES ({project_id}, {s3_id}, 9011, 'AUDITED_CORRECTION', 'Demo QA regression after sprint closure', {pm_id}, {q(s3_corr_at)});"
    )

    now_utc = datetime.now(timezone.utc)
    overdue_due = (now_utc - timedelta(days=2)).isoformat()
    future_due = (now_utc + timedelta(days=5)).isoformat()
    assignees = {"an": an_id, "minh": minh_id, "linh": linh_id, None: None}

    def day_at(offset_from_active_start: int, hour: int) -> str:
        d = start_active + timedelta(days=offset_from_active_start)
        return datetime(d.year, d.month, d.day, hour, 0, tzinfo=zone).astimezone(timezone.utc).isoformat()

    created_tasks: dict[str, int] = {}
    for spec in DEMO_TASK_SPECS:
        final = spec.final_event
        sprint_val = s4_id if final.sprint_key == "active" else None
        s_sql = str(sprint_val) if sprint_val is not None else "NULL"
        assignee_id = assignees[spec.assignee_key]
        a_sql = str(assignee_id) if assignee_id is not None else "NULL"
        due_val = overdue_due if spec.due_kind == "overdue" else future_due
        e_sql = q(final.evidence) if final.evidence else "NULL"
        deleted_at_val = day_at(final.day_offset, final.hour) if final.deleted else None
        del_sql = q(deleted_at_val) if deleted_at_val else "NULL"
        completed_sql = q(day_at(final.day_offset, final.hour)) if final.status == "DONE" else "NULL"
        out = sql.exec(
            f"INSERT INTO public.tasks "
            f"(project_id, sprint_id, title, status, assignee_id, reporter_id, due_date, completed_at, "
            f"completion_evidence_status, deleted_at, priority, difficulty_level, version) "
            f"VALUES ({project_id}, {s_sql}, {q(spec.title)}, {q(final.status)}, {a_sql}, {pm_id}, "
            f"{q(due_val)}, {completed_sql}, {e_sql}, {del_sql}, 'MEDIUM', 2, {final.version}) "
            f"RETURNING id;"
        )
        task_id = int(out.splitlines()[0])
        created_tasks[spec.key] = task_id

        for ev in spec.events:
            ev_sprint = s4_id if ev.sprint_key == "active" else None
            ev_s_sql = str(ev_sprint) if ev_sprint is not None else "NULL"
            ev_e_sql = q(ev.evidence) if ev.evidence else "NULL"
            ev_del_sql = "true" if ev.deleted else "false"
            sql.exec(
                f"INSERT INTO public.task_analytics_history "
                f"(project_id, task_id, task_version, sprint_id, status, evidence_status, deleted, event_kind, occurred_at) "
                f"VALUES ({project_id}, {task_id}, {ev.version}, {ev_s_sql}, {q(ev.status)}, {ev_e_sql}, {ev_del_sql}, 'WRITE', {q(day_at(ev.day_offset, ev.hour))});"
            )

    # Verify exact 1:1 parity between every public.tasks row and its latest task_analytics_history row.
    mismatches = sql.exec(
        f"""
        WITH latest AS (
            SELECT DISTINCT ON (task_id)
                task_id, task_version, sprint_id, status, evidence_status, deleted
            FROM public.task_analytics_history
            WHERE project_id = {project_id}
            ORDER BY task_id, task_version DESC, occurred_at DESC, id DESC
        )
        SELECT count(*)
        FROM public.tasks t
        LEFT JOIN latest l ON l.task_id = t.id
        WHERE t.project_id = {project_id}
          AND (
              l.task_id IS NULL
              OR l.task_version <> t.version
              OR l.sprint_id IS DISTINCT FROM t.sprint_id
              OR l.status <> t.status::text
              OR l.evidence_status IS DISTINCT FROM t.completion_evidence_status
              OR l.deleted <> (t.deleted_at IS NOT NULL)
          );
        """
    ).strip()
    assert mismatches == "0", f"Found {mismatches} task/history parity mismatches"

    # Live HTTP cross-check against backend Analytics APIs
    _, bd = http_json("GET", f"{backend_url}/api/v1/projects/{project_id}/analytics/burndown?sprintId={s4_id}&zone={PROJECT_TZ}", token=pm_token)
    _, vel = http_json("GET", f"{backend_url}/api/v1/projects/{project_id}/analytics/velocity?limit=12&zone={PROJECT_TZ}", token=pm_token)
    _, wl = http_json("GET", f"{backend_url}/api/v1/projects/{project_id}/analytics/workload", token=pm_token)

    bd_data = bd["data"]
    vel_data = vel["data"]
    wl_data = wl["data"]

    if epoch_backdated:
        assert bd_data["coverage"]["status"] == "PARTIAL", bd_data
        assert bd_data["days"][0]["scopeTasks"] is None and bd_data["days"][1]["scopeTasks"] is None, bd_data
    last_day = bd_data["days"][-1]
    assert (last_day["scopeTasks"], last_day["acceptedDoneTasks"], last_day["legacyDoneTasks"], last_day["selfAttestedDoneTasks"], last_day["remainingTasks"]) == (7, 2, 1, 1, 5), last_day
    assert vel_data["coverage"]["status"] == "PARTIAL", vel_data
    assert len(vel_data["sprints"]) == 3, vel_data
    assert vel_data["sprints"][0]["coverageStatus"] == "MISSING_SNAPSHOT", vel_data
    assert vel_data["sprints"][1]["acceptedDoneTasks"] == 3 and vel_data["sprints"][1]["legacyDoneTasks"] == 1 and vel_data["sprints"][1]["selfAttestedDoneTasks"] == 1, vel_data
    assert vel_data["sprints"][2]["acceptedDoneTasks"] == 4 and len(vel_data["sprints"][2]["corrections"]) == 1, vel_data
    assert wl_data["unassignedOpenTasks"] == 2 and wl_data["unassignedOverdueTasks"] == 1, wl_data

    manifest = {
        "kind": DEMO_KIND,
        "generatedAtUtc": datetime.now(timezone.utc).isoformat(),
        "backendUrl": backend_url,
        "databaseName": db_name,
        "projectId": project_id,
        "projectName": DEMO_PROJECT_NAME,
        "timezone": PROJECT_TZ,
        "fixtureMarker": fixture_marker,
        "epochBackdated": epoch_backdated,
        "epochStartedAt": epoch_instant.isoformat() if epoch_instant else None,
        "credentials": {
            "managerEmail": "analytics-pm@demo.local",
            "passwordEnv": "ANALYTICS_DEMO_PASSWORD (local demo only)",
        },
        "sprints": {
            "legacyClosed": s1_id,
            "alphaClosed": s2_id,
            "betaClosed": s3_id,
            "activeDemo": s4_id,
        },
        "tasks": created_tasks,
        "verifiedApiSummary": {
            "burndownCoverage": bd_data["coverage"]["status"],
            "burndownDays": bd_data["days"],
            "velocityCoverage": vel_data["coverage"]["status"],
            "velocitySprints": len(vel_data["sprints"]),
            "workloadMembers": wl_data["members"],
            "unassignedOpenTasks": wl_data["unassignedOpenTasks"],
            "unassignedOverdueTasks": wl_data["unassignedOverdueTasks"],
        },
    }
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print(f"[analytics-demo-seed] OK projectId={project_id} epochBackdated={epoch_backdated} manifest={manifest_path}")


if __name__ == "__main__":
    main()
