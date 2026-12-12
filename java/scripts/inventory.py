"""Inventory direct packages from this source checkout."""
import argparse
from pathlib import Path

# A mapping lists related, tested behavior. A row never asserts complete API compatibility.
COVERAGE = {
    'acp': 'ACP stdio 会话、工具事件、单次审批与取消，见 rpc.md',
    'attachment attachment-local': '当前轮图片输入，见 attachments.md',
    'cmdline headless sdk-app acp-app web-app': 'Java 启动器及相应入口，见 README',
    'sdk-minimal': '沿用 sdk 实现，尚未单独配置最小插件集合',
    'compaction-basic compaction': '按字符限制裁掉完整旧轮次，尚无自动摘要',
    'agent-default-model agent-loop agent scope session system-prompt tool-executor-native tools': '单轮执行、按轮工具注册与模型适配，见 architecture.md',
    'fs fs-local fs-patch tool-fs tool-fs-search tool-str-replace-editor': '工作区内读写、搜索和补丁，见 tools.md',
    'timeout-policy': '模型、命令、LSP 和 MCP 分别设置超时',
    'frontend-static webserver': '本地 HTTP 服务与静态资源，见 web.md',
    'permission-presets user-approval': 'CLI 预设与交互式 Bash 单次审批，见 tools.md',
    'jobs jobs-local schedule': '常驻或手动执行到期任务、跨进程取消与日志，见 jobs.md',
    'llm llm-deepseek llm-deepseek-api-key llm-retry': 'Messages 流式 API，见 llm.md',
    'lsp lsp-stdio tool-lsp': '本地 stdio 导航、悬停和诊断，见 tools.md',
    'mcp-client mcp-resources': 'stdio 和 HTTP 工具调用、资源和资源模板发现，见 plugins.md',
    'client protocol server': 'SDK 交互、逐次审批与双客户端互操作，见 rpc.md',
    'session-format session-format-catalog session-persistence session-persistence-jsonl session-projection session-title session-title-first-prompt-llm working-directory': '内容投影与会话元数据，见 sessions.md',
    'session-log-export session-query session-query-sqlite session-search session-stats': '归档、全文搜索、事件统计与原始日志导出，见 sessions.md',
    'bash-local shell tool-bash subprocess subprocess-local tool-bash-persistent': '前台命令、同一轮持久 Bash 及其回收，见 tools.md',
    'skill skill-filesystem tool-skill': '启动时加载本地技能，见 plugins.md',
    'storage storage-sqlite': 'Java 私有 SQLite 会话表，见 sessions.md',
    'subagent subagent-spawn-in-process': '工作流中的只读子会话，见 architecture.md',
    'llm-mock-server llm-replay session-snapshot': '本地模拟服务、投影比较及部分回放，见 compatibility.md',
    'tool-workflow workflow': '声明式阶段任务，见 architecture.md',
    'bash-sandbox sandbox sandbox-local sandbox-policy': '显式选择 Linux 写入隔离，见 tools.md',
    'tool-ask-user user-questions': 'SDK 提问和客户端回调，见 rpc.md',
    'plan-mode tool-todo': '只读计划、待办快照及交互确认，见 planning.md',
    'plugin-manager hmr': '受信任的本地 JAR 管理与热重载，见 plugins.md',
    'tool-workspace-dependencies': 'Cordis 插件经 Node 桥实际调用，见 plugins.md',
    'ssh': '受信任主机上预装的 Java 只读进程转接，模拟传输见 remote.md',
    'agent-instructions file-reference file-reference-local': '显式附加项目说明和工作区文件，见 context.md',
    'goal command-goal tool-goal': '本地目标状态、命令和工具，见 goals.md',
    'pwsh-local tool-pwsh': 'PowerShell 7 单次交互审批和进程管理，见 tools.md',
    'workspace': '单个物理工作目录',
}
# Only map the precise client packages exercised by the original Web profile smoke.
BRIDGED = {
    'client/ui-chat', 'client/ui-conversation', 'client/ui-session', 'client/ui-workspace',
    'client/ui-directory-picker-browse', 'client/web', 'api/session-controller',
    'api/workspace-controller', 'host/directory-picker-browse',
}
NOTES = {name: note for names, note in COVERAGE.items() for name in names.split()}


def inventory(root):
    paths = sorted((root / 'packages').glob('*/*/package.json'))
    if len(paths) != 372:
        raise ValueError(f"Expected 372 direct packages, found {len(paths)}")
    known = {p.parent.name for p in paths}
    unknown = NOTES.keys() - known
    unknown |= BRIDGED - {p.parent.relative_to(root / 'packages').as_posix() for p in paths}
    if unknown:
        raise ValueError(f"Unknown package mappings: {sorted(unknown)}")
    print('# 迁移清单\n')
    print('基准为[本仓库的工作区](../../packages/README.md)，涵盖 372 个直接工作区包。')
    print('“部分”仅表示已实现相关行为。未复用原版插件协议的独立客户端不计为已迁移的上游 UI 插件。\n')
    print('| 上游包目录 | 状态 | 可验证部分 |\n|---|---|---|')
    for file in paths:
        name = file.parent.name
        group = file.parent.parent.name
        note = NOTES.get(name)
        if f'{group}/{name}' in BRIDGED:
            note = '原版 React 与 Java 对话的浏览器测试，见 web.md'
        if (name in {'client', 'protocol', 'server'} and group != 'sdk') or (name == 'hmr' and group != 'boot'):
            note = None
        state = '部分' if note else '待迁移'
        print(f'| `{group}/{name}` | {state} | {note or "—"} |')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('upstream', type=Path)
    inventory(parser.parse_args().upstream)
