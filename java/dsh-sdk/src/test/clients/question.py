"""Run a complete Messages tool turn through the real Python SDK without provider access."""
import json
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread

from deepseek_harness import DeepSeekHarness

bridge = Path(__file__).resolve().parents[2] / "main" / "node" / "dsh.mjs"
requests = []
callbacks = []
permissions = []


class Fixture(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        requests.append(body)
        if len(requests) == 1:
            content = {
                "type": "tool_use", "id": "question-1", "name": "ask_user_question",
                "input": {"questions": [{"id": "name", "question": "Which project?"}]},
            }
            reason = "tool_use"
        elif len(requests) == 2:
            content = {
                "type": "tool_use", "id": "write-1", "name": "write",
                "input": {"file_path": "example.txt", "content": "approved"},
            }
            reason = "tool_use"
        else:
            content = {"type": "text", "text": "Done"}
            reason = "end_turn"
        events = [
            {"type": "message_start", "message": {"usage": {}}},
            {"type": "content_block_start", "index": 0, "content_block": content},
            {"type": "content_block_stop", "index": 0},
            {"type": "message_delta", "delta": {"stop_reason": reason}},
            {"type": "message_stop"},
        ]
        payload = "".join(f"data: {json.dumps(e)}\n\n" for e in events).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


def answer(request, cancelled):
    assert not cancelled.is_set()
    callbacks.append(request.questions)
    return {"answers": [{"id": "name", "selected": [], "custom": "DSH Java"}]}


def approve(client):
    request = client.next_request()
    permissions.append(request)
    accepted = request.method == "approval/request" and request.payload.get("toolName") == "write"
    client.respond(request.id, {"outcome": "allowed-once" if accepted else "rejected"})


with ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as fixture:
    Thread(target=fixture.serve_forever, daemon=True).start()
    try:
        with tempfile.TemporaryDirectory() as cwd, tempfile.TemporaryDirectory() as home:
            with DeepSeekHarness(
                dsh_bin=str(bridge), cwd=cwd, dsh_home=home, request_timeout_seconds=10,
                model="deepseek-v4-flash", reasoning_effort="low", max_tokens=512,
                api_key="", base_url=f"http://127.0.0.1:{fixture.server_port}",
                env={"DSH_JAVA_DEMO": "0", "DSH_JAVA_HOME": "", "DSH_PROVIDER": "deepseek",
                     "DSH_JAVA_PERMISSION_MODE": "workspace-write"},
                on_user_question=answer, approval_requests=True,
            ) as client:
                Thread(target=approve, args=(client.client,), daemon=True).start()
                result = client.run("Ask which project")
                assert result.final_response == "Done"
                assert (Path(cwd) / "example.txt").read_text() == "approved"
    finally:
        fixture.shutdown()
assert len(requests) == 3
assert all(request["max_tokens"] == 512 for request in requests)
assert len(permissions) == 1 and permissions[0].payload["callId"] == "write-1"
assert requests[0]["model"] == "deepseek-v4-flash"
assert requests[0]["output_config"]["effort"] == "low"
assert "ask_user_question" in {t["name"] for t in requests[0]["tools"]}
assert len(callbacks) == 1 and callbacks[0][0]["id"] == "name"
tool_result = requests[1]["messages"][-1]["content"][0]
assert tool_result["type"] == "tool_result"
assert tool_result["tool_use_id"] == "question-1"
assert "DSH Java" in str(tool_result["content"])
print("Python SDK question, one-shot approval, model configuration and tool result passed")
