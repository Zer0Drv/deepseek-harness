"""Run the same reactor on each CI host, surfacing build and integration failures as check annotations."""
import os
from pathlib import Path
import subprocess
import sys
from collections import deque


def verify():
    wrapper = "mvnw.cmd" if os.name == "nt" else "mvnw"
    command = sys.argv[1:] or [str(Path(wrapper).resolve()), "-B", "-ntp", "clean", "verify"]
    errors = []
    tail = deque(maxlen=6)
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, encoding="utf-8", errors="replace") as build:
        for line in build.stdout:
            print(line, end="", flush=True)
            tail.append(line)
            if any(mark in line for mark in ("[ERROR]", "AssertionError", "Error:", "FAIL:", "ERROR:")) and len(errors) < 8:
                errors.append(line)
    if build.returncode and os.getenv("GITHUB_ACTIONS") == "true":
        for line in errors or tail:
            message = line.strip().replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
            if message:
                print("::error title=Java verification::" + message[:700])
    return build.returncode


if __name__ == "__main__":
    sys.exit(verify())
