# 迁移清单

基准为[本仓库的工作区](../../packages/README.md)，涵盖 372 个直接工作区包。
“部分”仅表示已实现相关行为。未复用原版插件协议的独立客户端不计为已迁移的上游 UI 插件。

| 上游包目录 | 状态 | 可验证部分 |
|---|---|---|
| `acp/acp` | 部分 | ACP stdio 会话、工具事件、单次审批与取消，见 rpc.md |
| `api/account-controller` | 待迁移 | — |
| `api/gateway` | 待迁移 | — |
| `api/job-controller` | 待迁移 | — |
| `api/remote-access` | 待迁移 | — |
| `api/remotes` | 待迁移 | — |
| `api/session-controller` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `api/settings-controller` | 待迁移 | — |
| `api/terminal-controller` | 待迁移 | — |
| `api/workspace-controller` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `api/workspace-files` | 待迁移 | — |
| `attachment/attachment` | 部分 | 当前轮图片输入，见 attachments.md |
| `attachment/attachment-local` | 部分 | 当前轮图片输入，见 attachments.md |
| `boot/app-boot` | 待迁移 | — |
| `boot/cmdline` | 部分 | Java 启动器及相应入口，见 README |
| `boot/config-editor` | 待迁移 | — |
| `boot/hmr` | 部分 | 受信任的本地 JAR 管理与热重载，见 plugins.md |
| `boot/plugin-manager` | 部分 | 受信任的本地 JAR 管理与热重载，见 plugins.md |
| `boot/plugin-market` | 待迁移 | — |
| `browser-use/browser-use` | 待迁移 | — |
| `bundle/acp-app` | 部分 | Java 启动器及相应入口，见 README |
| `bundle/base` | 待迁移 | — |
| `bundle/headless` | 部分 | Java 启动器及相应入口，见 README |
| `bundle/sdk-app` | 部分 | Java 启动器及相应入口，见 README |
| `bundle/sdk-minimal` | 部分 | 沿用 sdk 实现，尚未单独配置最小插件集合 |
| `bundle/web-app` | 部分 | Java 启动器及相应入口，见 README |
| `client/connection` | 待迁移 | — |
| `client/file-upload` | 待迁移 | — |
| `client/hmr` | 待迁移 | — |
| `client/locale` | 待迁移 | — |
| `client/modules` | 待迁移 | — |
| `client/product-analytics` | 待迁移 | — |
| `client/resources` | 待迁移 | — |
| `client/shortcuts` | 待迁移 | — |
| `client/store` | 待迁移 | — |
| `client/ui-agent-preset` | 待迁移 | — |
| `client/ui-approval` | 待迁移 | — |
| `client/ui-attachment` | 待迁移 | — |
| `client/ui-brand-official` | 待迁移 | — |
| `client/ui-chat` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `client/ui-commands` | 待迁移 | — |
| `client/ui-context-menu` | 待迁移 | — |
| `client/ui-conversation` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `client/ui-deliverables` | 待迁移 | — |
| `client/ui-directory-picker-browse` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `client/ui-directory-picker-native` | 待迁移 | — |
| `client/ui-dockkit` | 待迁移 | — |
| `client/ui-entry-customization` | 待迁移 | — |
| `client/ui-file-actions` | 待迁移 | — |
| `client/ui-file-drag` | 待迁移 | — |
| `client/ui-goal` | 待迁移 | — |
| `client/ui-input-trigger` | 待迁移 | — |
| `client/ui-jobs` | 待迁移 | — |
| `client/ui-layout` | 待迁移 | — |
| `client/ui-message-feedback` | 待迁移 | — |
| `client/ui-model-selection` | 待迁移 | — |
| `client/ui-open-in-app` | 待迁移 | — |
| `client/ui-permission-presets` | 待迁移 | — |
| `client/ui-plan` | 待迁移 | — |
| `client/ui-plugin-manager` | 待迁移 | — |
| `client/ui-plugin-market` | 待迁移 | — |
| `client/ui-primitives` | 待迁移 | — |
| `client/ui-reference` | 待迁移 | — |
| `client/ui-renderer` | 待迁移 | — |
| `client/ui-schedule` | 待迁移 | — |
| `client/ui-secret-mask` | 待迁移 | — |
| `client/ui-session` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `client/ui-settings` | 待迁移 | — |
| `client/ui-settings-account` | 待迁移 | — |
| `client/ui-settings-agent-loop` | 待迁移 | — |
| `client/ui-settings-general` | 待迁移 | — |
| `client/ui-settings-models` | 待迁移 | — |
| `client/ui-settings-plugin-inventory` | 待迁移 | — |
| `client/ui-settings-plugins` | 待迁移 | — |
| `client/ui-settings-session-log` | 待迁移 | — |
| `client/ui-settings-shell` | 待迁移 | — |
| `client/ui-settings-subagent` | 待迁移 | — |
| `client/ui-settings-web-search` | 待迁移 | — |
| `client/ui-shortcuts` | 待迁移 | — |
| `client/ui-sidebar` | 待迁移 | — |
| `client/ui-sidebar-browser` | 待迁移 | — |
| `client/ui-sidebar-documentpreview` | 待迁移 | — |
| `client/ui-sidebar-files` | 待迁移 | — |
| `client/ui-sidebar-right` | 待迁移 | — |
| `client/ui-sidebar-terminal` | 待迁移 | — |
| `client/ui-skill` | 待迁移 | — |
| `client/ui-slots` | 待迁移 | — |
| `client/ui-subagent` | 待迁移 | — |
| `client/ui-theme` | 待迁移 | — |
| `client/ui-tool` | 待迁移 | — |
| `client/ui-trajectory` | 待迁移 | — |
| `client/ui-user-questions` | 待迁移 | — |
| `client/ui-workflow-run` | 待迁移 | — |
| `client/ui-workspace` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `client/web` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `compaction/command-compact` | 待迁移 | — |
| `compaction/compaction` | 部分 | 按字符限制裁掉完整旧轮次，尚无自动摘要 |
| `compaction/compaction-basic` | 部分 | 按字符限制裁掉完整旧轮次，尚无自动摘要 |
| `compaction/compaction-image-offload` | 待迁移 | — |
| `compaction/compaction-tool-result-pruner` | 待迁移 | — |
| `computer-use/computer-use` | 待迁移 | — |
| `context/agent-instructions` | 部分 | 显式附加项目说明和工作区文件，见 context.md |
| `context/file-reference` | 部分 | 显式附加项目说明和工作区文件，见 context.md |
| `context/file-reference-local` | 部分 | 显式附加项目说明和工作区文件，见 context.md |
| `context/harness-dev-context` | 待迁移 | — |
| `context/session-reference` | 待迁移 | — |
| `context/time-context` | 待迁移 | — |
| `context/tmux-context` | 待迁移 | — |
| `core/agent` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `core/agent-default-model` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `core/agent-loop` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `core/agent-tool-presentation` | 待迁移 | — |
| `core/scope` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `core/session` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `core/system-prompt` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `core/tool-executor-native` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `core/tool-executor-ptc` | 待迁移 | — |
| `core/tools` | 部分 | 单轮执行、按轮工具注册与模型适配，见 architecture.md |
| `credentials/authorization` | 待迁移 | — |
| `credentials/credentials` | 待迁移 | — |
| `credentials/credentials-local` | 待迁移 | — |
| `credentials/deepseek-account` | 待迁移 | — |
| `credentials/deepseek-account-platform` | 待迁移 | — |
| `deliverables/deliverable-file-references` | 待迁移 | — |
| `deliverables/tool-present` | 待迁移 | — |
| `deliverables/workspace-changes` | 待迁移 | — |
| `document/office-to-pdf` | 待迁移 | — |
| `experimental/action-cards` | 待迁移 | — |
| `experimental/agent-team` | 待迁移 | — |
| `experimental/agent-team-profile` | 待迁移 | — |
| `experimental/api-speech-to-text` | 待迁移 | — |
| `experimental/auto-review` | 待迁移 | — |
| `experimental/badge-skill-bundle` | 待迁移 | — |
| `experimental/browser-use-chrome-devtools-mcp` | 待迁移 | — |
| `experimental/browser-use-playwright-mcp` | 待迁移 | — |
| `experimental/browser-use-runtime` | 待迁移 | — |
| `experimental/browser-use-stagehand-native` | 待迁移 | — |
| `experimental/claude-code-mods` | 待迁移 | — |
| `experimental/client-ui-action-cards` | 待迁移 | — |
| `experimental/client-ui-agent-team` | 待迁移 | — |
| `experimental/client-ui-claude-code-mods` | 待迁移 | — |
| `experimental/client-ui-cot-translation` | 待迁移 | — |
| `experimental/client-ui-creation-recommendations` | 待迁移 | — |
| `experimental/client-ui-forge` | 待迁移 | — |
| `experimental/client-ui-plugin-recommendations` | 待迁移 | — |
| `experimental/client-ui-stats` | 待迁移 | — |
| `experimental/client-ui-voice-input` | 待迁移 | — |
| `experimental/computer-use-cua-driver-mcp` | 待迁移 | — |
| `experimental/computer-use-cua-driver-native` | 待迁移 | — |
| `experimental/cot-translation-bundle` | 待迁移 | — |
| `experimental/creation-recommendations` | 待迁移 | — |
| `experimental/cua` | 待迁移 | — |
| `experimental/cua-bundle` | 待迁移 | — |
| `experimental/cua-macos` | 待迁移 | — |
| `experimental/forge` | 待迁移 | — |
| `experimental/forge-bundle` | 待迁移 | — |
| `experimental/forge-github` | 待迁移 | — |
| `experimental/forge-session` | 待迁移 | — |
| `experimental/hook-protocol` | 待迁移 | — |
| `experimental/hooks-claude-code` | 待迁移 | — |
| `experimental/hooks-codex` | 待迁移 | — |
| `experimental/inspector` | 待迁移 | — |
| `experimental/inspector-profile` | 待迁移 | — |
| `experimental/liveshare` | 待迁移 | — |
| `experimental/liveshare-protocol` | 待迁移 | — |
| `experimental/personalized-recommendations` | 待迁移 | — |
| `experimental/plugin-market-bundle` | 待迁移 | — |
| `experimental/plugin-recommendations` | 待迁移 | — |
| `experimental/ptc-runtime-python` | 待迁移 | — |
| `experimental/ralph-bundle` | 待迁移 | — |
| `experimental/session-inspector` | 待迁移 | — |
| `experimental/session-search` | 部分 | 归档、全文搜索、事件统计与原始日志导出，见 sessions.md |
| `experimental/session-title-all-prompts-llm` | 待迁移 | — |
| `experimental/session-titles-bundle` | 待迁移 | — |
| `experimental/skill-badge` | 待迁移 | — |
| `experimental/speech-to-text` | 待迁移 | — |
| `experimental/speech-to-text-sensevoice` | 待迁移 | — |
| `experimental/subagent-oar` | 待迁移 | — |
| `experimental/terminal-bundle` | 待迁移 | — |
| `experimental/tool-agent-team` | 待迁移 | — |
| `experimental/tool-ralph` | 待迁移 | — |
| `experimental/tool-session-query` | 待迁移 | — |
| `experimental/tool-subagent-oar` | 待迁移 | — |
| `experimental/tool-terminal` | 待迁移 | — |
| `experimental/tool-worktree` | 待迁移 | — |
| `experimental/translator` | 待迁移 | — |
| `experimental/voice-input-bundle` | 待迁移 | — |
| `experimental/webhook` | 待迁移 | — |
| `experimental/webhook-github` | 待迁移 | — |
| `experimental/webworker-packer` | 待迁移 | — |
| `experimental/webworker-runtime` | 待迁移 | — |
| `experimental/worktree` | 待迁移 | — |
| `extensions/cordis-client-runner` | 待迁移 | — |
| `extensions/cordis-host-runner` | 待迁移 | — |
| `extensions/tool-cordis` | 待迁移 | — |
| `extensions/ui-cordis` | 待迁移 | — |
| `feedback/command-feedback` | 待迁移 | — |
| `feedback/message-feedback` | 待迁移 | — |
| `fs/fs` | 部分 | 工作区内读写、搜索和补丁，见 tools.md |
| `fs/fs-local` | 部分 | 工作区内读写、搜索和补丁，见 tools.md |
| `fs/fs-observation-policy` | 待迁移 | — |
| `fs/fs-patch` | 部分 | 工作区内读写、搜索和补丁，见 tools.md |
| `fs/fs-sandbox` | 待迁移 | — |
| `fs/tool-fs` | 部分 | 工作区内读写、搜索和补丁，见 tools.md |
| `fs/tool-fs-search` | 部分 | 工作区内读写、搜索和补丁，见 tools.md |
| `fs/tool-str-replace-editor` | 部分 | 工作区内读写、搜索和补丁，见 tools.md |
| `goal/command-goal` | 部分 | 本地目标状态、命令和工具，见 goals.md |
| `goal/goal` | 部分 | 本地目标状态、命令和工具，见 goals.md |
| `goal/goal-round-driver` | 待迁移 | — |
| `goal/tool-goal` | 部分 | 本地目标状态、命令和工具，见 goals.md |
| `guard/repeat-tool-reminder` | 待迁移 | — |
| `guard/timeout-policy` | 部分 | 模型、命令、LSP 和 MCP 分别设置超时 |
| `host/directory-picker` | 待迁移 | — |
| `host/directory-picker-auto` | 待迁移 | — |
| `host/directory-picker-browse` | 部分 | 原版 React 与 Java 对话的浏览器测试，见 web.md |
| `host/directory-picker-native` | 待迁移 | — |
| `host/frontend-static` | 部分 | 本地 HTTP 服务与静态资源，见 web.md |
| `host/open-in-app` | 待迁移 | — |
| `host/plugin-inventory` | 待迁移 | — |
| `host/product-telemetry-otel` | 待迁移 | — |
| `host/webserver` | 部分 | 本地 HTTP 服务与静态资源，见 web.md |
| `identity/anonymous-user-id` | 待迁移 | — |
| `interaction/commands` | 待迁移 | — |
| `interaction/permission-presets` | 部分 | CLI 预设与交互式 Bash 单次审批，见 tools.md |
| `interaction/tool-ask-user` | 部分 | SDK 提问和客户端回调，见 rpc.md |
| `interaction/user-approval` | 部分 | CLI 预设与交互式 Bash 单次审批，见 tools.md |
| `interaction/user-questions` | 部分 | SDK 提问和客户端回调，见 rpc.md |
| `jobs/jobs` | 部分 | 常驻或手动执行到期任务、跨进程取消与日志，见 jobs.md |
| `jobs/jobs-local` | 部分 | 常驻或手动执行到期任务、跨进程取消与日志，见 jobs.md |
| `jobs/tool-jobs` | 待迁移 | — |
| `llm/deepseek-llm-api-extensions` | 待迁移 | — |
| `llm/llm` | 部分 | Messages 流式 API，见 llm.md |
| `llm/llm-deepseek` | 部分 | Messages 流式 API，见 llm.md |
| `llm/llm-deepseek-account` | 待迁移 | — |
| `llm/llm-deepseek-api-key` | 部分 | Messages 流式 API，见 llm.md |
| `llm/llm-pi-ai` | 待迁移 | — |
| `llm/llm-retry` | 部分 | Messages 流式 API，见 llm.md |
| `llm/plugin-package-inventory-deepseek` | 待迁移 | — |
| `llm/token-meter` | 待迁移 | — |
| `lsp/lsp` | 部分 | 本地 stdio 导航、悬停和诊断，见 tools.md |
| `lsp/lsp-stdio` | 部分 | 本地 stdio 导航、悬停和诊断，见 tools.md |
| `lsp/tool-lsp` | 部分 | 本地 stdio 导航、悬停和诊断，见 tools.md |
| `mcp/mcp-client` | 部分 | stdio 和 HTTP 工具调用、资源和资源模板发现，见 plugins.md |
| `mcp/mcp-resources` | 部分 | stdio 和 HTTP 工具调用、资源和资源模板发现，见 plugins.md |
| `plan/plan-mode` | 部分 | 只读计划、待办快照及交互确认，见 planning.md |
| `preset/agent-preset` | 待迁移 | — |
| `preset/agent-preset-registry` | 待迁移 | — |
| `preset/persona` | 待迁移 | — |
| `ptc-runtime/ptc-runtime` | 待迁移 | — |
| `ptc-runtime/ptc-runtime-node` | 待迁移 | — |
| `sandbox/sandbox` | 部分 | 显式选择 Linux 写入隔离，见 tools.md |
| `sandbox/sandbox-local` | 部分 | 显式选择 Linux 写入隔离，见 tools.md |
| `sandbox/sandbox-policy` | 部分 | 显式选择 Linux 写入隔离，见 tools.md |
| `sandbox/sandbox-windows-acl` | 待迁移 | — |
| `schedule/schedule` | 部分 | 常驻或手动执行到期任务、跨进程取消与日志，见 jobs.md |
| `schedule/tool-schedule` | 待迁移 | — |
| `sdk/client` | 部分 | SDK 交互、逐次审批与双客户端互操作，见 rpc.md |
| `sdk/protocol` | 部分 | SDK 交互、逐次审批与双客户端互操作，见 rpc.md |
| `sdk/server` | 部分 | SDK 交互、逐次审批与双客户端互操作，见 rpc.md |
| `session/message-quotes` | 待迁移 | — |
| `session/session-checkpoint-policy` | 待迁移 | — |
| `session/session-format` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session/session-format-catalog` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session/session-format-v0-to-v1` | 待迁移 | — |
| `session/session-format-v1-to-v2` | 待迁移 | — |
| `session/session-format-v2-to-v3` | 待迁移 | — |
| `session/session-format-v3-to-v4` | 待迁移 | — |
| `session/session-log-deepseek` | 待迁移 | — |
| `session/session-persistence` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session/session-persistence-jsonl` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session/session-projection` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session/session-projection-cache` | 待迁移 | — |
| `session/session-stats` | 部分 | 归档、全文搜索、事件统计与原始日志导出，见 sessions.md |
| `session/session-telemetry` | 待迁移 | — |
| `session/session-telemetry-otel` | 待迁移 | — |
| `session/session-title` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session/session-title-first-prompt-llm` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session/session-title-llm` | 待迁移 | — |
| `session/session-turn-outline` | 待迁移 | — |
| `session/tool-working-directory` | 待迁移 | — |
| `session/working-directory` | 部分 | 内容投影与会话元数据，见 sessions.md |
| `session-query/session-log-export` | 部分 | 归档、全文搜索、事件统计与原始日志导出，见 sessions.md |
| `session-query/session-query` | 部分 | 归档、全文搜索、事件统计与原始日志导出，见 sessions.md |
| `session-query/session-query-sqlite` | 部分 | 归档、全文搜索、事件统计与原始日志导出，见 sessions.md |
| `settings/settings` | 待迁移 | — |
| `shell/bash-local` | 部分 | 前台命令、同一轮持久 Bash 及其回收，见 tools.md |
| `shell/bash-sandbox` | 部分 | 显式选择 Linux 写入隔离，见 tools.md |
| `shell/pwsh-local` | 部分 | PowerShell 7 单次交互审批和进程管理，见 tools.md |
| `shell/pwsh-sandbox` | 待迁移 | — |
| `shell/shell` | 部分 | 前台命令、同一轮持久 Bash 及其回收，见 tools.md |
| `shell/shell-env` | 待迁移 | — |
| `shell/tool-bash` | 部分 | 前台命令、同一轮持久 Bash 及其回收，见 tools.md |
| `shell/tool-bash-persistent` | 部分 | 前台命令、同一轮持久 Bash 及其回收，见 tools.md |
| `shell/tool-pwsh` | 部分 | PowerShell 7 单次交互审批和进程管理，见 tools.md |
| `shell/tool-pwsh-persistent` | 待迁移 | — |
| `skill/skill` | 部分 | 启动时加载本地技能，见 plugins.md |
| `skill/skill-filesystem` | 部分 | 启动时加载本地技能，见 plugins.md |
| `skill/skill-office` | 待迁移 | — |
| `skill/tool-skill` | 部分 | 启动时加载本地技能，见 plugins.md |
| `skill/tool-workspace-dependencies` | 部分 | Cordis 插件经 Node 桥实际调用，见 plugins.md |
| `spill/spill` | 待迁移 | — |
| `spill/spill-local` | 待迁移 | — |
| `spill/spill-policy` | 待迁移 | — |
| `ssh/fs-ssh` | 待迁移 | — |
| `ssh/sandbox-ssh` | 待迁移 | — |
| `ssh/ssh` | 部分 | 受信任主机上预装的 Java 只读进程转接，模拟传输见 remote.md |
| `ssh/ssh-helper-runtime` | 待迁移 | — |
| `ssh/subprocess-ssh` | 待迁移 | — |
| `storage/storage` | 部分 | Java 私有 SQLite 会话表，见 sessions.md |
| `storage/storage-domain` | 待迁移 | — |
| `storage/storage-json` | 待迁移 | — |
| `storage/storage-sqlite` | 部分 | Java 私有 SQLite 会话表，见 sessions.md |
| `subagent/subagent` | 部分 | 工作流中的只读子会话，见 architecture.md |
| `subagent/subagent-acp` | 待迁移 | — |
| `subagent/subagent-claude-code` | 待迁移 | — |
| `subagent/subagent-codex` | 待迁移 | — |
| `subagent/subagent-dsh-sdk` | 待迁移 | — |
| `subagent/subagent-fork-in-process` | 待迁移 | — |
| `subagent/subagent-spawn-in-process` | 部分 | 工作流中的只读子会话，见 architecture.md |
| `subagent/tool-subagent` | 待迁移 | — |
| `subagent/tool-subagent-control` | 待迁移 | — |
| `subprocess/subprocess` | 部分 | 前台命令、同一轮持久 Bash 及其回收，见 tools.md |
| `subprocess/subprocess-local` | 部分 | 前台命令、同一轮持久 Bash 及其回收，见 tools.md |
| `subprocess/win32-process` | 待迁移 | — |
| `telemetry/otel` | 待迁移 | — |
| `terminal/terminal` | 待迁移 | — |
| `terminal/terminal-bash` | 待迁移 | — |
| `test-support/agent-loop-testkit` | 待迁移 | — |
| `test-support/client-runtime` | 待迁移 | — |
| `test-support/llm-mock-server` | 部分 | 本地模拟服务、投影比较及部分回放，见 compatibility.md |
| `test-support/llm-replay` | 部分 | 本地模拟服务、投影比较及部分回放，见 compatibility.md |
| `test-support/loader-smoke` | 待迁移 | — |
| `test-support/remote-mock` | 待迁移 | — |
| `test-support/session-snapshot` | 部分 | 本地模拟服务、投影比较及部分回放，见 compatibility.md |
| `test-support/tool-testkit` | 待迁移 | — |
| `todo/tool-todo` | 部分 | 只读计划、待办快照及交互确认，见 planning.md |
| `typert/generator` | 待迁移 | — |
| `typert/loader` | 待迁移 | — |
| `typert/protocol` | 待迁移 | — |
| `typert/registry` | 待迁移 | — |
| `util/atomic-write` | 待迁移 | — |
| `util/brand` | 待迁移 | — |
| `util/chunked-list` | 待迁移 | — |
| `util/code-language` | 待迁移 | — |
| `util/crypto` | 待迁移 | — |
| `util/deque` | 待迁移 | — |
| `util/file-drag` | 待迁移 | — |
| `util/home-paths` | 待迁移 | — |
| `util/http-proxy` | 待迁移 | — |
| `util/launch-environment` | 待迁移 | — |
| `util/lazy-require` | 待迁移 | — |
| `util/native-command` | 待迁移 | — |
| `util/official-bundles` | 待迁移 | — |
| `util/output-retention` | 待迁移 | — |
| `util/package-manifest` | 待迁移 | — |
| `util/plugin-detail` | 待迁移 | — |
| `util/plugin-market-index` | 待迁移 | — |
| `util/time` | 待迁移 | — |
| `util/timeout` | 待迁移 | — |
| `util/values` | 待迁移 | — |
| `util/workspace-path` | 待迁移 | — |
| `web/tool-web` | 待迁移 | — |
| `web/web` | 待迁移 | — |
| `web/web-deepseek-api` | 待迁移 | — |
| `web/web-fetch-http` | 待迁移 | — |
| `web/web-search-deepseek` | 待迁移 | — |
| `web/web-search-exa` | 待迁移 | — |
| `web/web-search-perplexity` | 待迁移 | — |
| `workflow/tool-workflow` | 部分 | 声明式阶段任务，见 architecture.md |
| `workflow/workflow` | 部分 | 声明式阶段任务，见 architecture.md |
| `workflow/workflow-ptc` | 待迁移 | — |
| `workspace/workspace` | 部分 | 单个物理工作目录 |
