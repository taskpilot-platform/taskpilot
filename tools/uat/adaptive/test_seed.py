"""Offline tests for the adaptive UAT seeder.

FakeTaskPilot answers the endpoints the seeder calls, enforces the same workflow rules
(task versions, ACCEPT must be rank 1, reviewer is not the assignee, a journal backlog)
and ranks with the formula of ProjectCandidateScorer. A whole seed run is therefore
checked in memory, for many random seeds, without a server or a database.
"""
import contextlib
import io
import json
import os
import re
import sys
import tempfile
import unittest
import urllib.parse
from collections import Counter
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import seed  # noqa: E402

BASELINE = (0.23, 0.65, 0.12)
BASELINE_ALPHA = 0.23 / 0.88
GOOD_ENV = {
    "ADAPTIVE_UAT_PROFILE": "adaptive-uat",
    "ADAPTIVE_UAT_BACKEND_URL": "http://127.0.0.1:18093",
    "ADAPTIVE_UAT_DB_URL": "postgresql://uat:uat@127.0.0.1:55443/taskpilot_uat_demo",
}


def score(candidate, weights):
    load = candidate["load"] / (candidate["load"] + 5)
    return weights[0] * candidate["fit"] - weights[1] * load + weights[2] * candidate["performance"]


def ranked_ids(candidates, weights):
    return [c["id"] for c in sorted(candidates, key=lambda c: (-score(c, weights), c["id"]))]


def metrics(samples, weights):
    ranks = [ranked_ids(s["candidates"], weights).index(s["selected"]) + 1 for s in samples]
    return sum(r == 1 for r in ranks), sum(1 / r for r in ranks) / len(ranks)


def learn(train):
    """Port of AdaptiveGridSearch: Top-1, then MRR, then nearest to baseline, then smallest alpha."""
    grid = [(BASELINE_ALPHA, BASELINE)] + [
        (k / 20, (0.88 * k / 20, 0.88 * (1 - k / 20), 0.12)) for k in range(21)
    ]
    best = None
    for alpha, weights in grid:
        top1, mrr = metrics(train, weights)
        distance = abs(weights[0] - BASELINE[0]) + abs(weights[1] - BASELINE[1])
        key = (top1, round(mrr, 12), -round(distance, 12), -alpha)
        if best is None or key > best[0]:
            best = (key, alpha, weights)
    return best[1], best[2]


def holdout_status(validation, weights):
    """Port of AdaptiveEvaluationService's gate."""
    if len(validation) < 5:
        return "WAITING_VALIDATION"
    base_top1, base_mrr = metrics(validation, BASELINE)
    top1, mrr = metrics(validation, weights)
    improved = weights != BASELINE and top1 - base_top1 >= 1 and mrr >= base_mrr - 1e-12
    return "REVIEWABLE" if improved else "NO_IMPROVEMENT"


