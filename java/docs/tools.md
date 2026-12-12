# 工作区工具与权限 / Workspace tools

Java 运行时按轮次创建工具集合。默认只读。只向模型提供你愿意发送给模型服务的目录和内容。工具列表里的权限仅约束内置工具，外部插件和 MCP 进程拥有各自的系统权限。

| 权限模式 | 内置工具 | 注意事项 |
| --- | --- | --- |
| `read-only` | `list`, `read`, `glob`, `grep` | 允许读取工作区文件。 |
| `workspace-write` | 以上工具及 `write`, `edit`, `apply_patch` | 启用后，模型可在工作区内直接修改文件。 |
| `danger-full-access` | 以上工具及有条件的 `bash` | 仅当主机提供审批回调且存在可执行的 `/bin/bash` 时提供命令工具。每次执行都需要明确批准。 |

**请在隔离的开发目录或容器中运行。** 文件工具检查工作区边界、父目录跳转、符号链接、常见敏感名称和 Unix 硬链接。它们没有内核级隔离，不能应对其他进程在检查与操作之间替换目录的情况。请勿把密钥存储在工作区。即使只读模式也会把选定的内容发给模型。

## Model-facing contract

Each Java `Tool` publishes its JSON input schema. The names below follow the upstream text tool conventions. A registry holds read observations for one agent turn. Failed calls throw an exception and the agent supplies a tool error to the model.

| Tool | Input fields | Behavior |
| --- | --- | --- |
| `list` | `path?` | Up to 200 immediate directory entries. |
| `glob` | `pattern`, `path?` | File names or directory-relative paths. Supports `*`, `**`, `?` and `{a,b}`. |
| `grep` | `pattern`, `include?`, `path?` | RE2 expressions on individual UTF-8 lines, optionally filtered by glob. |
| `read` | `file_path`, `offset?`, `limit?` | One-based line numbers. Maximum 2,000 lines per window, with long lines clipped. |
| `write` | `file_path`, `content` | Create missing directories and a file, or replace an observed file. |
| `edit` | `file_path`, `old_string`, `new_string`, `replace_all?` | Literal replacement. The default requires a unique match. |
| `apply_patch` | `input` | Add, update, move and delete text files. See the example below. |
| `bash` | `command`, `description`, `workdir?`, `timeoutMs?` | Foreground execution with one-time approval of the exact command and working directory. |

File tools work under the physical workspace root in all three modes. Text files are limited to 2 MiB. Search skips links, unreadable files and protected paths. It stops at 200 matches, its output limit, 50,000 visits, a 128 MiB scan budget or the 10-second traversal deadline. Search results do not count as reads for editing.

Before replacing, moving or deleting an existing file, call `read` on it during the same turn. The registry records a SHA-256 digest and rejects changes if the file contents differ at write time. Read the file again to review a newer version. New files and successful updates become observed automatically.

## Patch example

The `input` field holds one complete patch. Start each update hunk with `@@`. Prefix context lines with one space and changed lines with `-` or `+`. Include enough context for a unique match.

```diff
*** Begin Patch
*** Add File: docs/example.txt
+Sample text
*** Update File: README.md
@@
 # Project
-Old title
+New title
*** End Patch
```

The parser validates up to 32 operations before starting the first change. Each file replacement uses an atomic move. A move between names writes the destination then deletes the source. The batch can have partial effects if interrupted or if the filesystem fails. Inspect the working tree before retrying.

## Shell boundaries

An approved Bash command runs with the host user's privileges. It may access files outside the workspace, read credentials available on disk, start other processes or use network connections. The approval callback must be trusted. Display the supplied request including the actual command and working directory. Refuse commands you cannot evaluate.

The launcher clears the inherited environment, sets a minimal PATH and locale, closes stdin, and captures up to 51,200 bytes of combined output. The default deadline is 30 seconds with a maximum of 120 seconds. Timeout or interruption attempts to stop the command and visible descendants. Detached processes may survive. There is no OS sandbox or background job manager in this adapter.

Run the built-in tool tests with `./mvnw -pl dsh-tools -am test`. Unix link and Bash tests require a suitable host.

## 可选语言服务器 / Language Server Protocol

在 `headless` 命令中用 `--lsp-command` 传入受信任的本地程序及参数，格式为 JSON 字符串数组。下面的例子假设当前目录是 C++ 项目，且已将 clangd 安装到指定路径。

```bash
java -jar /path/to/dsh-java.jar headless \
  --lsp-command '["/usr/bin/clangd","--background-index=false"]' \
  "使用 lsp 查找 main.cpp 第 8 行第 12 列的定义"
```

**只启用可信程序。** Java 客户端仅发起导航查询，会拒绝服务器请求的工作区编辑。服务器进程本身具有宿主用户的权限，可能读取目录中的配置或写入索引。内置工具的只读模式无法限制独立进程。

The optional `lsp` tool accepts a workspace `file_path` and one of the operations below. Supply positive, one-based UTF-16 `line` and `character` values for cursor operations. A document symbol request needs only the file.

| Operation | LSP method |
| --- | --- |
| `goToDefinition` | `textDocument/definition` |
| `goToImplementation` | `textDocument/implementation` |
| `findReferences` | `textDocument/references` with the declaration included |
| `hover` | `textDocument/hover` |
| `documentSymbol` | `textDocument/documentSymbol` |

Use an absolute executable path. No shell is involved. The child starts in the selected workspace with a minimal PATH and locale. Use a wrapper you control if the server requires additional environment configuration.

The client opens a single stdio connection on first use. It requires UTF-16 positions and document open/close support, then opens and closes the current on-disk document for each query. It omits excluded and nonlocal locations and limits output to 100 items and 16,000 UTF-16 code units. A stalled query times out in 60 seconds. Interruption or a failed transport stops the server so a later call can reconnect. Each server process is trusted with the supplied source text. There is no automatic project discovery, language-server installation or compiler download.
