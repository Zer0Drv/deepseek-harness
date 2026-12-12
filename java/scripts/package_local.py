#!/usr/bin/env python3
"""Build and verify local DSH Java archives. No downloads, installers or publication."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "target/packages"
JAR = Path("dsh-cli/target/dsh-java.jar")
APP = "dsh-java"
MAIN = "io.github.zer0drv.dsh.cli.Main"
NOTICES = ("LICENSE", "THIRD_PARTY_NOTICES.md", "licenses/Apache-2.0.txt",
           "licenses/re2j.txt", "licenses/zstd.txt", "licenses/zstd-jni.txt")
DESKTOP = ("package.json", "package-lock.json", "host.mjs", "host.test.mjs", "main.mjs")


def java_tool(name):
    binary = name + (".exe" if os.name == "nt" else "")
    home = os.getenv("JAVA_HOME")
    path = Path(home) / "bin" / binary if home else Path(shutil.which(binary) or "")
    if not path.is_file():
        raise SystemExit(f"Missing {binary}. Set JAVA_HOME to a full JDK 21.")
    return path.resolve()


def copy(relative, target):
    source = ROOT / relative
    if source.is_symlink() or not source.is_file() or ROOT not in source.resolve().parents:
        raise SystemExit(f"Missing or unsafe packaging input: {relative}")
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)


def smoke(command):
    # Use a disposable workspace, check the real list tool and refuse a false-positive exit code.
    with tempfile.TemporaryDirectory(prefix="dsh package test ") as temp:
        work = Path(temp) / "sample"
        work.mkdir()
        (work / "package-check.txt").write_text("ok", encoding="utf-8")
        result = subprocess.run([*command, "headless", "--home", str(Path(temp) / "state"),
                                 "--cwd", str(work), "--demo", "--json", "/list"],
                                cwd=work, capture_output=True, encoding="utf-8", timeout=45)
        if result.returncode:
            raise SystemExit(f"Launch failed ({result.returncode})\n{result.stderr}")
        events = [json.loads(line) for line in result.stdout.splitlines()]
        if (not events or events[-1].get("type") != "final"
                or "package-check.txt" not in events[-1].get("text", "")
                or not any(e.get("type") == "tool_result" and e.get("status") == "completed"
                           for e in events)):
            raise SystemExit("Packaged executable did not complete the demo task")


def artifact_version(jar):
    # A concurrent Maven build can update the POM or replace the output JAR. Use the
    # version embedded in our immutable staged artifact, including its SNAPSHOT suffix.
    with zipfile.ZipFile(jar) as bundle:
        if f"Main-Class: {MAIN}" not in bundle.read("META-INF/MANIFEST.MF").decode().splitlines():
            raise SystemExit("Incomplete JAR. Wait for ./mvnw package to finish before packaging.")
        metadata = bundle.read("META-INF/maven/io.github.zer0drv/dsh-cli/pom.properties")
        properties = metadata.decode("iso-8859-1")
    match = re.search(r"^version=(\d+\.\d+\.\d+(?:-SNAPSHOT)?)\s*$", properties, re.MULTILINE)
    if not match:
        raise SystemExit("Expected a major.minor.patch or major.minor.patch-SNAPSHOT JAR")
    return match.group(1)


def portable(stage, version, desktop):
    name = f"{APP}-{version}-portable"
    root = stage / name
    (root / JAR).parent.mkdir(parents=True)
    shutil.copyfile(stage / JAR.name, root / JAR)
    for path in NOTICES:
        copy(path, root / path)
    for path in ("docs/llm.md", "docs/tools.md", "docs/packaging.md", "docs/web.md"):
        copy(path, root / path)
    if desktop:
        copy("docs/desktop.md", root / "docs/desktop.md")
        for path in DESKTOP:
            copy("dsh-desktop/" + path, root / "dsh-desktop" / path)

    instructions = ("DSH Java " + version + "\n\nJava 21 required. From this directory run\n\n"
                    "  java -jar dsh-cli/target/dsh-java.jar headless --demo /list\n"
                    "  java -jar dsh-cli/target/dsh-java.jar web --demo --port 0\n\n"
                    "See docs/packaging.md for usage and limitations.\n")
    if desktop:
        instructions += "The optional Electron host is included. Node.js and Electron are separate.\n"
    (root / "README.txt").write_text(instructions, encoding="utf-8")
    archive = stage / (name + ".zip")
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED) as output:
        for path in sorted(root.rglob("*")):
            if path.is_file():
                output.write(path, path.relative_to(stage))
    # Validate the artifact that will actually be handed to an end user.
    check = stage / "portable check"
    with zipfile.ZipFile(archive) as bundle:
        bundle.extractall(check)
    unpacked = check / name
    smoke([java_tool("java"), "-jar", unpacked / JAR])
    if desktop:
        subprocess.run(["node", "--test", "dsh-desktop/host.test.mjs"],
                       cwd=unpacked, check=True, timeout=60)
    return archive


def native(stage, version):
    system = {"darwin": "macos", "win32": "windows", "linux": "linux"}.get(sys.platform)
    if not system:
        raise SystemExit("jpackage builds require Linux, macOS or Windows")
    machine = platform.machine().lower()
    arch = {"amd64": "x64", "x86_64": "x64", "aarch64": "arm64"}.get(machine, machine)
    inputs = stage / "input"
    inputs.mkdir()
    shutil.copyfile(stage / JAR.name, inputs / JAR.name)
    for path in NOTICES:
        copy(path, inputs / path)
    image = stage / "image"
    command = [java_tool("jpackage"), "--type", "app-image", "--name", APP,
               "--input", inputs, "--dest", image, "--main-jar", JAR.name, "--main-class", MAIN,
               "--add-modules", "java.base,java.desktop,java.net.http,java.sql,jdk.httpserver,"
                                "jdk.crypto.ec,jdk.unsupported,jdk.zipfs,jdk.charsets"]
    # CFBundleVersion on macOS must start with a positive integer.
    if system != "macos" or not version.startswith("0."):
        command += ["--app-version", version.removesuffix("-SNAPSHOT")]
    if system == "windows":
        command += ["--win-console"]
    subprocess.run(command, check=True, timeout=300)
    launch = {"linux": f"{APP}/bin/{APP}", "macos": f"{APP}.app/Contents/MacOS/{APP}",
              "windows": f"{APP}/{APP}.exe"}[system]
    smoke([image / launch])
    # tar preserves Unix launcher permissions, symlinks and the macOS app layout.
    suffix = "zip" if system == "windows" else "gztar"
    name = stage / f"{APP}-{version}-{system}-{arch}"
    return Path(shutil.make_archive(str(name), suffix, root_dir=image, base_dir=Path(launch).parts[0]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--desktop", action="store_true", help="include and test the Electron host in the portable ZIP")
    parser.add_argument("--portable-only", action="store_true", help="skip the bundled host-platform JVM image")
    args = parser.parse_args()
    if not (ROOT / JAR).is_file():
        raise SystemExit("Run ./mvnw package or mvnw.cmd package first")
    OUTPUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".build-", dir=OUTPUT) as tmp:
        stage = Path(tmp)
        copy(JAR, stage / JAR.name)
        version = artifact_version(stage / JAR.name)
        archives = [portable(stage, version, args.desktop)]
        if not args.portable_only:
            archives.append(native(stage, version))
        checksums = stage / "SHA256SUMS"
        with checksums.open("w", encoding="utf-8", newline="\n") as sums:
            for archive in archives:
                with archive.open("rb") as source:
                    digest = hashlib.file_digest(source, "sha256").hexdigest()
                sums.write(f"{digest}  {archive.name}\n")
        for path in [*archives, checksums]:
            output = OUTPUT / path.name
            path.replace(output)
            print(output)


if __name__ == "__main__":
    main()
