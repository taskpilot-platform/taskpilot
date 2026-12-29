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

Two profiles share one flow. "smoke" (default) is 20 training + 5 holdout samples with no randomness in the
manager's choices. "large" is 100 + 20 samples with varied skills, overlapping work and a noisy manager.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import random
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections import Counter, deque
from dataclasses import dataclass, field, replace
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Callable

SEED = 20261216
ALLOWED_LOOPBACK_HOSTS = {"127.0.0.1", "localhost"}
ADAPTIVE_API = "/api/v1/admin/ai/adaptive"

# The server needs 20 training and 5 holdout samples, keeps only the first 20 holdout samples and
# stops at 500 outcomes per scope. 400 leaves room for the samples that must be excluded.
TRAIN_RANGE = (20, 400)
VALIDATION_RANGE = (5, 20)
INSUFFICIENT_SAMPLES = 4
DATASET_PAGE_SIZE = 200
JOURNAL_TIMEOUT_SECONDS = 180
LOGIN_REFRESH_SECONDS = 1800
DUE_IN_DAYS = 14


@dataclass(frozen=True)
class Person:
    key: str
    names: tuple[str, str]  # in the improvement project, in the no-improvement project
    skills: dict[str, int]
    rating: float  # mean quality rating of this person's accepted work


@dataclass(frozen=True)
class Profile:
    train: int
    validation: int
    team: tuple[Person, ...]
    requests: tuple[tuple[str, tuple[str, ...]], ...]  # task title, required skills
    live_requests: tuple[tuple[str, tuple[str, ...]], ...]  # left unassigned for the demo
    background: dict[str, int]  # tasks that stay open during the whole run
    manager_alpha: float  # how much the generated PM1 values skill fit against workload (0..1)
    manager_noise: float  # Gumbel scale of PM1's inconsistency
    rating_spread: float
    max_open: int  # how many generated tasks may overlap
    distractors: int  # of each kind
    delayed_reviews: int  # decided before the cutoff, reviewed after it


