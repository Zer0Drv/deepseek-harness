#!/usr/bin/env python3
"""Exercise persisted state across independent offline JVMs using only the packaged CLI."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


JAR = Path(__file__).resolve().parents[1] / "dsh-cli" / "target" / "dsh-java.jar"


class StateTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(JAR.is_file(), "Build the CLI with ./mvnw -pl dsh-cli -am package")
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.home = self.root / "private state"
        self.workspace = self.root / "offline project"
        self.workspace.mkdir()
        (self.workspace / "marker.txt").write_text("sample file", encoding="utf-8")
        self.env = {k: v for k, v in os.environ.items()
                    if not k.startswith(("DSH_", "OPENAI_", "DEEPSEEK_"))}

    def command(self, group, *args):
        cmd = ["java", "-jar", str(JAR), group, "--home", str(self.home), "--cwd", str(self.workspace)]
        if group in ("headless", "jobs"):
            cmd.append("--demo")
        return cmd + list(map(str, args))

    def cli(self, group, *args, rejected=None):
        completed = subprocess.run(self.command(group, *args), cwd=self.workspace, env=self.env,
                                   stdin=subprocess.DEVNULL, capture_output=True, timeout=45,
                                   text=True, encoding="utf-8")
        if rejected is not None:
            self.assertNotEqual(completed.returncode, 0, completed.stdout)
            self.assertIn(rejected, completed.stderr)
            self.assertEqual(completed.stdout, "")
            return None
        self.assertEqual(completed.returncode, 0, completed.stderr)
        return completed.stdout.strip()

    def turn(self, *args):
        events = [json.loads(line) for line in self.cli("headless", "--json", *args).splitlines()]
        self.assertEqual(events[0]["type"], "session")
        self.assertEqual(events[-1]["type"], "final")
        self.assertEqual(events[-1]["reason"]["kind"], "completed")
        self.assertEqual(events[-1]["sessionId"], events[0]["sessionId"])
        return events[-1]

    def session(self, action, *args):
        return json.loads(self.cli("session", action, *args))

    def test_search_statistics_paged_events_and_tool_replay(self):
        first = self.turn("会话记录 ArchiveBeacon")
        session = ("--session-id", first["sessionId"])
        second = self.turn(*session, "/list")
        self.assertEqual(second["sessionId"], first["sessionId"])
        self.assertIn("marker.txt", second["text"])
        hits = self.session("search", "--query", "archivebeacon", "--limit", 1)
        self.assertEqual([item["id"] for item in hits], [first["sessionId"]])
        self.assertIn("ArchiveBeacon", hits[0]["snippet"])
        self.assertEqual(self.session("search", "--query", "会话")[0]["id"], first["sessionId"])
        stats = self.session("stats", *session)
        self.assertEqual(stats["turns"], 2)
        self.assertEqual(stats["toolCalls"], 1)
        self.assertEqual(stats["toolErrors"], 0)
        self.assertFalse(stats["archived"])

        rows = []
        cursor = -1
        while True:
            page = self.session("events", *session, "--after", cursor, "--limit", 7)
            self.assertGreater(len(page["events"]), 0)
            self.assertLessEqual(len(page["events"]), 7)
            rows.extend(page["events"])
            self.assertLessEqual(len(rows), stats["events"])
            self.assertEqual(page["next"], rows[-1]["seq"])
            cursor = page["next"]
            if not page["hasMore"]:
                break
        self.assertGreater(stats["events"], 7)
        self.assertEqual([row["seq"] for row in rows], list(range(stats["events"])))
        call, = [row for row in rows if row["type"] == "tool/call"]
        result, = [row for row in rows if row["type"] == "tool/result"]
        self.assertEqual(result["sourceEventSeqs"], [call["seq"]])
        self.assertEqual(result["data"]["message"]["toolCallId"], call["data"]["callId"])
        tail = self.session("events", *session, "--after", cursor)
        self.assertEqual(tail, {"events": [], "next": cursor, "hasMore": False})
        messages = self.session("replay", *session)
        self.assertEqual([m["role"] for m in messages], ["user", "assistant"] * 3)
        self.assertEqual(messages[-2]["content"][0]["tool_use_id"], call["data"]["callId"])
        self.assertEqual(messages[-1]["content"][0]["text"], second["text"])

    def test_archive_restore_and_exact_original_after_continuation(self):
        answer = self.turn("交流记录")
        session = ("--session-id", answer["sessionId"])
        self.cli("session", "archive", *session)
        self.assertEqual(self.session("list"), [])
        self.assertEqual(self.session("archived")[0]["id"], answer["sessionId"])
        self.assertTrue(self.session("stats", *session)["archived"])
        self.cli("headless", *session, "ignored", rejected="Session not found")
        self.assertEqual(self.session("search", "--query", "交流"), [])
        self.cli("session", "restore", *session)
        self.assertEqual(self.session("archived"), [])
        self.assertEqual(self.session("list")[0]["id"], answer["sessionId"])
        self.turn(*session, "after restore")

        compressed = self.root / "history.jsonl.zstd"
        self.cli("session", "export", *session, compressed)
        self.assertEqual(compressed.read_bytes()[:4], bytes.fromhex("28 b5 2f fd"))
        imported = self.cli("session", "import", compressed)
        self.assertNotEqual(imported, answer["sessionId"])
        imported_session = ("--session-id", imported)
        self.assertEqual(self.session("replay", *session), self.session("replay", *imported_session))
        self.turn(*imported_session, "new prompt")
        original = self.root / "exact original.zstd"
        self.cli("session", "export-original", *imported_session, original)
        self.assertEqual(compressed.read_bytes(), original.read_bytes())
        self.assertEqual(self.session("stats", *imported_session)["turns"], 3)

    def test_opt_in_context_and_session_goals(self):
        (self.workspace / "AGENTS.md").write_text("context-fixture", encoding="utf-8")
        self.assertEqual(self.turn("show @marker.txt")["text"], "[Demo] show @marker.txt")
        result = self.turn("--instructions", "--file-references", "--goals", "show @marker.txt")
        self.assertIn("context-fixture", result["text"])
        self.assertIn("sample file", result["text"])
        args = ("--session-id", result["sessionId"])
        def goal(*words):
            return json.loads(self.cli("goal", *args, *words))["goal"]
        self.assertIsNone(goal())
        self.assertEqual(goal("Review the report")["objective"], "Review the report")
        self.assertEqual(goal("pause")["phase"], "paused")
        self.assertEqual(goal("resume")["phase"], "active")
        self.assertIsNone(goal("clear"))
        self.cli("headless", "--powershell", "--permission-mode", "danger-full-access", "task",
                 rejected="interactive approval console")

    def test_plan_mode_persists_until_explicitly_disabled(self):
        first = self.turn("--plan-mode", "on", "/list")
        session = ("--session-id", first["sessionId"])
        writable = ("--permission-mode", "workspace-write")
        self.cli("headless", *session, *writable, "write", rejected="Plan mode requires read-only")
        self.assertEqual(self.session("stats", *session)["turns"], 1)
        self.assertIn("marker.txt", self.turn(*session, "/list")["text"])
        self.turn(*session, "--plan-mode", "off", *writable, "permissions restored")
        self.assertEqual(self.turn(*session, *writable, "resume")["sessionId"], first["sessionId"])
        self.assertEqual(self.session("stats", *session)["turns"], 4)

    def test_worker_observes_new_jobs_and_keeps_cancellation_history(self):
        deferred = self.cli("jobs", "submit", "--at", "2099-01-01T00:00:00Z", "later")
        waiting = json.loads(self.cli("jobs", "await", deferred, "--timeout-ms", 0))
        self.assertEqual(waiting["status"], "queued")
        worker = subprocess.Popen(self.command("jobs", "worker", "--poll-ms", 50),
                                  cwd=self.workspace, env=self.env, stdin=subprocess.DEVNULL,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            for prompt, expected in [("/list", "marker.txt"), ("second", "[Demo] second")]:
                job = self.cli("jobs", "submit", prompt)
                result = json.loads(self.cli("jobs", "await", job, "--timeout-ms", 15000))
                self.assertEqual(result["status"], "completed")
                self.assertIn(expected, result["result"])
                self.assertTrue(result["sessionId"])
                self.assertEqual(result, json.loads(self.cli("jobs", "status", job)))
                log = json.loads(self.cli("jobs", "log", job))
                self.assertEqual(log[0]["status"], "queued")
                self.assertIn("running", [event["status"] for event in log])
                self.assertEqual(log[-1]["status"], "completed")
                self.assertEqual([event["seq"] for event in log], list(range(len(log))))
            self.cli("jobs", "cancel", deferred)
            self.assertEqual(json.loads(self.cli("jobs", "await", deferred))["status"], "cancelled")
            self.assertEqual(json.loads(self.cli("jobs", "log", deferred))[-1]["status"], "cancelled")
            self.assertIsNone(worker.poll(), "Continuous worker stopped before explicit termination")
        finally:
            if worker.poll() is None:
                worker.terminate()
            try:
                _, err = worker.communicate(timeout=10)
            except subprocess.TimeoutExpired:
                worker.kill()
                _, err = worker.communicate()
            if err:
                print(err.decode("utf-8", errors="replace"))


if __name__ == "__main__":
    unittest.main()
