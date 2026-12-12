"""Check a source checkout of the upstream Python SDK against a packaged Java server."""
import tempfile
from pathlib import Path

from deepseek_harness import DeepSeekHarness

bridge = Path(__file__).resolve().parents[2] / "main" / "node" / "dsh.mjs"
with tempfile.TemporaryDirectory() as workspace, tempfile.TemporaryDirectory() as home:
    options = dict(
        dsh_bin=str(bridge), cwd=workspace, dsh_home=home,
        request_timeout_seconds=10, env={"DSH_JAVA_DEMO": "1", "DSH_JAVA_HOME": ""},
    )
    with DeepSeekHarness(**options) as client:
        result = client.run("你好")
        assert result.final_response == "[Demo] 你好"
        assert result.finish_reason == "completed"
        tool_run = client.run("/list")
        assert any(event["type"] == "tool/call" for event in tool_run.events)
        assert any(event["type"] == "tool/result" for event in tool_run.events)
    with DeepSeekHarness(**options) as client:
        session = client.resume_session(result.session_id)
        resumed = session.run("continue")
        assert resumed.final_response == "[Demo] continue"
        assert resumed.session_id == result.session_id
        assert resumed.events[-1]["data"]["turn"] == 2
        assert Path(session.get_working_directory()).samefile(workspace)
print("Python SDK prompt and resume passed")