PROFILES = {
    "smoke": Profile(
        train=20,
        validation=5,
        team=(
            Person("fit", ("Minh Specialist (Fit 5)", "Scope2 Specialist"), {"Java": 5}, 3),
            Person("light", ("An Generalist (Low Load)", "Scope2 Generalist"), {"Java": 2}, 4),
        ),
        requests=(("Java task", ("Java",)),),
        live_requests=(("UAT Live Compare Task (Exact Same Candidate State)", ("Java",)),),
        background={"fit": 3},
        manager_alpha=1.0,
        manager_noise=0.0,
        rating_spread=0.0,
        max_open=0,
        distractors=1,
        delayed_reviews=0,
    ),
    "large": Profile(
        train=100,
        validation=20,
        team=(
            Person("backend", ("Minh Backend (UAT)", "Khoa Backend (UAT)"),
                   {"Java": 5, "PostgreSQL": 4, "Testing": 2}, 4.4),
            Person("frontend", ("Lan Frontend (UAT)", "Vy Frontend (UAT)"),
                   {"React": 5, "UI Design": 4, "Testing": 2}, 4.2),
            Person("devops", ("Quang DevOps (UAT)", "Đức DevOps (UAT)"),
                   {"DevOps": 5, "PostgreSQL": 3, "Java": 2}, 4.0),
            Person("fullstack", ("Hà Fullstack (UAT)", "Ngân Fullstack (UAT)"),
                   {"Java": 3, "React": 3, "Testing": 3, "PostgreSQL": 2}, 3.6),
            Person("tester", ("Thảo QA (UAT)", "Trang QA (UAT)"),
                   {"Testing": 5, "React": 2, "Java": 2}, 4.1),
            Person("junior", ("Long Junior (UAT)", "Phúc Junior (UAT)"),
                   {"Java": 2, "React": 2, "DevOps": 2, "UI Design": 2}, 3.1),
        ),
        requests=(
            ("Add a REST endpoint", ("Java",)),
            ("Store audit history", ("Java", "PostgreSQL")),
            ("Tune a slow query", ("PostgreSQL",)),
            ("Build a settings screen", ("React",)),
            ("Redesign the task card", ("React", "UI Design")),
            ("Write a regression suite", ("Testing",)),
            ("Cover the service layer with tests", ("Java", "Testing")),
            ("Fix the deployment pipeline", ("DevOps",)),
            ("Package the backend image", ("DevOps", "Java")),
            ("Deliver the export feature", ("React", "Java", "Testing")),
        ),
        live_requests=(
            ("UAT Live Compare Task (Exact Same Candidate State)", ("Java",)),
            ("UAT Live Task: dashboard chart", ("React", "UI Design")),
            ("UAT Live Task: backup job", ("DevOps", "PostgreSQL")),
        ),
        background={"backend": 1, "fullstack": 1},
        manager_alpha=0.70,
        manager_noise=0.03,
        rating_spread=0.7,
        max_open=6,
        distractors=3,
        delayed_reviews=2,
    ),
}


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
    if (
        parsed_backend.scheme != "http"
        or parsed_backend.hostname not in ALLOWED_LOOPBACK_HOSTS
        or parsed_backend.username
        or parsed_backend.path
        or parsed_backend.query
        or parsed_backend.fragment
    ):
        fail("ADAPTIVE_UAT_BACKEND_URL must be exactly http://127.0.0.1:<port> or http://localhost:<port>.")

    db_url = os.environ.get("ADAPTIVE_UAT_DB_URL", "").strip()
    if not db_url:
        fail("ADAPTIVE_UAT_DB_URL is required.")
    parsed_db = urllib.parse.urlparse(db_url)
    db_name = parsed_db.path.lstrip("/")
    if parsed_db.scheme not in {"postgresql", "postgres"}:
        fail("ADAPTIVE_UAT_DB_URL scheme must be postgresql or postgres.")
    if parsed_db.query or parsed_db.fragment:
        fail("ADAPTIVE_UAT_DB_URL must not have a query or fragment: libpq would let ?host= replace the local host.")
    if parsed_db.hostname not in ALLOWED_LOOPBACK_HOSTS:
        fail(f"ADAPTIVE_UAT_DB_URL host must be loopback (127.0.0.1/localhost), got: {parsed_db.hostname}")
    if not re.fullmatch(r"taskpilot_uat\w*", db_name):
        fail(f"ADAPTIVE_UAT_DB_URL database name must be 'taskpilot_uat' plus letters, digits or _, got: '{db_name}'")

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


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def utc_iso(moment: datetime) -> str:
    return moment.strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def accept_first(candidates: list[dict]) -> int:
    return candidates[0]["candidateId"]


def visible_quality(candidate: dict) -> float:
    """The quality input of the ranking, rebuilt from what the API shows the manager."""
    if candidate["performanceStatus"] != "MEASURED":
        return 0.5
    weight = candidate["evidenceWeight"]
    return weight * candidate["observedQualityMean"] + (1 - weight) * 0.5


def prefer_skill(profile: Profile, rng: random.Random) -> Callable[[list[dict]], int]:
    """Generated PM1: weighs skill fit above workload, is not fully consistent, and never picks
    someone without any of the required skills. Uses only values the API shows to a manager."""

    def appeal(candidate: dict) -> float:
        open_tasks = candidate["storedWorkloadValue"]
        value = 0.88 * (
            profile.manager_alpha * candidate["presentationFitValue"]
            - (1 - profile.manager_alpha) * open_tasks / (open_tasks + 5)
        ) + 0.12 * visible_quality(candidate)
        if profile.manager_noise:
            value -= profile.manager_noise * math.log(rng.expovariate(1.0))
        return value

    def choose(candidates: list[dict]) -> int:
        able = [c for c in candidates if c["presentationFitValue"]] or candidates[:1]
        return max(able, key=appeal)["candidateId"]

    return choose


