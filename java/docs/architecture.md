# 运行时架构与开发

## 入口与依赖

`dsh-cli` 负责解析参数、选择模型、组合工具和关闭资源。Picocli 调用同一组 Java 服务，Java 应用也可以嵌入这些服务。基础构建使用 Java 21、Maven Wrapper 和 JUnit 5。浏览器资源打入可执行 JAR，HTTP 服务使用 JDK HttpServer。模型和通信测试仅访问本地模拟服务。

```mermaid
flowchart TD
  CLI[命令行] --> Agent
  Electron --> Web[中文 Web 界面]
  Web -->|HTTP 与 NDJSON| Server
  Server --> Agent
  SDK[Java SDK / JSON-RPC / ACP] --> Agent
  Queue[任务队列] --> Agent
  Agent -->|Messages / Chat Completions / SSE| Model[DeepSeek、OpenAI 兼容接口或演示模型]
  Agent --> Sessions[SQLite 会话]
  Sessions --> Logs[JSONL / Zstd]
  Agent --> Tools[工作区工具 / SPI / MCP / LSP / 技能]
  Tools -->|可选| Children[只读子会话]
```

## 执行流程

1. `Harness` 在物理工作目录中创建或恢复会话。同一数据目录的 Java 进程通过文件锁互斥处理同一会话的对话和归档操作。遇到占用会立即返回错误。
2. `Agent` 为本轮创建工具集合，调用 `Model.complete`。DeepSeek 适配器解析 Messages SSE 响应，已发送可见文本后不会自动重放失败请求。
3. 每个工具实现 `Tool`，声明名称、描述和输入 Schema。收到工具批次后，运行时先核对调用标识，再按顺序执行并回传对应的 `tool_result`。工具层负责参数校验与访问控制。
4. 上下文按约 24 万个序列化字符截取完整旧轮次。当前轮单独超出限制会失败。默认模型调用上限为 24 步。任务返回最终文本时才将本轮消息写入 SQLite。中断会放弃未提交历史，已完成的外部操作不会回滚。
5. `web`、`sdk` 和 `acp` 默认只读。SDK 和 ACP 启动时可显式允许工作区写入，客户端必须逐次批准。调用侧通过中断运行线程提出取消。Java SPI、技能目录与外部进程由用户在命令行明确配置，启动时加载。

## 可选能力

使用 `headless --instructions` 附带工作区根目录的项目规范，或通过 `--file-references` 解析用户输入中的文件引用。文件内容会进入本轮记录，详情见[上下文](context.md)。[本地目标](goals.md)与[计划和待办](planning.md)按会话独立保存。项目说明、目标和待办都不能扩大内置工具的权限。

[远程工作区](remote.md)通过已有的 OpenSSH 配置转接只读命令行、SDK 或 ACP。远端运行时由用户预装。详见[打包说明](packaging.md)。

## 并行工作流

```sh
java -jar dsh-cli/target/dsh-java.jar workflow --demo --parallelism 2 examples/review.json
```

工作流文件的 `phases` 是二维字符串数组。每一行代表一个阶段，其中每个提示词都在独立的只读会话中执行。阶段内并行，输出保持输入顺序。后一阶段的提示词会附上前一阶段的结果。子会话失败时取消未完成的同阶段任务。每次最多 16 项任务，并发度可选 1 至 8。演示模型会回显输入，去掉 `--demo` 后各子会话分别调用模型。

启用 `headless --delegate` 时，主模型也可以调用 `workflow` 工具。子会话没有委派权限。此版本采用声明式 JSON，未实现上游的任意 JavaScript 工作流。独立定时任务见 [任务队列](jobs.md)。

## 验证和打包

```sh
./mvnw -B clean verify
python3 scripts/test_cli.py -v
python3 scripts/test_state.py -v
node --test dsh-desktop/host.test.mjs
```

可执行文件为 `dsh-cli/target/dsh-java.jar`。CLI 集成测试覆盖本地 Messages 请求、工具读取、进程重启以及拒绝错误工作区。桌面启动测试需要 Node.js 22.12 以上。对照原始会话、旧版客户端和插件的独立验证分别见 [兼容测试](compatibility.md)、[RPC](rpc.md) 和 [插件](plugins.md)。

更新对照清单前检查同一检出目录的工作区包，在仓库的 `java/` 目录执行 `python3 scripts/inventory.py .. > docs/migration.md`。清单按直接包目录统计，维护者应根据实际验证结果更新映射。