class FakeTaskPilot:
    REPLAY_BATCH = 40
    TOKEN_SECONDS = 3600

    def __init__(self, start=datetime(2026, 12, 29, 6, 0, tzinfo=timezone.utc), call_seconds=0.01):
        self.clock, self.call_seconds = start, call_seconds
        self.tokens = {}
        self.users, self.skills, self.user_skills = {}, {}, {}
        self.projects, self.tasks, self.snapshots, self.decisions = {}, {}, {}, {}
        self.files, self.outcomes, self.journal, self.proposals = {}, [], [], {}
        self.failed_journal = 0
        self.lost_outcomes = 0
        self.stuck_journal = False
        self.sql_log = []
        self.synthetic = set()
        self.sequence = 0

    # -- infrastructure the seeder touches directly -------------------------------------
    def tick(self, seconds=0.01):
        self.clock += timedelta(seconds=seconds)
        return self.clock

    def next_id(self):
        self.sequence += 1
        return self.sequence

    def now(self):
        return self.tick()

    def query_scalar(self, sql):
        self.sql_log.append(sql)
        found = re.search(r"role = '(\w+)' WHERE email = '([^']+)'", sql)
        if found:
            user = next(u for u in self.users.values() if u["email"] == found[2])
            user["role"] = found[1]
            return str(user["id"])
        found = re.search(r"SELECT id FROM skills WHERE name = '([^']+)'", sql)
        if found:
            return str(self.skills.get(found[1], ""))
        found = re.search(r"INSERT INTO skills .* VALUES \('([^']+)'", sql)
        if found:
            self.skills[found[1]] = self.next_id()
            return str(self.skills[found[1]])
        found = re.search(r"INSERT INTO user_skills .* VALUES \((\d+), (\d+), (\d+)\)", sql)
        if found:
            name = next(n for n, i in self.skills.items() if i == int(found[2]))
            self.user_skills.setdefault(int(found[1]), {})[name.lower()] = int(found[3])
            return ""
        found = re.search(r"INSERT INTO project_members .* VALUES \((\d+), (\d+), '(\w+)'", sql)
        if found:
            self.projects[int(found[1])]["members"][int(found[2])] = found[3]
            return ""
        found = re.search(r"INSERT INTO project_files .* VALUES \((\d+), (\d+),", sql)
        if found:
            self.files[self.next_id()] = (int(found[1]), int(found[2]))
            return str(self.sequence)
        found = re.search(r"UPDATE (\w+) SET synthetic = true WHERE (\w+)_id = '([^']+)'", sql)
        if found:
            # A journal entry that was not replayed yet has no outcome row to flag.
            self.synthetic.add((found[1], found[3]))
            for row in self.outcomes:
                if found[1] == "adaptive_reviewed_outcomes" and row["decision"] == found[3]:
                    row["synthetic"] = True
            return ""
        raise AssertionError(f"unexpected SQL: {sql}")

    # -- HTTP API -----------------------------------------------------------------------
    def call(self, _url, method, path, body=None, jwt=None, extra_headers=None, expected_statuses=(200, 201)):
        self.tick(self.call_seconds)
        actor = None
        if jwt:
            uid, issued = self.tokens[jwt]
            if (self.clock - issued).total_seconds() > self.TOKEN_SECONDS:
                raise RuntimeError(f"HTTP {method} {path} returned 401: token expired")
            actor = self.users[uid]
        parsed = urllib.parse.urlparse(path)
        query = {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}
        parts = parsed.path.removeprefix("/api/v1/").split("/")
        status, data = self.route(method, parts, body or {}, query, actor)
        if status not in expected_statuses:
            raise RuntimeError(f"HTTP {method} {path} returned {status}: {data}")
        return status, {"data": data}

    def route(self, method, parts, body, query, actor):
        if parts == ["auth", "register"]:
            if any(u["email"] == body["email"] for u in self.users.values()):
                return 409, {}
            uid = self.next_id()
            self.users[uid] = {"id": uid, "email": body["email"], "name": body["fullName"], "role": "USER"}
            return 201, {}
        if parts == ["auth", "login"]:
            uid = next(u["id"] for u in self.users.values() if u["email"] == body["email"])
            token = f"jwt-{uid}-{self.next_id()}"
            self.tokens[token] = (uid, self.clock)
            return 200, {"token": token}
        if parts == ["projects"]:
            pid = self.next_id()
            self.projects[pid] = {"id": pid, "name": body["name"], "description": body.get("description"),
                                  "members": {actor["id"]: "MANAGER"}}
            return 201, {"id": pid}
        if parts[0] == "tasks":
            return self.task_route(method, parts, body, actor)
        if parts == ["ai", "auto-assign"]:
            return self.recommend(body, actor)
        if parts[:2] == ["ai", "recommendations"]:
            return self.decide(parts[2], body, actor)
        if parts[:3] == ["admin", "ai", "adaptive"] and actor["role"] == "ADMIN":
            return self.admin_route(parts[3:], body, query)
        return 404, {}

    def task_route(self, method, parts, body, actor):
        if len(parts) == 1:
            unknown = set(body) - {"projectId", "title", "description", "difficultyLevel", "requestId",
                                   "dueDate", "assigneeId", "requiredSkillIds", "priority"}
            if unknown:
                # The real API drops unknown properties silently, so the task would have no skills.
                raise AssertionError(f"POST /tasks has no field {sorted(unknown)}")
            tid = self.next_id()
            names = {i: n for n, i in self.skills.items()}
            self.tasks[tid] = {"id": tid, "version": 0, "status": "TODO", "project": body["projectId"],
                               "title": body["title"], "assignee": body.get("assigneeId"), "due": body["dueDate"],
                               "skills": sorted(names[i].lower() for i in body.get("requiredSkillIds", []))}
            return 201, {"id": tid, "version": 0}
        task = self.tasks[int(parts[1])]
        manager = self.projects[task["project"]]["members"].get(actor["id"]) == "MANAGER"
        if method == "GET":
            return 200, {"task": {"id": task["id"], "version": task["version"]}}
        if body["expectedTaskVersion"] != task["version"]:
            return 409, {"message": "stale task version"}
        if method == "PATCH" and task["status"] == "TODO" and body["status"] == "IN_PROGRESS" and manager:
            task.update(status="IN_PROGRESS", version=task["version"] + 1)
            return 200, {"id": task["id"], "version": task["version"]}
        if parts[-1] == "submit" and task["status"] == "IN_PROGRESS" and actor["id"] == task["assignee"]:
            proofs = [self.files[i] for i in body["evidenceProjectFileIds"]]
            if proofs != [(task["project"], actor["id"])]:
                return 400, {"message": "evidence file must belong to the assignee"}
            task.update(status="REVIEW", version=task["version"] + 1, submission=self.next_id())
            return 200, {"submissionId": task["submission"], "taskVersion": task["version"]}
        if parts[-1] == "review" and task["status"] == "REVIEW" and manager and actor["id"] != task["assignee"]:
            if body["submissionId"] != task["submission"] or body["qualityRating"] not in range(1, 6):
                return 400, {}
            task.update(status="DONE", version=task["version"] + 1)
            evaluation = self.next_id()
            self.journal.append({"evaluation": evaluation, "task": task["id"], "project": task["project"],
                                 "assignee": task["assignee"], "rating": body["qualityRating"], "at": self.clock,
                                 "decision": task.get("decision"), "synthetic": False})
            return 200, {"evaluationId": evaluation}
        return 403, {"message": f"{method} {parts} not allowed in {task['status']}"}

    def features(self, project_id, skills):
        rows = []
        loads = Counter(t["assignee"] for t in self.tasks.values()
                        if t["project"] == project_id and t["status"] != "DONE")
        reviews = [r for r in self.outcomes + self.journal if r["project"] == project_id]
        for uid in sorted(self.projects[project_id]["members"]):
            levels = self.user_skills.get(uid, {})
            matched = [levels[s] for s in skills if s in levels]
            fit = len(matched) / len(skills) * 0.6 + sum(matched) / (len(matched) * 5) * 0.4 if matched else 0.0
            load = loads[uid]
            ratings = [r["rating"] for r in reviews if r["assignee"] == uid][-20:]
            quality = sum((r - 1) / 4 for r in ratings)
            rows.append({"id": uid, "fit": fit, "load": load, "reviews": len(ratings),
                         "quality": quality / len(ratings) if ratings else None,
                         "performance": (quality + 2.5) / (len(ratings) + 5)})
        return rows

    def recommend(self, body, actor):
        project = self.projects[body["projectId"]]
        if project["members"].get(actor["id"]) != "MANAGER":
            return 403, {}
        task = self.tasks[body["taskId"]]
        skills = sorted(s.lower() for s in body["requiredSkills"])
        if task["skills"] != skills:
            raise AssertionError(f"task {task['title']} stores skills {task['skills']} but was ranked for {skills}")
        rows = self.features(body["projectId"], skills)
        order = ranked_ids(rows, BASELINE)
        sid = f"snap-{self.next_id()}"
        self.snapshots[sid] = {"project": body["projectId"], "task": task["id"], "manager": actor["id"],
                               "candidates": rows, "order": order, "version": task["version"]}
        by_id = {r["id"]: r for r in rows}
        view = [{"candidateId": uid, "displayName": self.users[uid]["name"], "rank": i + 1,
                 "presentationFitValue": by_id[uid]["fit"], "storedWorkloadValue": by_id[uid]["load"],
                 "performanceStatus": "MEASURED" if by_id[uid]["reviews"] else "DEFAULT",
                 "observedQualityMean": by_id[uid]["quality"],
                 "evidenceWeight": by_id[uid]["reviews"] / (by_id[uid]["reviews"] + 5)}
                for i, uid in enumerate(order)]
        return 200, {"snapshotId": sid, "candidates": view, "weightVersion": "baseline-v1"}

    def decide(self, snapshot_id, body, actor):
        snap, task = self.snapshots[snapshot_id], self.tasks[body["taskId"]]
        if snap["manager"] != actor["id"] or snap["task"] != task["id"] or "decision" in snap:
            return 409, {}
        if body["expectedTaskVersion"] != task["version"]:
            return 409, {}
        kind, chosen = body["decisionType"], body.get("selectedCandidateId")
        if (kind == "ACCEPT") != (chosen == snap["order"][0]) and kind != "REJECT":
            return 400, {"message": "ACCEPT must select rank 1 and OVERRIDE another candidate"}
        did = f"dec-{self.next_id()}"
        snap["decision"] = did
        self.decisions[did] = {"id": did, "snapshot": snapshot_id, "kind": kind, "selected": chosen,
                               "manager": actor["id"], "project": snap["project"], "at": self.clock}
        if kind != "REJECT":
            if chosen not in snap["order"]:
                return 400, {}
            task.update(assignee=chosen, version=task["version"] + 1, decision=did)
        return 200, {"decisionId": did}

    def admin_route(self, parts, body, query):
        if parts == ["journal", "replay"]:
            if self.stuck_journal:
                return 200, {"replayedCount": 0, "pendingCount": len(self.journal), "failedCount": 0}
            due, self.journal = self.journal[:self.REPLAY_BATCH], self.journal[self.REPLAY_BATCH:]
            self.outcomes += due[:len(due) - self.lost_outcomes] if self.lost_outcomes else due
            return 200, {"replayedCount": len(due), "pendingCount": len(self.journal),
                         "failedCount": self.failed_journal}
        if parts == ["dataset-report"]:
            limit = int(query.get("limit", 200))
            if not 1 <= limit <= 500:
                return 400, {}
            return 200, self.dataset_report(int(query["projectId"]), int(query["managerId"]),
                                            int(query.get("page", 0)), limit)
        if parts == ["proposals"]:
            train, _ = self.partitions(body["projectId"], body["managerId"], body["cutoffAt"], None)
            alpha, weights = learn(train)
            pid = f"prop-{self.next_id()}"
            self.proposals[pid] = dict(body, weights=weights, alpha=alpha, train=train)
            return 200, {"proposalId": pid, "version": 0, "status": "WAITING_VALIDATION",
                         "trainSampleCount": len(train)}
        if len(parts) == 3 and parts[2] == "evaluate":
            prop = self.proposals[parts[1]]
            _, validation = self.partitions(prop["projectId"], prop["managerId"], prop["cutoffAt"],
                                            body["evaluationAsOf"])
            return 200, {"status": holdout_status(validation, prop["weights"]), "version": 1,
                         "trainSampleCount": len(prop["train"]), "validationSampleCount": len(validation)}
        return 404, {}

    def is_synthetic(self, row):
        snapshot = self.decisions[row["decision"]]["snapshot"]
        return (row["synthetic"] or ("recommendation_decision_events", row["decision"]) in self.synthetic
                or ("recommendation_snapshots", snapshot) in self.synthetic)

    def eligible(self, project_id, manager_id):
        return [r for r in self.outcomes if r["project"] == project_id and r["decision"] and not self.is_synthetic(r)
                and self.decisions[r["decision"]]["manager"] == manager_id]

    def dataset_report(self, project_id, manager_id, page, limit):
        rows = sorted(self.eligible(project_id, manager_id), key=lambda r: r["task"])
        excluded = {}
        for r in self.outcomes:
            if r["project"] != project_id:
                continue
            if not r["decision"]:
                excluded["MANUAL_ASSIGNMENT_NO_DECISION"] = excluded.get("MANUAL_ASSIGNMENT_NO_DECISION", 0) + 1
            elif self.is_synthetic(r) and self.decisions[r["decision"]]["manager"] == manager_id:
                excluded["SYNTHETIC_EXCLUDED"] = excluded.get("SYNTHETIC_EXCLUDED", 0) + 1
        rejected = sum(d["kind"] == "REJECT" and d["project"] == project_id and d["manager"] == manager_id
                       for d in self.decisions.values())
        if rejected:
            excluded["NO_COMPARABLE_CHOICE"] = rejected
        return {"eligibleSamplesCount": len(rows), "exclusionBreakdown": excluded, "pendingJournalCount": 0,
                "failedJournalCount": 0, "readinessStatus": "READY_FOR_PROPOSAL" if len(rows) >= 20 else
                "INSUFFICIENT_DATA", "canonicalDatasetSha256": "a" * 64, "totalOutcomesEvaluated": len(rows),
                "sampleRows": [{"taskId": r["task"]} for r in rows[page * limit:(page + 1) * limit]]}

    def partitions(self, project_id, manager_id, cutoff_iso, as_of_iso):
        cutoff = datetime.fromisoformat(cutoff_iso.replace("Z", "+00:00"))
        as_of = datetime.fromisoformat(as_of_iso.replace("Z", "+00:00")) if as_of_iso else None
        train, validation = [], []
        for r in sorted(self.eligible(project_id, manager_id), key=lambda r: self.decisions[r["decision"]]["at"]):
            decision = self.decisions[r["decision"]]
            sample = {"candidates": self.snapshots[decision["snapshot"]]["candidates"],
                      "selected": decision["selected"], "task": r["task"]}
            if decision["at"] <= cutoff:
                if r["at"] <= cutoff:
                    train.append(sample)
            elif as_of and r["at"] <= as_of:
                validation.append(sample)
        return train, validation[:20]


