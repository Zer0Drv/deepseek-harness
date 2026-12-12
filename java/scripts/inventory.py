"""Inventory direct packages from the pinned, separately checked out source tree."""
import argparse
from pathlib import Path

BASE = "ce7073d51254c26cd63b22a60835b8f948deb447"
# A mapping lists related, tested behavior. A row never asserts complete API compatibility.
COVERAGE = {
    'acp': 'ACP stdio 会话与取消，见 rpc.md',
    'attachment attachment-local': '当前轮图片输入，见 attachments.md',
    'cmdline headless sdk-app acp-app web-app': 'Java 启动器及相应入口，见 README',
    'sdk-minimal': '沿用 sdk 实现，尚未单独配置最小插件集合',
    'compaction-basic compaction': '按字符限制裁掉完整旧轮次，尚无自动摘要',
    'agent-default-model agent-loop agent scope session system-prompt tool-executor-native tools': '单轮执行、按轮工具注册与模型适配，见 architecture.md',
    'fs fs-local fs-patch tool-fs tool-fs-search tool-str-replace-editor': '工作区内读写、搜索和补丁，见 tools.md',
    'timeout-policy': '模型、命令、LSP 和 MCP 分别设置超时',
    'frontend-static webserver': '本地 HTTP 服务与静态资源，见 web.md',
    'permission-presets user-approval': 'CLI 预设与交互式 Bash 单次审批，见 tools.md',
    'jobs jobs-local schedule': '手动启动到期任务，见 jobs.md',
    'llm llm-deepseek llm-deepseek-api-key llm-retry': 'Messages 流式 API，见 llm.md',
    'lsp lsp-stdio tool-lsp': '本地 stdio 查询，见 tools.md',
    'mcp-client': 'stdio 工具发现与调用，见 plugins.md',
    'client protocol server': 'SDK 交互子集与双客户端互操作，见 rpc.md',
    'session-format session-format-catalog session-persistence session-persistence-jsonl session-projection session-title session-title-first-prompt-llm working-directory': '内容投影与会话元数据，见 sessions.md',
    'session-log-export session-query session-query-sqlite': '导出、列表与按标识恢复，见 sessions.md',
    'bash-local shell tool-bash subprocess subprocess-local': '前台命令进程及其回收，见 tools.md',
    'skill skill-filesystem tool-skill': '启动时加载本地技能，见 plugins.md',
    'storage storage-sqlite': 'Java 私有 SQLite 会话表，见 sessions.md',
    'subagent subagent-spawn-in-process': '工作流中的只读子会话，见 architecture.md',
    'llm-mock-server llm-replay session-snapshot': '本地模拟服务、投影比较及部分回放，见 compatibility.md',
    'tool-workflow workflow': '声明式阶段任务，见 architecture.md',
    'workspace': '单个物理工作目录',
}
NOTES = {name: note for names, note in COVERAGE.items() for name in names.split()}


def inventory(root):
    paths = sorted((root / 'packages').glob('*/*/package.json'))
    if len(paths) != 372:
        raise ValueError(f"Expected 372 direct packages, found {len(paths)}")
    print('# 迁移清单\n')
    print(f'基准提交 [{BASE[:10]}](https://github.com/Zer0Drv/deepseek-harness/tree/{BASE})，涵盖 372 个直接工作区包。')
    print('“部分”仅表示已实现相关行为。未复用原版插件协议的独立客户端不计为已迁移的上游 UI 插件。\n')
    print('| 上游包目录 | 状态 | 可验证部分 |\n|---|---|---|')
    for file in paths:
        name = file.parent.name
        group = file.parent.parent.name
        note = NOTES.get(name)
        if name in {'client', 'protocol', 'server'} and group != 'sdk':
            note = None
        state = '部分' if note else '待迁移'
        print(f'| `{group}/{name}` | {state} | {note or "—"} |')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('upstream', type=Path)
    inventory(parser.parse_args().upstream)
