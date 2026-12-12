# DSH Java

[English](README.md) | 中文

[架构与开发](docs/architecture.md) · [迁移清单](docs/migration.md) · [上游兼容性测试](docs/compatibility.md)

DSH Java 是基于 [DeepSeek Harness](../README.zh.md) 的独立 Java 21 移植项目。当前版本 **0.2.0-SNAPSHOT** 提供命令行、本地中文 Web、Electron 启动器、Java SDK 和两种标准输入输出服务。项目处于开发阶段，与 DeepSeek 官方无隶属关系。

## 先在本地运行

安装完整的 JDK 21。从仓库的 `java/` 目录执行以下命令。Windows 使用 `mvnw.cmd`。已有可执行 JAR 时，可直接使用 Java 21 运行，跳过构建步骤。

```sh
./mvnw clean verify
java -jar dsh-cli/target/dsh-java.jar headless --demo --json /list
java -jar dsh-cli/target/dsh-java.jar web --demo --port 0
```

演示模式会回显输入，发送 `/list` 可以调用真实的只读目录工具。Web 启动后，在同一台电脑的浏览器中打开终端打印的完整地址。地址包含本次启动的访问凭据，请勿分享。使用 Ctrl+C 停止服务。

## 使用 DeepSeek

通过运行环境设置 `DEEPSEEK_API_KEY`。默认模型为 `deepseek-flash`，可用 `--model` 或 `DEEPSEEK_MODEL` 修改。使用自定义 `DEEPSEEK_BASE_URL` 时，请确认该服务可信且支持 Messages 协议。模型请求可能产生费用。

```sh
java -jar dsh-cli/target/dsh-java.jar headless "阅读 README，说明项目结构"
java -jar dsh-cli/target/dsh-java.jar session list
java -jar dsh-cli/target/dsh-java.jar headless --session-id SESSION_ID "继续总结测试方法"
java -jar dsh-cli/target/dsh-java.jar web --no-open
```

使用 `--cwd` 指向要处理的项目。默认会话目录为 `~/.dsh-java`，可通过 `--home` 或 `DSH_JAVA_HOME` 指定独立目录。会话包含提示词、回复和工具结果，以明文保存。请勿将密钥、私有日志或会话目录放入工作区。模型可以读取工作区内允许访问的文件并将内容发送给服务端。

## 选择功能

| 入口 | 已支持 | 说明 |
| --- | --- | --- |
| `headless` | 多轮会话、流式事件、模型重试、图片输入 | [模型](docs/llm.md) · [图片](docs/attachments.md) |
| `headless --permission-mode workspace-write` | 文件编辑、搜索和补丁 | [工具与审批](docs/tools.md) |
| `headless --plugin-dir`、`--skills-dir`、`--mcp-command`、`--lsp-command` | Java SPI、技能、MCP、Cordis 工具桥接和 LSP 查询 | [插件](docs/plugins.md) · [语言服务器](docs/tools.md) |
| `session` | 全文搜索、统计、分页、归档、回放和导入导出 | [会话](docs/sessions.md) |
| `workflow`、`jobs` | 分阶段并行任务、到期任务、取消与恢复 | [工作流](docs/architecture.md) · [队列](docs/jobs.md) |
| `sdk`、`sdk-minimal`、`acp` | Java 客户端、SDK JSON-RPC、ACP v1 子集 | [协议与客户端](docs/rpc.md) |
| `web`、Electron | 中文界面、会话搜索、工具记录和取消生成 | [Web](docs/web.md) · [桌面](docs/desktop.md) |

默认权限为只读。启用工作区写入后，模型可以直接改写项目文件。交互式 Bash 需要选择 `danger-full-access` 并逐次批准，使用宿主机权限。外部插件、MCP、LSP 和 Node 进程均需单独信任。内置路径检查没有提供操作系统级隔离，建议使用独立的开发容器。

## 兼容范围

- 默认界面可独立运行。`web --ui original` 使用同一仓库构建的 Node.js 与 React，支持启动工作区中的文本对话。两种界面的历史独立保存。
- [模型配置](docs/llm.md)支持 DeepSeek 和 `--provider openai`。SDK 和 ACP 进程可以显式启用工作区写入，客户端必须逐次批准。
- [计划模式](docs/planning.md)限制工作区操作为只读。[打包脚本](docs/packaging.md)提供通用 ZIP 及当前平台自带运行时的版本。
- [372 个包的迁移记录](docs/migration.md)按已验证的行为统计。原版附件、桌面宿主、扩展和会话语义仍有差距。

使用 [MIT 许可](LICENSE)，保留上游版权声明。第三方依赖见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