def run_seed(server, *args):
    """Runs the seeder's real main() against the fake server and returns its manifest."""
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / "manifest.json"
        patches = [
            mock.patch.dict(os.environ, GOOD_ENV, clear=True),
            mock.patch.object(seed, "api_call", server.call),
            mock.patch.object(seed, "LocalSqlRunner", lambda *_: server),
            mock.patch.object(seed, "utc_now", server.now),
            mock.patch.object(seed.time, "sleep", server.tick),
            mock.patch.object(seed.time, "monotonic", lambda: server.clock.timestamp()),
            mock.patch.object(sys, "argv", ["seed.py", "--manifest-out", str(out), *args]),
            contextlib.redirect_stdout(io.StringIO()),
            contextlib.redirect_stderr(io.StringIO()),
        ]
        with contextlib.ExitStack() as stack:
            for patch in patches:
                stack.enter_context(patch)
            try:
                seed.main()
            except SystemExit as exc:
                exc.manifest = json.loads(out.read_text(encoding="utf-8")) if out.exists() else None
                raise
        return json.loads(out.read_text(encoding="utf-8"))


def improvement_scope(server, manifest):
    scope = manifest["scopes"]["improvement"]
    return server.partitions(scope["projectId"], scope["managerId"], manifest["cutoffAt"], manifest["evalAsOf"])


