#!/usr/bin/env python3
"""Run the packaged Java CLI against a loopback-only Messages fixture."""

import json
import os
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path


JAR = Path(__file__).resolve().parents[1] / "dsh-cli/target/dsh-java.jar"


def response(index):
    """First request calls a real tool, then each turn returns two text deltas."""
    def frame(kind, **fields):
        data = json.dumps({"type": kind, **fields}, ensure_ascii=False)
        return f"event: {kind}\ndata: {data}\n\n"

    chunks = [frame("message_start", message={"usage": {"input_tokens": 1}})]
    if index == 0:
        block = {"type": "tool_use", "id": "r1", "name": "read", "input": {}}
        deltas = [{"type": "input_json_delta", "partial_json": part}
                  for part in ('{"file_path":', '"sample.txt"}')]
    else:
        block = {"type": "text", "text": ""}
        answer = "已读取" if index == 1 else "已恢复"
        deltas = [{"type": "text_delta", "text": part} for part in (answer, "。")]
    chunks.append(frame("content_block_start", index=0, content_block=block))
    chunks.extend(frame("content_block_delta", index=0, delta=delta) for delta in deltas)
    chunks.append(frame("content_block_stop", index=0))
    reason = "tool_use" if index == 0 else "end_turn"
    chunks.append(frame("message_delta", delta={"stop_reason": reason}, usage={"output_tokens": 2}))
    chunks.append(frame("message_stop"))
    return "".join(chunks).encode("utf-8")


class Messages(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != "/anthropic/v1/messages":
            self.send_error(404)
            return
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        data = response(len(self.server.requests))
        self.server.requests.append(body)
        if body["messages"][-1]["content"][0].get("text") == "Simulate rejection":
            self.send_error(401)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class HeadlessTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(JAR.is_file(), "Run ./mvnw package first")
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name) / "sessions"
        self.cwd = Path(temp.name) / "test project"
        self.cwd.mkdir()
        (self.cwd / "sample.txt").write_text("fixture only 4297", encoding="utf-8")
        self.http = HTTPServer(("127.0.0.1", 0), Messages)
        self.http.requests = []
        worker = threading.Thread(target=self.http.serve_forever, daemon=True)
        worker.start()
        self.addCleanup(self.http.server_close)
        self.addCleanup(worker.join, 5)
        self.addCleanup(self.http.shutdown)

    def cli(self, *args, stdin=None, cwd=None, fails=False, rejected=False):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("DSH_", "DEEPSEEK_"))}
        env.update(DEEPSEEK_BASE_URL=f"http://127.0.0.1:{self.http.server_port}/anthropic",
                   DEEPSEEK_API_KEY="loopback-test")
        work = cwd or self.cwd
        command = ["java", "-jar", str(JAR), "headless", "--json",
                   "--home", str(self.home), "--cwd", str(work), *args]
        proc = subprocess.run(command, cwd=work, env=env, text=True, encoding="utf-8",
                              input=stdin, capture_output=True, timeout=30)
        self.assertEqual(proc.returncode != 0, fails or rejected, proc.stderr or proc.stdout)
        self.assertNotIn("loopback-test", proc.stdout + proc.stderr)
        if fails:
            return
        events = [json.loads(line) for line in proc.stdout.splitlines()]
        self.assertEqual(events[0]["type"], "session")
        self.assertEqual(events[-1]["type"], "final")
        self.assertEqual(events[-1]["sessionId"], events[0]["sessionId"])
        self.assertEqual(events[-1]["reason"]["kind"], "failed" if rejected else "completed")
        self.assertEqual(events[-1]["text"], "".join(e["text"] for e in events if e["type"] == "text"))
        return events

    def test_tool_and_cross_process_resume(self):
        first = self.cli("Read sample.txt")
        session_id = first[0]["sessionId"]
        self.assertTrue(session_id)
        self.assertEqual(first[-1]["text"], "已读取。")
        tools = [e for e in first if e["type"].startswith("tool_")]
        self.assertEqual([e["type"] for e in tools], ["tool_call", "tool_result"])
        self.assertEqual(tools[0]["tool"], "read")
        self.assertEqual(tools[0]["callId"], "r1")
        self.assertEqual(tools[1]["callId"], "r1")
        self.assertEqual(tools[1]["status"], "completed")
        self.assertIn("fixture only 4297", tools[1]["result"])
        self.assertEqual(len(self.http.requests), 2)
        initial, continuation = self.http.requests
        self.assertTrue(initial["stream"])
        self.assertIn("read", {tool["name"] for tool in initial["tools"]})
        self.assertEqual(initial["messages"][0]["content"][0]["text"], "Read sample.txt")
        messages = continuation["messages"]
        self.assertEqual([m["role"] for m in messages], ["user", "assistant", "user"])
        call = messages[1]["content"][0]
        self.assertEqual(call["input"], {"file_path": "sample.txt"})
        result = messages[2]["content"][0]
        self.assertEqual(result["tool_use_id"], call["id"])
        self.assertFalse(result.get("is_error"))
        self.assertIn("fixture only 4297", result["content"])

        second = self.cli("--session-id", session_id, "-", stdin="Continue")
        self.assertEqual(second[0]["sessionId"], session_id)
        self.assertEqual(second[-1]["text"], "已恢复。")
        self.assertEqual(len(self.http.requests), 3)
        resumed = self.http.requests[2]["messages"]
        self.assertEqual(resumed[:-2], messages)
        self.assertEqual(resumed[-2]["content"][0]["text"], first[-1]["text"])
        self.assertEqual(resumed[-1]["content"][0]["text"], "Continue")

        other = self.cwd.parent / "unrelated"
        other.mkdir()
        self.cli("--session-id", session_id, "Continue", cwd=other, fails=True)
        self.cli("--session-id", "session-unknown", "Continue", fails=True)
        self.assertEqual(len(self.http.requests), 3, "Invalid resume must not send model requests")

    def test_json_output_is_utf8_even_with_windows_ansi_streams(self):
        result = subprocess.run(
            ["java", "-Dstdout.encoding=windows-1252", "-jar", str(JAR), "headless", "--demo", "--json",
             "--home", str(self.home), "--cwd", str(self.cwd), "-"],
            cwd=self.cwd, input="你好 👋".encode("utf-8"), capture_output=True, check=True, timeout=30,
        )
        final = json.loads(result.stdout.decode("utf-8").splitlines()[-1])
        self.assertEqual(final["text"], "[Demo] 你好 👋")

    def test_rejected_request_is_not_replayed(self):
        failed = self.cli("Simulate rejection", rejected=True)
        self.assertEqual(len(self.http.requests), 1, "Do not retry HTTP 401")
        self.assertEqual(failed[-1]["text"], "")
        retried = self.cli("--session-id", failed[0]["sessionId"], "Try again")
        self.assertEqual([e["turn"] for e in retried if e.get("phase") == "turn_start"], [2])
        self.assertEqual(len(self.http.requests), 2)
        messages = self.http.requests[-1]["messages"]
        self.assertEqual(len(messages), 1)
        self.assertEqual(messages[0]["content"][0]["text"], "Try again")


if __name__ == "__main__":
    unittest.main()
