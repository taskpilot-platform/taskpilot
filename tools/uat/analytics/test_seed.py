import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import seed  # noqa: E402


class AnalyticsSeedTest(unittest.TestCase):
    def test_demo_task_specs_have_monotonic_versions_and_consistent_final_state(self):
        seen_keys = set()
        active_today_scope = 0
        active_today_accepted = 0
        active_today_legacy = 0
        active_today_self = 0
        open_by_assignee = {"an": 0, "minh": 0, "linh": 0, None: 0}
        overdue_by_assignee = {"an": 0, "minh": 0, "linh": 0, None: 0}

        for spec in seed.DEMO_TASK_SPECS:
            self.assertNotIn(spec.key, seen_keys)
            seen_keys.add(spec.key)
            versions = [ev.version for ev in spec.events]
            self.assertEqual(versions, list(range(len(spec.events))), f"Non-contiguous versions for {spec.key}")
            final = spec.final_event
            if final.sprint_key == "active" and not final.deleted:
                active_today_scope += 1
                if final.status == "DONE":
                    if final.evidence == "INDEPENDENT_ACCEPTED":
                        active_today_accepted += 1
                    elif final.evidence == "LEGACY_UNVERIFIED":
                        active_today_legacy += 1
                    elif final.evidence == "SELF_ATTESTED":
                        active_today_self += 1
            if not final.deleted and final.status != "DONE":
                open_by_assignee[spec.assignee_key] += 1
                if spec.due_kind == "overdue":
                    overdue_by_assignee[spec.assignee_key] += 1

        self.assertEqual((active_today_scope, active_today_accepted, active_today_legacy, active_today_self), (7, 2, 1, 1))
        self.assertEqual(open_by_assignee, {"an": 4, "minh": 2, "linh": 1, None: 2})
        self.assertEqual(overdue_by_assignee, {"an": 2, "minh": 0, "linh": 1, None: 1})

    def test_validate_guards_rejects_uri_bypasses(self):
        bad_cases = [
            ("http://127.0.0.1:18090", "postgresql://u:p@127.0.0.1:5432/taskpilot_uat?host=prod.example.com"),
            ("http://127.0.0.1:18090", "postgresql://u:p@127.0.0.1:5432/taskpilot_uat?dbname=postgres"),
            ("http://127.0.0.1:18090", "postgresql://u:p@127.0.0.1:5432/taskpilot_uat#frag"),
            ("http://127.0.0.1:18090", "postgres+evil://u:p@127.0.0.1:5432/taskpilot_uat"),
            ("http://127.0.0.1:18090", "postgresql://u:p@127.0.0.1:5432/taskpilot_uat-bad"),
            ("http://user:pass@127.0.0.1:18090", "postgresql://u:p@127.0.0.1:5432/taskpilot_uat"),
            ("http://127.0.0.1:18090?x=1", "postgresql://u:p@127.0.0.1:5432/taskpilot_uat"),
        ]
        for be_url, db_url in bad_cases:
            with mock.patch.dict(os.environ, {
                "ANALYTICS_DEMO_PROFILE": "analytics-demo",
                "ANALYTICS_DEMO_BACKEND_URL": be_url,
                "ANALYTICS_DEMO_DB_URL": db_url,
            }, clear=True):
                with self.assertRaises(SystemExit) as ctx:
                    seed.validate_guards()
                self.assertEqual(ctx.exception.code, 2)

    def test_http_sql_identity_and_epoch_backdate_guards_fail_closed(self):
        with self.assertRaises(SystemExit) as ctx:
            seed.verify_http_sql_same_project(lambda _sql: "0", 42, "fixtureToken=abc")
        self.assertEqual(ctx.exception.code, 2)
        seed.verify_http_sql_same_project(lambda _sql: "1", 42, "fixtureToken=abc")

        with self.assertRaises(SystemExit) as ctx:
            seed.assert_exclusive_for_epoch_backdate(lambda _sql: "1", 42)
        self.assertEqual(ctx.exception.code, 2)
        seed.assert_exclusive_for_epoch_backdate(lambda _sql: "0", 42)

    def test_validate_reset_manifest_rejects_mismatched_db_kind_or_name(self):
        valid_marker = "fixtureToken=11111111-2222-3333-4444-555555555555"
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "manifest.json"
            p.write_text(json.dumps({
                "kind": seed.DEMO_KIND,
                "databaseName": "taskpilot_analytics_demo",
                "projectName": seed.DEMO_PROJECT_NAME,
                "projectId": 9,
                "fixtureMarker": valid_marker,
            }), encoding="utf-8")
            target = seed.validate_reset_manifest(p, "taskpilot_analytics_demo")
            self.assertEqual(target, seed.ResetTarget(project_id=9, fixture_marker=valid_marker))
            with self.assertRaises(SystemExit) as ctx:
                seed.validate_reset_manifest(p, "taskpilot_uat_other")
            self.assertEqual(ctx.exception.code, 2)

            p.write_text(json.dumps({
                "kind": seed.DEMO_KIND,
                "databaseName": "taskpilot_analytics_demo",
                "projectName": seed.DEMO_PROJECT_NAME,
                "projectId": 9,
            }), encoding="utf-8")
            with self.assertRaises(SystemExit) as ctx:
                seed.validate_reset_manifest(p, "taskpilot_analytics_demo")
            self.assertEqual(ctx.exception.code, 2)

            p.write_text(json.dumps({
                "kind": seed.DEMO_KIND,
                "databaseName": "taskpilot_analytics_demo",
                "projectName": seed.DEMO_PROJECT_NAME,
                "projectId": 9,
                "fixtureMarker": "fixtureToken=not-a-uuid",
            }), encoding="utf-8")
            with self.assertRaises(SystemExit) as ctx:
                seed.validate_reset_manifest(p, "taskpilot_analytics_demo")
            self.assertEqual(ctx.exception.code, 2)

    def test_mismatched_http_and_sql_reset_blocks_before_any_sql_update_or_project_delete(self):
        valid_marker = "fixtureToken=aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        sql_calls = []
        http_calls = []

        class FakeSql:
            def __init__(self, *_args, **_kwargs):
                pass

            def exec(self, query: str) -> str:
                sql_calls.append(query)
                upper = query.upper()
                if "UPDATE PUBLIC.USERS" in upper:
                    return ""
                if "FROM PUBLIC.USERS" in upper and "EMAIL_VERIFIED" in upper:
                    return "7|false"
                if "FROM PUBLIC.USERS" in upper:
                    return "7"
                if "COUNT(*)" in upper and "PUBLIC.PROJECTS" in upper and "TARGETPROBE=" in upper:
                    return "0"
                if "COUNT(*)" in upper and "PUBLIC.PROJECTS" in upper and "PROJECT_MEMBERS" in upper:
                    return "1"
                if "COUNT(*)" in upper and "PUBLIC.PROJECTS" in upper:
                    return "0"
                return ""

        def fake_http(method: str, url: str, payload=None, token=None):
            http_calls.append((method, url, payload))
            if method == "POST" and url.endswith("/api/v1/auth/login"):
                return 200, {"data": {"token": "pm-jwt", "outcome": "AUTHENTICATED"}}
            if method == "POST" and url.endswith("/api/v1/projects"):
                return 201, {"data": {"id": 99, "description": (payload or {}).get("description", "")}}
            if method == "DELETE" and url.endswith("/api/v1/projects/99"):
                return 200, {"data": None}
            if method == "DELETE" and url.endswith("/api/v1/projects/3"):
                return 200, {"data": None}
            raise AssertionError(f"Unexpected HTTP call: {method} {url}")

        with tempfile.TemporaryDirectory() as tmp:
            manifest_path = Path(tmp) / "manifest.json"
            manifest_path.write_text(json.dumps({
                "kind": seed.DEMO_KIND,
                "databaseName": "taskpilot_analytics_demo_mismatch",
                "projectName": seed.DEMO_PROJECT_NAME,
                "projectId": 3,
                "fixtureMarker": valid_marker,
            }), encoding="utf-8")
            with mock.patch.dict(os.environ, {
                "ANALYTICS_DEMO_PROFILE": "analytics-demo",
                "ANALYTICS_DEMO_BACKEND_URL": "http://127.0.0.1:18090",
                "ANALYTICS_DEMO_DB_URL": "postgresql://uat:pass@127.0.0.1:55432/taskpilot_analytics_demo_mismatch",
            }, clear=True), \
                    mock.patch.object(seed, "LocalSql", FakeSql), \
                    mock.patch.object(seed, "http_json", side_effect=fake_http), \
                    mock.patch.object(sys, "argv", ["seed.py", "--manifest", str(manifest_path), "--reset"]):
                with self.assertRaises(SystemExit) as ctx:
                    seed.main()
                self.assertEqual(ctx.exception.code, 2)

        self.assertFalse(
            any("UPDATE PUBLIC.USERS" in q.upper() for q in sql_calls),
            f"SQL account UPDATE ran before same-DB proof: {sql_calls}",
        )
        self.assertFalse(
            any(method == "DELETE" and url.endswith("/api/v1/projects/3") for method, url, _ in http_calls),
            f"Existing HTTP project 3 was deleted before same-DB proof: {http_calls}",
        )

    def test_verify_reset_target_requires_exact_marker_on_both_http_and_sql(self):
        marker_a = "fixtureToken=11111111-2222-3333-4444-555555555555"
        marker_b = "fixtureToken=66666666-7777-8888-9999-000000000000"
        desc_a = f"{seed.DEMO_DESCRIPTION_PREFIX} {marker_a}"
        desc_b = f"{seed.DEMO_DESCRIPTION_PREFIX} {marker_b}"
        target = seed.ResetTarget(project_id=5, fixture_marker=marker_a)

        sql_match = json.dumps({"name": seed.DEMO_PROJECT_NAME, "description": desc_a, "isManager": True})
        sql_other = json.dumps({"name": seed.DEMO_PROJECT_NAME, "description": desc_b, "isManager": True})

        with mock.patch.object(seed, "try_http_json", return_value=(200, {"data": {"name": seed.DEMO_PROJECT_NAME, "description": desc_a}})):
            self.assertTrue(seed.verify_reset_target_matches_both_http_and_sql("http://127.0.0.1:18090", lambda _q: sql_match, 1, "tok", target))
            with self.assertRaises(SystemExit) as ctx:
                seed.verify_reset_target_matches_both_http_and_sql("http://127.0.0.1:18090", lambda _q: sql_other, 1, "tok", target)
            self.assertEqual(ctx.exception.code, 2)

        with mock.patch.object(seed, "try_http_json", return_value=(200, {"data": {"name": seed.DEMO_PROJECT_NAME, "description": desc_b}})):
            with self.assertRaises(SystemExit) as ctx:
                seed.verify_reset_target_matches_both_http_and_sql("http://127.0.0.1:18090", lambda _q: sql_match, 1, "tok", target)
            self.assertEqual(ctx.exception.code, 2)

        with mock.patch.object(seed, "try_http_json", return_value=(404, None)):
            self.assertFalse(seed.verify_reset_target_matches_both_http_and_sql("http://127.0.0.1:18090", lambda _q: "", 1, "tok", target))
            with self.assertRaises(SystemExit) as ctx:
                seed.verify_reset_target_matches_both_http_and_sql("http://127.0.0.1:18090", lambda _q: sql_match, 1, "tok", target)
            self.assertEqual(ctx.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