class SmokeProfileTest(unittest.TestCase):
    def test_default_profile_keeps_20_training_and_5_holdout_samples(self):
        server = FakeTaskPilot()
        manifest = run_seed(server)
        train, validation = improvement_scope(server, manifest)
        self.assertEqual((len(train), len(validation)), (20, 5))
        self.assertEqual(manifest["scopes"]["improvement"]["trainCount"], 20)
        self.assertEqual(manifest["scopes"]["improvement"]["validationCount"], 5)
        self.assertEqual(manifest["scopes"]["insufficient"]["sampleCount"], 4)

    def test_default_profile_still_gives_one_improving_and_one_unchanged_scope(self):
        server = FakeTaskPilot()
        manifest = run_seed(server)
        train, validation = improvement_scope(server, manifest)
        alpha, weights = learn(train)
        self.assertEqual(alpha, 0.65)  # what the real server chose for this profile on 2026-12-16
        self.assertEqual(holdout_status(validation, weights), "REVIEWABLE")
        self.assertEqual(manifest["scopes"]["noImprovement"]["evaluatedStatus"], "NO_IMPROVEMENT")


class LargeProfileTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = FakeTaskPilot()
        cls.manifest = run_seed(cls.server, "--profile", "large")
        cls.scope = cls.manifest["scopes"]["improvement"]
        cls.train, cls.validation = improvement_scope(cls.server, cls.manifest)

    def test_both_learnable_scopes_get_100_training_and_20_holdout_samples(self):
        self.assertEqual((len(self.train), len(self.validation)), (100, 20))
        other = self.manifest["scopes"]["noImprovement"]
        train, validation = self.server.partitions(
            other["projectId"], other["managerId"], self.manifest["cutoffAt"], self.manifest["evalAsOf"])
        self.assertEqual((len(train), len(validation)), (100, 20))

    def test_a_task_appears_once_and_on_one_side_of_the_cutoff(self):
        tasks = [s["task"] for s in self.train + self.validation]
        self.assertEqual(len(tasks), len(set(tasks)))

    def test_reviews_that_cross_the_cutoff_are_not_training_data(self):
        cutoff = datetime.fromisoformat(self.manifest["cutoffAt"].replace("Z", "+00:00"))
        late = [r["task"] for r in self.server.eligible(self.scope["projectId"], self.scope["managerId"])
                if self.server.decisions[r["decision"]]["at"] <= cutoff < r["at"]]
        self.assertEqual(len(late), self.scope["delayedReviewCount"])
        self.assertGreater(len(late), 0)
        self.assertFalse(set(late) & {s["task"] for s in self.train + self.validation})

    def test_skills_workload_ratings_and_choices_vary(self):
        rows = [c for s in self.train for c in s["candidates"]]
        self.assertGreaterEqual(len({t["skills"] and tuple(t["skills"]) for t in self.server.tasks.values()}), 8)
        self.assertGreaterEqual(len({c["load"] for c in rows}), 4)
        self.assertGreaterEqual(len({round(c["fit"], 3) for c in rows}), 10)
        self.assertGreaterEqual(len({r["rating"] for r in self.server.outcomes}), 3)
        accepted = sum(ranked_ids(s["candidates"], BASELINE)[0] == s["selected"] for s in self.train)
        self.assertTrue(20 <= accepted <= 80, accepted)
        self.assertGreaterEqual(len({s["selected"] for s in self.train}), 5)

    def test_manifest_repeats_the_counts_reported_by_the_server(self):
        for name in ("insufficient", "improvement", "noImprovement"):
            scope = self.manifest["scopes"][name]
            report = self.server.dataset_report(scope["projectId"], scope["managerId"], 0, 500)
            self.assertEqual(scope["dataset"]["eligible"], report["eligibleSamplesCount"], name)
            self.assertEqual(scope["dataset"]["excluded"], report["exclusionBreakdown"], name)
        excluded = self.scope["dataset"]["excluded"]
        self.assertEqual(set(excluded), {"SYNTHETIC_EXCLUDED", "MANUAL_ASSIGNMENT_NO_DECISION", "NO_COMPARABLE_CHOICE"})

    def test_scope_whose_manager_follows_the_baseline_has_nothing_to_learn(self):
        self.assertEqual(self.manifest["scopes"]["noImprovement"]["evaluatedStatus"], "NO_IMPROVEMENT")
        self.assertLess(self.manifest["scopes"]["insufficient"]["dataset"]["eligible"], 20)

    def test_data_is_labelled_as_generated_without_clearing_synthetic_flags(self):
        self.assertEqual(self.manifest["dataOrigin"]["kind"], "GENERATED_UAT")
        for project in self.server.projects.values():
            self.assertIn("GENERATED", project["name"])
            self.assertIn("seed.py", project["description"])
        self.assertFalse([q for q in self.server.sql_log if re.search(r"synthetic\s*=\s*false", q, re.I)])
        self.assertFalse([q for q in self.server.sql_log if re.search(r"UPDATE \w+ SET \w+_at\b", q, re.I)])

    def test_manifest_holds_no_credentials(self):
        text = json.dumps(self.manifest)
        self.assertNotIn("jwt", text.lower())
        self.assertNotIn("password", text.lower())

    def test_both_profiles_fit_in_one_database(self):
        server = FakeTaskPilot()
        small, large = run_seed(server), run_seed(server, "--profile", "large")
        self.assertFalse({u["email"] for u in small["users"].values()} & {u["email"] for u in large["users"].values()})

    def test_learnable_signal_does_not_depend_on_a_lucky_seed(self):
        improved = flipped = 0
        seeds = range(1, 13)
        for number in seeds:
            server = FakeTaskPilot()
            manifest = run_seed(server, "--profile", "large", "--seed", str(number))
            train, validation = improvement_scope(server, manifest)
            _, weights = learn(train)
            improved += holdout_status(validation, weights) == "REVIEWABLE"
            live = server.tasks[manifest["scopes"]["improvement"]["compareTaskId"]]
            pool = server.features(live["project"], live["skills"])
            flipped += ranked_ids(pool, BASELINE)[0] != ranked_ids(pool, weights)[0]
            # A noisy manager must not be perfectly predictable, otherwise the data is only repeated records.
            self.assertLess(metrics(train, weights)[0], len(train))
        self.assertGreaterEqual(improved, 11)
        self.assertEqual(flipped, len(seeds))


