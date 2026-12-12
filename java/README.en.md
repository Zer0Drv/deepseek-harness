# DSH Java

[中文](README.md) · [Migration inventory](docs/migration.md) · [Compatibility checks](docs/compatibility.md)

An independent Java 21 port of [DeepSeek Harness](https://github.com/Zer0Drv/deepseek-harness/tree/ce7073d51254c26cd63b22a60835b8f948deb447), currently in development. Version 0.1.0 ships a runnable Java agent, an offline demo, a Chinese browser client and an optional Electron launcher.

## Quick start

Build from the `java/` directory with a full JDK 21. Use `mvnw.cmd` on Windows. The executable JAR needs Java 21.

```sh
./mvnw clean verify
java -jar dsh-cli/target/dsh-java.jar headless --demo --json /list
java -jar dsh-cli/target/dsh-java.jar web --demo --port 0
```

Demo mode echoes prompts and runs the built-in directory tool for `/list`. Open the printed launch URL locally and keep it private. For real requests, set `DEEPSEEK_API_KEY` in the process environment and omit `--demo`. The default model is `deepseek-flash`. Set `DEEPSEEK_BASE_URL` only for a trusted Messages endpoint. Requests can incur charges and disclose workspace content.

```sh
java -jar dsh-cli/target/dsh-java.jar headless "Summarize README.md"
java -jar dsh-cli/target/dsh-java.jar session list
java -jar dsh-cli/target/dsh-java.jar headless --session-id SESSION_ID "Continue"
java -jar dsh-cli/target/dsh-java.jar workflow --demo examples/review.json
```

Use `--cwd` to select a project and `--home` for a private state directory outside that project. State defaults to `~/.dsh-java` and includes unencrypted tool results. Built-in tools default to read-only. Workspace writes are opt-in. Interactive Bash commands run unsandboxed after individual approval. Only load trusted plugins and external processes. Use a disposable environment.

## Development

Run `./mvnw verify`, then `python3 scripts/test_cli.py -v` and `node --test dsh-desktop/host.test.mjs`. See [architecture](docs/architecture.md), [desktop](docs/desktop.md), [plugins](docs/plugins.md) and [RPC](docs/rpc.md) for more. To test transcript import and export against a separate checkout, set `DSH_UPSTREAM` to its absolute path before running Maven.

This is a partial port. It supports transcript interchange, a subset of the original SDK and ACP methods, and selected Cordis tools via a trusted Node bridge. The local UI has a separate HTTP protocol. It cannot load the original React plugins. OS-level sandboxing, remote workspaces and the complete upstream feature set are still pending.

Licensed under [MIT](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md). This project is unaffiliated with DeepSeek.
