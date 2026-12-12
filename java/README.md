# DSH Java

English | [中文](README.zh.md)

[Architecture](docs/architecture.md) · [Migration inventory](docs/migration.md) · [Compatibility checks](docs/compatibility.md)

DSH Java is an independent Java 21 port of [DeepSeek Harness](../README.md). Version **0.1.0** provides a CLI, a local Chinese Web client, an Electron launcher, a Java SDK and two stdio servers. It is under development and unaffiliated with DeepSeek.

## Run locally

Install a full JDK 21 and run the following from `java/`. Use `mvnw.cmd` on Windows. The executable JAR can run directly on Java 21.

```sh
./mvnw clean verify
java -jar dsh-cli/target/dsh-java.jar headless --demo --json /list
java -jar dsh-cli/target/dsh-java.jar web --demo --port 0
```

The demo echoes prompts. Send `/list` to invoke the real read-only directory tool. Open the full launch URL on this machine. Keep it private because it includes an access credential. Press Ctrl+C to stop the service.

## Use DeepSeek

Set `DEEPSEEK_API_KEY` in the process environment. The default model is `deepseek-flash`. Use `--model` or `DEEPSEEK_MODEL` to change it. Only set `DEEPSEEK_BASE_URL` for a trusted Messages endpoint. Requests may incur charges.

```sh
java -jar dsh-cli/target/dsh-java.jar headless "阅读 README，说明项目结构"
java -jar dsh-cli/target/dsh-java.jar session list
java -jar dsh-cli/target/dsh-java.jar headless --session-id SESSION_ID "继续总结测试方法"
java -jar dsh-cli/target/dsh-java.jar web --no-open
```

Select the project with `--cwd`. Sessions default to `~/.dsh-java`. Override the directory with `--home` or `DSH_JAVA_HOME`. It contains unencrypted prompts, replies and tool results. Keep secrets, private logs and the session directory outside your workspace. The model can send permitted project files to the provider.

## Features

| Entry point | Supported behavior | Documentation |
| --- | --- | --- |
| `headless` | Multi-turn chat, streams, retries and images | [Models](docs/llm.md) · [Images](docs/attachments.md) |
| `headless --permission-mode workspace-write` | File editing, search and patches | [Tools and approvals](docs/tools.md) |
| `headless --plugin-dir`, `--skills-dir`, `--mcp-command`, `--lsp-command` | Java SPI, skills, MCP, Cordis tool bridge and LSP queries | [Plugins](docs/plugins.md) · [Language servers](docs/tools.md) |
| `session` | Listing, history import and V4 export | [Sessions](docs/sessions.md) |
| `workflow`, `jobs` | Parallel phases, due jobs, cancellation and recovery | [Workflows](docs/architecture.md) · [Queue](docs/jobs.md) |
| `sdk`, `sdk-minimal`, `acp` | Java client, SDK JSON-RPC, ACP v1 subset | [Protocols and clients](docs/rpc.md) |
| `web`, Electron | Chinese UI, session search, tool history and cancellation | [Web](docs/web.md) · [Desktop](docs/desktop.md) |

Access defaults to read-only. Enabling workspace writes allows the model to modify project files. Interactive Bash requires `danger-full-access` and individual approval, and runs with host permissions. Only use trusted plugins, MCP, LSP and Node processes. Path checks alone cannot provide OS isolation. Use a disposable development container.

## Compatibility

- The Java core and embedded UI run without Node.js. The UI uses local HTTP and NDJSON streams. The original React plugins, Typert WebSocket protocol and complete desktop host remain pending.
- Import covers dialogue and tool history from V0–V4. Historical attachments, execution permissions, stream timing and subagent relationships are not restored.
- The upstream TypeScript and Python SDKs support text chat and resumption through a launcher adapter. Client approvals, full plugin injection, remote workspaces, OS sandboxing and original automation still have gaps.
- The [372-package inventory](docs/migration.md) tracks this workspace. Partial support covers specific tested behavior.

Distributed under the [MIT license](LICENSE) with the upstream copyright notice. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
