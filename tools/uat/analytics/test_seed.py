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
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "manifest.json"
            p.write_text(json.dumps({
                "kind": seed.DEMO_KIND,
                "databaseName": "taskpilot_analytics_demo",
                "projectName": seed.DEMO_PROJECT_NAME,
                "projectId": 9,
            }), encoding="utf-8")
            self.assertEqual(seed.validate_reset_manifest(p, "taskpilot_analytics_demo"), 9)
            with self.assertRaises(SystemExit) as ctx:
                seed.validate_reset_manifest(p, "taskpilot_uat_other")
            self.assertEqual(ctx.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