@dataclass
class Scope:
    project_id: int
    manager: dict
    reviewer: dict
    team: dict[str, dict]
    members: dict[int, dict]  # everybody the ranking can return, by user id


@dataclass
class Cycle:
    task_id: int
    version: int
    snapshot_id: str
    decision_id: str
    assignee: int
    accepted_first: bool
    candidates: list[dict]
    rating: int = 0


@dataclass
class Seeder:
    backend_url: str
    sql: LocalSqlRunner
    profile: Profile
    profile_name: str
    seed: int
    password: str
    users: dict[str, dict] = field(default_factory=dict)
    skill_ids: dict[str, int] = field(default_factory=dict)
    logged_in_at: float = 0.0

    def __post_init__(self) -> None:
        self.rng = random.Random(self.seed)
        prefix = "uat" if self.profile_name == "smoke" else f"uat{self.profile_name}"
        self.run_tag = f"{prefix}{self.rng.randint(1000, 9999)}"
        self.mean_rating: dict[int, float] = {}

    # -- accounts, projects and tasks ---------------------------------------------------------------------
    def call(self, method: str, path: str, body: dict | None = None, user: dict | None = None,
             headers: dict[str, str] | None = None) -> dict:
        _, res = api_call(self.backend_url, method, path, body, jwt=user["jwt"] if user else None,
                          extra_headers=headers)
        return res["data"]

    def login(self, user: dict) -> None:
        user["jwt"] = self.call("POST", "/api/v1/auth/login", {"email": user["email"], "password": self.password})["token"]

    def refresh_logins(self) -> None:
        if time.monotonic() - self.logged_in_at > LOGIN_REFRESH_SECONDS:
            for user in self.users.values():
                self.login(user)
            self.logged_in_at = time.monotonic()

    def add_user(self, key: str, mailbox: str, full_name: str, role: str = "USER") -> dict:
        email = f"{mailbox}.{self.run_tag}@uat.local"
        api_call(self.backend_url, "POST", "/api/v1/auth/register",
                 {"email": email, "password": self.password, "fullName": full_name}, expected_statuses=(200, 201, 409))
        user_id = self.sql.query_scalar(
            f"UPDATE users SET email_verified = true, account_state = 'ACTIVE', status = 'AVAILABLE', "
            f"role = {sql_quote(role)} WHERE email = {sql_quote(email)} RETURNING id;"
        )
        if not user_id:
            raise RuntimeError(f"UAT user {email} is not in the SQL database: the backend uses another database.")
        user = {"id": int(user_id), "email": email, "fullName": full_name}
        self.login(user)
        self.users[key] = user
        return user

    def add_team(self, project_number: int) -> dict[str, dict]:
        team = {}
        for person in self.profile.team:
            key = f"cand{person.key.capitalize()}{'' if project_number == 1 else project_number}"
            user = self.add_user(key, f"{person.key}{project_number}", person.names[project_number - 1])
            for skill, level in person.skills.items():
                self.set_skill(user["id"], skill, level)
            self.mean_rating[user["id"]] = person.rating
            team[person.key] = user
        return team

    def set_skill(self, user_id: int, name: str, level: int) -> None:
        if name not in self.skill_ids:
            found = self.sql.query_scalar(f"SELECT id FROM skills WHERE name = {sql_quote(name)};")
            self.skill_ids[name] = int(found or self.sql.query_scalar(
                f"INSERT INTO skills (name, description, is_active) "
                f"VALUES ({sql_quote(name)}, 'UAT fixture skill', true) RETURNING id;"
            ))
        self.sql.query_scalar(
            f"INSERT INTO user_skills (user_id, skill_id, level) VALUES ({user_id}, {self.skill_ids[name]}, {level}) "
            f"ON CONFLICT (user_id, skill_id) DO UPDATE SET level = EXCLUDED.level;"
        )

    def add_scope(self, label: str, manager: dict, reviewer: dict, team: dict[str, dict], *others: dict) -> Scope:
        project = self.call("POST", "/api/v1/projects", {
            "name": f"UAT GENERATED {label} ({self.run_tag})",
            "description": "Generated by tools/uat/adaptive/seed.py on a local UAT database. "
                           "No task, decision or review here comes from real work.",
            "timezoneId": "UTC",
        }, manager)
        for user, role in [(u, "MANAGER") for u in (reviewer, *others)] + [(u, "MEMBER") for u in team.values()]:
            self.sql.query_scalar(
                f"INSERT INTO project_members (project_id, user_id, role, joined_at) "
                f"VALUES ({int(project['id'])}, {user['id']}, {sql_quote(role)}, NOW()) "
                f"ON CONFLICT (project_id, user_id) DO UPDATE SET role = EXCLUDED.role;"
            )
        members = {u["id"]: u for u in (manager, reviewer, *others, *team.values())}
        return Scope(int(project["id"]), manager, reviewer, team, members)

    def create_task(self, scope: Scope, manager: dict, title: str, skills: tuple[str, ...],
                    assignee_id: int | None = None) -> dict:
        body = {
            "projectId": scope.project_id,
            "title": title,
            "description": "Generated UAT task",
            "difficultyLevel": 5,
            "requiredSkillIds": [self.skill_ids[name] for name in skills],
            "requestId": str(uuid.uuid4()),
            "dueDate": (utc_now() + timedelta(days=DUE_IN_DAYS)).date().isoformat(),
        }
        if assignee_id is not None:
            body["assigneeId"] = assignee_id
        return self.call("POST", "/api/v1/tasks", body, manager)

    def start_task(self, manager: dict, task_id: int, version: int) -> int:
        started = self.call("PATCH", f"/api/v1/tasks/{task_id}",
                            {"expectedTaskVersion": version, "requestId": str(uuid.uuid4()), "status": "IN_PROGRESS"},
                            manager)
        return int(started["version"])

    # -- one recommendation cycle ---------------------------------------------------------------------------
    def recommend(self, scope: Scope, manager: dict, title: str, skills: tuple[str, ...]) -> tuple[dict, dict]:
        task = self.create_task(scope, manager, title, skills)
        return task, self.call("POST", "/api/v1/ai/auto-assign", {
            "projectId": scope.project_id, "taskId": int(task["id"]), "requiredSkills": list(skills), "taskDifficulty": 5,
        }, manager)

    def open_cycle(self, scope: Scope, manager: dict, title: str, skills: tuple[str, ...],
                   choose: Callable[[list[dict]], int]) -> Cycle:
        """Creates a task, gets a ranking, records the manager's choice and starts the work."""
        self.refresh_logins()
        task, ranking = self.recommend(scope, manager, title, skills)
        chosen, first = choose(ranking["candidates"]), ranking["candidates"][0]["candidateId"]
        decision = self.call("POST", f"/api/v1/ai/recommendations/{ranking['snapshotId']}/decisions", {
            "decisionType": "ACCEPT" if chosen == first else "OVERRIDE",
            "selectedCandidateId": chosen,
            "taskId": int(task["id"]),
            "expectedTaskVersion": int(task["version"]),
        }, manager, {"Idempotency-Key": str(uuid.uuid4())})
        assigned = self.call("GET", f"/api/v1/tasks/{task['id']}", user=manager)["task"]
        version = self.start_task(manager, int(task["id"]), int(assigned["version"]))
        return Cycle(int(task["id"]), version, ranking["snapshotId"], decision["decisionId"], chosen,
                     chosen == first, ranking["candidates"])

    def finish_cycle(self, scope: Scope, cycle: Cycle) -> Cycle:
        cycle.rating = self.draw_rating(cycle.assignee)
        self.deliver(scope, cycle.task_id, cycle.version, cycle.assignee, cycle.rating)
        return cycle

    def draw_rating(self, user_id: int) -> int:
        rating = round(self.rng.gauss(self.mean_rating.get(user_id, 3), self.profile.rating_spread))
        return max(1, min(5, rating))

    def deliver(self, scope: Scope, task_id: int, version: int, assignee_id: int, rating: int) -> None:
        """Submits the work with evidence and has another manager accept it."""
        assignee = scope.members[assignee_id]
        reviewer = scope.reviewer if assignee is not scope.reviewer else scope.manager
        file_name = f"uat-t{task_id}-{uuid.uuid4().hex[:10]}.pdf"
        storage_key = f"projects/{scope.project_id}/files/{file_name}"
        proof_id = self.sql.query_scalar(
            "INSERT INTO project_files (project_id, uploader_id, file_name, original_name, file_size, "
            "content_type, storage_key, storage_bucket, created_at) "
            f"VALUES ({scope.project_id}, {assignee_id}, {sql_quote(file_name)}, {sql_quote(f'uat-t{task_id}-proof.pdf')}, "
            f"1024, 'application/pdf', {sql_quote(storage_key)}, 'documents', NOW()) RETURNING id;"
        )
        submitted = self.call("POST", f"/api/v1/tasks/{task_id}/workflow/submit", {
            "expectedTaskVersion": version,
            "requestId": str(uuid.uuid4()),
            "summary": "Generated UAT deliverable",
            "evidenceProjectFileIds": [int(proof_id)],
        }, assignee)
        self.call("POST", f"/api/v1/tasks/{task_id}/workflow/review", {
            "submissionId": int(submitted["submissionId"]),
            "expectedTaskVersion": int(submitted["taskVersion"]),
            "requestId": str(uuid.uuid4()),
            "decision": "ACCEPT",
            "qualityRating": rating,
            "feedback": "Generated UAT review",
            "evidenceSummary": "Generated UAT proof attachment",
        }, reviewer)

    # -- groups of samples ------------------------------------------------------------------------------------
    def partition(self, scope: Scope, label: str, count: int, choose: Callable[[list[dict]], int]) -> list[Cycle]:
        """Runs `count` cycles whose tasks overlap, then finishes all of them."""
        unfinished, done = deque(), []
        for number in range(1, count + 1):
            keep_open = self.rng.randint(0, self.profile.max_open)
            while len(unfinished) > keep_open:
                done.append(self.finish_cycle(scope, unfinished.popleft()))
            title, skills = self.rng.choice(self.profile.requests)
            unfinished.append(self.open_cycle(scope, scope.manager, f"{title} ({label} {number})", skills, choose))
        done.extend(self.finish_cycle(scope, cycle) for cycle in unfinished)
        return done

    def distractors(self, scope: Scope, other_manager: dict) -> None:
        """Records that must NOT become training samples: another manager's decision, a rejected
        recommendation, a manual assignment and a row flagged synthetic=true."""
        for number in range(1, self.profile.distractors + 1):
            _, skills = self.rng.choice(self.profile.requests)
            self.finish_cycle(scope, self.open_cycle(
                scope, other_manager, f"Distractor: other manager #{number}", skills, accept_first))

            task, ranking = self.recommend(scope, scope.manager, f"Distractor: rejected #{number}", skills)
            self.call("POST", f"/api/v1/ai/recommendations/{ranking['snapshotId']}/decisions", {
                "decisionType": "REJECT", "taskId": int(task["id"]), "expectedTaskVersion": int(task["version"]),
                "note": "Generated UAT rejection",
            }, scope.manager, {"Idempotency-Key": str(uuid.uuid4())})

            person = self.rng.choice(sorted(scope.team))
            assignee = scope.team[person]["id"]
            manual = self.create_task(scope, scope.manager, f"Distractor: manual assignment #{number}", skills, assignee)
            version = self.start_task(scope.manager, int(manual["id"]), int(manual["version"]))
            self.deliver(scope, int(manual["id"]), version, assignee, self.draw_rating(assignee))

            flagged = self.finish_cycle(scope, self.open_cycle(
                scope, scope.manager, f"Distractor: synthetic row #{number}", skills, accept_first))
            self.drain_journal()  # the outcome row must exist before it can be flagged
            for table, column, value in (
                ("recommendation_snapshots", "snapshot_id", flagged.snapshot_id),
                ("recommendation_decision_events", "decision_id", flagged.decision_id),
                ("adaptive_reviewed_outcomes", "decision_id", flagged.decision_id),
            ):
                self.sql.query_scalar(f"UPDATE {table} SET synthetic = true WHERE {column} = {sql_quote(value)};")

    # -- journal, dataset and proposal ------------------------------------------------------------------------
    def drain_journal(self) -> None:
        """Replays until nothing is pending. One replay can leave entries behind because failures back off."""
        deadline = time.monotonic() + JOURNAL_TIMEOUT_SECONDS
        while True:
            state = self.call("POST", f"{ADAPTIVE_API}/journal/replay", user=self.users["admin"])
            if state["failedCount"]:
                fail(f"{state['failedCount']} evaluation journal entries failed permanently. See the backend log.")
            if not state["pendingCount"]:
                return
            if time.monotonic() > deadline:
                fail(f"{state['pendingCount']} evaluation journal entries are still pending after "
                     f"{JOURNAL_TIMEOUT_SECONDS} s. See the backend log.")
            time.sleep(1)

    def dataset(self, scope: Scope, expected: list[Cycle]) -> dict:
        """What the server accepts and excludes, compared with the tasks this run seeded."""
        task_ids, page = [], 0
        while True:
            query = urllib.parse.urlencode({
                "projectId": scope.project_id, "managerId": scope.manager["id"], "mode": "BALANCED",
                "page": page, "limit": DATASET_PAGE_SIZE,
            })
            report = self.call("GET", f"{ADAPTIVE_API}/dataset-report?{query}", user=self.users["admin"])
            task_ids += [int(row["taskId"]) for row in report["sampleRows"]]
            page += 1
            if len(report["sampleRows"]) < DATASET_PAGE_SIZE:
                break
        return {
            "eligible": report["eligibleSamplesCount"],
            "excluded": report["exclusionBreakdown"],
            "readinessStatus": report["readinessStatus"],
            "canonicalDatasetSha256": report["canonicalDatasetSha256"],
            "matchesSeededTasks": sorted(task_ids) == sorted(c.task_id for c in expected),
        }

    def propose_and_evaluate(self, scope: Scope, cutoff_at: str, eval_as_of: str) -> dict:
        proposal = self.call("POST", f"{ADAPTIVE_API}/proposals", {
            "projectId": scope.project_id, "managerId": scope.manager["id"], "mode": "BALANCED",
            "cutoffAt": cutoff_at, "idempotencyKey": str(uuid.uuid4()),
        }, self.users["admin"])
        evaluated = self.call("POST", f"{ADAPTIVE_API}/proposals/{proposal['proposalId']}/evaluate", {
            "evaluationAsOf": eval_as_of, "expectedVersion": proposal["version"], "idempotencyKey": str(uuid.uuid4()),
        }, self.users["admin"])
        return {"proposalId": proposal["proposalId"], "evaluatedStatus": evaluated["status"]}

    def observed(self, cycles: list[Cycle]) -> dict:
        names = {user["id"]: user["fullName"] for user in self.users.values()}
        loads = [c["storedWorkloadValue"] for cycle in cycles for c in cycle.candidates]
        fits = [round(c["presentationFitValue"], 3) for cycle in cycles for c in cycle.candidates]
        return {
            "samples": len(cycles),
            "acceptedFirst": sum(c.accepted_first for c in cycles),
            "overridden": sum(not c.accepted_first for c in cycles),
            "openTasksPerCandidate": {"min": min(loads), "max": max(loads)},
            "distinctSkillFitValues": len(set(fits)),
            "ratings": {str(k): v for k, v in sorted(Counter(c.rating for c in cycles).items())},
            "samplesPerAssignee": {names[k]: v for k, v in Counter(c.assignee for c in cycles).most_common()},
        }

    # -- the whole run ----------------------------------------------------------------------------------------
    def run(self) -> dict:
        p = self.profile
        self.logged_in_at = time.monotonic()
        self.add_user("admin", "admin", "UAT System Admin", role="ADMIN")
        pm1 = self.add_user("pm1", "pm1", "PM Improvement Scope")
        reviewer1 = self.add_user("pm1Reviewer", "rev1", "Independent Reviewer 1")
        other = self.add_user("pmOther", "pmother", "Distractor PM")
        team1 = self.add_team(1)
        pm2 = self.add_user("pm2", "pm2", "PM No-Improvement Scope")
        reviewer2 = self.add_user("pm2Reviewer", "rev2", "Independent Reviewer 2")
        team2 = self.add_team(2)

        insufficient = self.add_scope("Insufficient", pm1, reviewer1, team1)
        improving = self.add_scope("Improvement", pm1, reviewer1, team1, other)
        unchanged = self.add_scope("No-Improvement", pm2, reviewer2, team2)
        best_skill = {person.key: max(person.skills, key=person.skills.get) for person in p.team}
        for scope in (improving, unchanged):
            for person, count in p.background.items():
                for number in range(1, count + 1):
                    task = self.create_task(scope, scope.manager, f"Ongoing work #{number} ({person})",
                                            (best_skill[person],), scope.team[person]["id"])
                    self.start_task(scope.manager, int(task["id"]), int(task["version"]))

        choose = prefer_skill(p, self.rng)
        too_few = self.partition(insufficient, "early", INSUFFICIENT_SAMPLES, choose)
        train1 = self.partition(improving, "train", p.train, choose)
        train2 = self.partition(unchanged, "train", p.train, accept_first)
        self.distractors(improving, other)
        delayed = [
            self.open_cycle(improving, pm1, f"{title} (reviewed after the cutoff {number})", skills, choose)
            for number, (title, skills) in enumerate(self.rng.sample(p.requests, p.delayed_reviews), 1)
        ]

        # Genuine UTC wall-clock boundary between TRAIN and VALIDATION (zero SQL timestamp mutation!)
        time.sleep(0.3)
        cutoff_at = utc_iso(utc_now())
        time.sleep(1.1)

        delayed = [self.finish_cycle(improving, cycle) for cycle in delayed]
        holdout1 = self.partition(improving, "holdout", p.validation, choose)
        holdout2 = self.partition(unchanged, "holdout", p.validation, accept_first)
        self.drain_journal()
        time.sleep(0.3)
        eval_as_of = utc_iso(utc_now())

        # Unassigned tasks for BEFORE/AFTER/ROLLBACK comparisons on an identical candidate state
        live = [int(self.create_task(improving, pm1, title, skills)["id"]) for title, skills in p.live_requests]
        # Only the no-improvement scope is evaluated here. The improvement scope stays untouched for the demo.
        unchanged_result = self.propose_and_evaluate(unchanged, cutoff_at, eval_as_of)

        size = f"{p.train} training + {p.validation} holdout"
        return {
            "profile": self.profile_name,
            "seed": self.seed,
            "runTag": self.run_tag,
            "dataOrigin": {
                "kind": "GENERATED_UAT",
                "generator": "tools/uat/adaptive/seed.py",
                "note": "A script produced every task, decision, rating and review through the real HTTP API. "
                        "The API stores synthetic=false for them because it cannot tell a script from a person; "
                        "this manifest and the project names record the origin.",
            },
            "seededAtUtc": utc_iso(utc_now()),
            "cutoffAt": cutoff_at,
            "evalAsOf": eval_as_of,
            "users": {k: {f: u[f] for f in ("id", "email", "fullName")} for k, u in self.users.items()},
            "scopes": {
                "insufficient": {
                    "projectId": insufficient.project_id, "managerId": pm1["id"], "mode": "BALANCED",
                    "sampleCount": len(too_few),
                    "dataset": self.dataset(insufficient, too_few),
                },
                "improvement": {
                    "projectId": improving.project_id, "managerId": pm1["id"], "mode": "BALANCED",
                    "trainCount": len(train1),
                    "validationCount": len(holdout1),
                    "delayedReviewCount": len(delayed),
                    "compareTaskId": live[0],
                    "liveTaskIds": live,
                    "reopenValidationTaskId": holdout1[0].task_id,
                    "firstTrainSnapshotId": train1[0].snapshot_id,
                    "dataset": self.dataset(improving, train1 + delayed + holdout1),
                    "observed": self.observed(train1 + holdout1),
                },
                "noImprovement": {
                    "projectId": unchanged.project_id, "managerId": pm2["id"], "mode": "BALANCED",
                    "trainCount": len(train2),
                    "validationCount": len(holdout2),
                    **unchanged_result,
                    "dataset": self.dataset(unchanged, train2 + holdout2),
                    "observed": self.observed(train2 + holdout2),
                },
            },
            "generationModel": {
                "improvementManager":
                    f"Picks the highest 0.88*(a*fit - (1-a)*open/(open+5)) + 0.12*quality + Gumbel noise with "
                    f"a={p.manager_alpha} and noise scale {p.manager_noise}, among people who have at least one "
                    f"required skill.",
                "noImprovementManager": "Always accepts the first recommendation.",
                "ratings": f"Normal around a fixed mean per person, spread {p.rating_spread}, rounded to 1-5.",
                "overlappingTasks": p.max_open,
            },
            "limitations": [
                "Seeded on an isolated local PostgreSQL 17 container via real HTTP endpoints to verify end-to-end mechanics.",
                f"Metrics measure agreement with a generated manager on {size} samples per scope, "
                "not proven real-world delivery productivity.",
                "The generated manager's rule has the same form as the trained model, which is the favourable case for learning.",
                "All samples were created within minutes: the cutoff is a real time boundary, not weeks of history.",
            ],
        }


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Seed local isolated P9 Adaptive Batch Learning UAT environment")
    parser.add_argument("--manifest-out", required=True, help="Output path for non-secret UAT fixture manifest JSON")
    parser.add_argument("--profile", choices=sorted(PROFILES), default="smoke")
    parser.add_argument("--train", type=int, help="Training samples per learnable scope (default: from the profile)")
    parser.add_argument("--validation", type=int, help="Holdout samples per learnable scope (default: from the profile)")
    parser.add_argument("--seed", type=int, default=SEED, help="Random seed (default: %(default)s)")
    args = parser.parse_args()
    for name, (low, high) in (("train", TRAIN_RANGE), ("validation", VALIDATION_RANGE)):
        if getattr(args, name) is None:
            setattr(args, name, getattr(PROFILES[args.profile], name))
        if not low <= getattr(args, name) <= high:
            fail(f"--{name} must be between {low} and {high}.")
    return args


def main() -> None:
    args = parse_args()
    backend_url, db_url, db_user, db_name, local_password = validate_guards()
    profile = replace(PROFILES[args.profile], train=args.train, validation=args.validation)
    seeder = Seeder(backend_url, LocalSqlRunner(db_url, db_user, db_name), profile, args.profile, args.seed, local_password)
    print(f"[adaptive-uat-seed] Seeding isolated local backend={backend_url} db={db_name} "
          f"(profile={args.profile}, {args.train}+{args.validation} samples, seed={args.seed}, tag={seeder.run_tag})...")
    manifest = seeder.run()

    out_path = Path(args.manifest_out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"[adaptive-uat-seed] Wrote non-secret manifest to {out_path}")
    broken = [name for name, scope in manifest["scopes"].items() if not scope["dataset"]["matchesSeededTasks"]]
    if broken:
        print(f"[adaptive-uat-seed] FAILED: the server's dataset does not match the seeded tasks in: {', '.join(broken)}",
              file=sys.stderr)
        sys.exit(1)
    print("[adaptive-uat-seed] DONE.")


if __name__ == "__main__":
    main()
