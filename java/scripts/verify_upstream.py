#!/usr/bin/env python3
"""Exercise the packaged Java runtime with this checkout's built SDKs, plugins, logs and browser clients."""

import os
from pathlib import Path
import subprocess
import sys


PROJECT = Path(__file__).resolve().parents[1]
ROOT = PROJECT.parent
JAR = PROJECT / "dsh-cli/target/dsh-java.jar"
SDK = ROOT / "packages/sdk/client/lib/index.js"
ACP = ROOT / "packages/acp/acp/node_modules/@agentclientprotocol/sdk/dist/acp.js"


def main():
    for required in (JAR, SDK, ACP, ROOT / "apps/web/dist/index.html", ROOT / "apps/cli/lib/bin.js"):
        if not required.is_file():
            sys.exit(f"Missing {required}. Build the repository and Java reactor before this check.")
    env = {k: v for k, v in os.environ.items() if not k.startswith(("DSH_", "DEEPSEEK_", "OPENAI_"))}
    env.update(DSH_UPSTREAM=str(ROOT), PYTHONPATH=str(ROOT / "python/sdk/src"), PYTHONUTF8="1")
    fixtures = [
        [sys.executable, "dsh-sdk/src/test/clients/upstream.py"],
        [sys.executable, "dsh-sdk/src/test/clients/question.py"],
        ["node", "dsh-sdk/src/test/clients/upstream.mjs", SDK],
        ["node", "dsh-acp/src/test/clients/upstream.mjs", ACP],
        ["node", "dsh-acp/src/test/clients/permissions.mjs", ACP],
        ["java", "-cp", JAR, "dsh-integration/Parity.java", ROOT],
        ["java", "-cp", JAR, "dsh-node-bridge/BridgeSmoke.java", "--trust", ROOT],
        ["node", "--test", "dsh-web-bridge/provider.test.mjs", "dsh-web-bridge/web-smoke.mjs"],
    ]
    for command in fixtures:
        print("+", *command, flush=True)
        subprocess.run(command, cwd=PROJECT, env=env, check=True)
    print(f"Passed all {len(fixtures)} compatibility commands.")


if __name__ == "__main__":
    main()