class OptionsTest(unittest.TestCase):
    def test_sample_counts_can_be_changed_and_reach_the_manifest(self):
        server = FakeTaskPilot()
        manifest = run_seed(server, "--profile", "large", "--train", "35", "--validation", "7")
        train, validation = improvement_scope(server, manifest)
        self.assertEqual((len(train), len(validation)), (35, 7))
        self.assertEqual((manifest["scopes"]["improvement"]["trainCount"],
                          manifest["scopes"]["improvement"]["validationCount"]), (35, 7))
        self.assertIn("35 training + 7 holdout", " ".join(manifest["limitations"]))

    def test_counts_the_server_cannot_use_are_refused(self):
        for args in (["--train", "19"], ["--train", "401"], ["--validation", "4"], ["--validation", "21"]):
            with self.assertRaises(SystemExit) as stopped:
                run_seed(FakeTaskPilot(), *args)
            self.assertEqual(stopped.exception.code, 2, args)

    def test_due_dates_are_always_ahead_of_the_run(self):
        server = FakeTaskPilot(start=datetime(2027, 3, 1, 23, 50, tzinfo=timezone.utc))
        run_seed(server)
        self.assertTrue(all(t["due"] > "2027-03-02" for t in server.tasks.values()))

    def test_logins_are_renewed_before_tokens_expire_on_a_slow_machine(self):
        server = FakeTaskPilot(call_seconds=4)
        run_seed(server, "--profile", "large")
        self.assertGreater(server.clock - datetime(2026, 12, 29, 6, 0, tzinfo=timezone.utc), timedelta(hours=1))


class JournalTest(unittest.TestCase):
    def test_backlog_larger_than_one_replay_is_drained(self):
        server = FakeTaskPilot()
        run_seed(server, "--profile", "large")
        self.assertEqual(server.journal, [])

    def test_failed_entries_stop_the_seed(self):
        server = FakeTaskPilot()
        server.failed_journal = 1
        with self.assertRaises(SystemExit) as stopped:
            run_seed(server)
        self.assertNotEqual(stopped.exception.code, 0)

    def test_backlog_that_never_drains_stops_the_seed(self):
        server = FakeTaskPilot()
        server.stuck_journal = True
        with self.assertRaises(SystemExit) as stopped:
            run_seed(server)
        self.assertNotEqual(stopped.exception.code, 0)

    def test_missing_samples_are_reported_as_a_failed_seed(self):
        server = FakeTaskPilot()
        server.lost_outcomes = 1
        with self.assertRaises(SystemExit) as stopped:
            run_seed(server)
        self.assertEqual(stopped.exception.code, 1)
        scopes = stopped.exception.manifest["scopes"].values()
        self.assertFalse(all(scope["dataset"]["matchesSeededTasks"] for scope in scopes))


class GuardTest(unittest.TestCase):
    def blocked(self, **env):
        with mock.patch.dict(os.environ, {**GOOD_ENV, **env}, clear=True), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as stopped:
                seed.validate_guards()
        self.assertEqual(stopped.exception.code, 2, env)

    def test_only_an_explicit_local_uat_target_is_accepted(self):
        with mock.patch.dict(os.environ, GOOD_ENV, clear=True):
            self.assertEqual(seed.validate_guards()[0], "http://127.0.0.1:18093")
        self.blocked(ADAPTIVE_UAT_PROFILE="")
        self.blocked(ADAPTIVE_UAT_BACKEND_URL="https://taskpilot.example.com")
        self.blocked(ADAPTIVE_UAT_DB_URL="postgresql://u:p@db.example.com:5432/taskpilot_uat")
        self.blocked(ADAPTIVE_UAT_DB_URL="postgresql://u:p@127.0.0.1:5432/taskpilot")

    def test_urls_that_look_local_but_reach_another_target_are_blocked(self):
        local = "postgresql://u:p@127.0.0.1:5432/"
        self.blocked(ADAPTIVE_UAT_DB_URL=local + "taskpilot_uat?host=prod.example.com")
        self.blocked(ADAPTIVE_UAT_DB_URL=local + "taskpilot_uat?dbname=postgres")
        self.blocked(ADAPTIVE_UAT_DB_URL=local + "taskpilot_uat#x")
        self.blocked(ADAPTIVE_UAT_DB_URL=local + "taskpilot_uat%3Fhost=prod.example.com")
        self.blocked(ADAPTIVE_UAT_DB_URL="mysql://u:p@127.0.0.1:5432/taskpilot_uat")
        self.blocked(ADAPTIVE_UAT_BACKEND_URL="http://user:pass@127.0.0.1:18093")
        self.blocked(ADAPTIVE_UAT_BACKEND_URL="http://127.0.0.1:18093/other?x=1")


if __name__ == "__main__":
    unittest.main()
