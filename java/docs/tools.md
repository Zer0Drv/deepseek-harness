# 工作区工具与权限 / Workspace tools

Java 运行时按轮次创建工具集合。默认只读。只向模型提供你愿意发送给模型服务的目录和内容。工具列表里的权限仅约束内置工具，外部插件和 MCP 进程拥有各自的系统权限。

| 权限模式 | 内置工具 | 注意事项 |
| --- | --- | --- |
| `read-only` | `list`, `read`, `glob`, `grep` | 允许读取工作区文件。 |
| `workspace-write` | 以上工具及 `write`, `edit`, `apply_patch`, `str_replace_editor` | 启用后，模型可在工作区内直接修改文件。 |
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
| `str_replace_editor` | `command`, `path`, `view_range?`, `file_text?`, `old_str?`, `new_str?`, `insert_line?` | Alternate editor in writable modes. Shares read observations with the other file tools. |
| `bash` | `command`, `description`, `workdir?`, `timeoutMs?` | Approve each command separately. Only one-shot mode accepts `workdir`. |

File tools work under the physical workspace root in all three modes. Text files are limited to 2 MiB. Search skips links, unreadable files and protected paths. It stops at 200 matches, its output limit, 50,000 visits, a 128 MiB scan budget or the 10-second traversal deadline. Search results do not count as reads for editing.

Before replacing, moving or deleting an existing file, call `read` on it during the same turn. The registry records a SHA-256 digest and rejects changes if the file contents differ at write time. Read the file again to review a newer version. New files and successful updates become observed automatically.

For `str_replace_editor`, use `view` to inspect a file or directory. An optional `view_range` selects inclusive lines, starting at 1. Use -1 for the last line. Use `create` with `file_text` for new files only. Use `str_replace` for a unique literal `old_str`, omitting `new_str` to remove that text. Use `insert` to add `new_str` after `insert_line`, passing 0 to prepend.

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

## Bash 与 Linux 文件写入限制 / Bash write isolation

默认没有命令执行权限。命令行仅在使用 `headless`、`--permission-mode danger-full-access`、`--approval-policy ask`（默认值）和交互式控制台且未指定 `--json` 时提供 Bash 工具。必须逐次审核命令并输入 `yes`。启用沙箱或持久模式都不会省略审批。文件写入工具仍按上表执行，无需 Bash 审批。

```bash
java -jar /path/to/dsh-java.jar headless --permission-mode danger-full-access \
  --shell-sandbox bwrap --persistent-shell "用 Bash 查看当前目录并运行本地测试"
```

The default `--shell-sandbox off` runs approved commands with the host user's permissions. A native option selects one Linux launcher. Every shell startup requires a successful probe. Unsupported platforms, invalid launcher paths, failed probes or unavailable kernel features prevent that startup. The tool never retries the command without confinement. A launcher must live outside the writable workspace. Install it from a trusted source and protect the executable and its parent directories from modification.

| Option | Host requirements | Filesystem policy |
| --- | --- | --- |
| `--shell-sandbox bwrap` | Linux, `/usr/bin/bwrap`, `/usr/bin/true`, and permission to create the required namespaces and mounts | Read-only host root, writable project tree, private temporary directory and device and process mounts. |
| `--shell-sandbox landlock:/absolute/path/to/landlock-run` | Linux and the upstream native launcher reporting full enforcement from `--probe` | Host root readable and executable, write grants for the project and `/dev/null`. Host `/tmp` receives no separate write grant. |

These profiles limit filesystem writes. Commands retain host read access and network connectivity. They can see files that the Java file tools hide. They may modify sensitive project files such as Git metadata. The flags do not restrict plugins, language servers, MCP processes or other host services. Use a disposable workspace, keep credentials out of reach and approve only commands you understand.

The launcher clears the inherited environment, sets a minimal PATH and locale, and captures up to 51,200 bytes of combined output. The default command deadline is 30 seconds, with a maximum of 120 seconds. Timeout or interruption stops the command and attempts to stop visible descendants. Detached processes may survive. Effects from completed writes persist.

### Persistent mode

`--persistent-shell` keeps a single Bash process for one agent turn. An approved `cd`, function definition or exported variable affects later commands. Review all previous commands when approving new steps. A denied command leaves the process unchanged. Exit, timeout, cancellation and transport errors discard the process. The next command starts at the initial workspace root. The shell closes when the turn ends. There is no interactive terminal, background job manager or persistent state across separate user prompts.

### Local verification

Run the built-in tests with `./mvnw -pl dsh-tools -am test`. Unix link and Bash tests require a suitable host. Use the following opt-in Linux integration check from the Java project directory on a host that supports Bubblewrap. It verifies workspace writes and refusal of external writes from the command itself, symbolic links and child processes in both shell modes.

```bash
./mvnw -pl dsh-tools -am -Dtest=NativeSandboxIT -Dsurefire.failIfNoSpecifiedTests=false test
```

Pass `-Ddsh.test.sandbox=landlock:/absolute/path/to/landlock-run` to test the upstream launcher instead. If the host specifically lacks the requested kernel capability, add `-Ddsh.test.refusal=true` to verify the launcher refuses to run the approved command. The refusal test requires an installed launcher.

## 可选语言服务器 / Language Server Protocol

在 `headless` 命令中用 `--lsp-command` 传入受信任的本地程序及参数，格式为 JSON 字符串数组。下面的例子假设当前目录是 C++ 项目，且已将 clangd 安装到指定路径。

```bash
java -jar /path/to/dsh-java.jar headless \
  --lsp-command '["/usr/bin/clangd","--background-index=false"]' \
  "使用 lsp 查找 main.cpp 第 8 行第 12 列的定义"
```

**只启用可信程序。** Java 客户端仅发起导航和诊断查询，会拒绝服务器请求的工作区编辑。服务器进程本身具有宿主用户的权限，可能读取目录中的配置或写入索引。内置工具的只读模式无法限制独立进程。

The optional `lsp` tool accepts a workspace `file_path` and one of the operations below. Supply positive, one-based UTF-16 `line` and `character` values for cursor operations. Document symbol and diagnostic requests need only the file.

| Operation | LSP method |
| --- | --- |
| `goToDefinition` | `textDocument/definition` |
| `goToImplementation` | `textDocument/implementation` |
| `findReferences` | `textDocument/references` with the declaration included |
| `hover` | `textDocument/hover` |
| `documentSymbol` | `textDocument/documentSymbol` |
| `diagnostics` | `textDocument/diagnostic` with a full report, or `textDocument/publishDiagnostics` for servers without pull support |

诊断调用示例为 `{"operation":"diagnostics","file_path":"src/main.cpp"}`。客户端只接受所查询文件的推送诊断。对于仅支持推送的服务器，每次诊断查询使用新连接，避免沿用上次打开文件时的旧报告。未收到报告会超时，不能据此判定源文件没有问题。

Use an absolute executable path. No shell is involved. The child starts in the selected workspace with a minimal PATH and locale. Use a wrapper you control if the server requires additional environment configuration.

The client opens a single stdio connection on first use. It requires UTF-16 positions and document open/close support, then opens and closes the current on-disk document for each query. It omits excluded and nonlocal locations and limits output to 100 items and 16,000 UTF-16 code units. A stalled query times out in 60 seconds. Interruption or a failed transport stops the server so a later call can reconnect. Each server process is trusted with the supplied source text. There is no automatic project discovery, language-server installation or compiler download.

## 可选 PowerShell 7 / PowerShell 7

`headless --powershell` 显式注册 `pwsh` 工具，要求 `--permission-mode danger-full-access` 和逐次交互审批。仅启用可信的系统安装。每个命令独立运行，不保留上次命令的变量和目录。命令可以读取宿主文件和访问网络，默认没有写入隔离。

```bash
java -jar /path/to/dsh-java.jar headless --powershell --permission-mode danger-full-access \
  "用 PowerShell 显示当前项目的顶层目录"
```

The host searches for PowerShell 7 under `C:\Program Files\PowerShell\7` on Windows or in `/usr/bin`, `/usr/local/bin`, `/opt/microsoft/powershell/7` and `/opt/homebrew/bin` on Unix. The executable must live outside the project. Each approved call runs `pwsh -NoLogo -NoProfile -NonInteractive -Command` with a minimal environment. The launcher leaves PowerShell execution policy unchanged. The runtime may need writable cache directories. Install and initialize it from a trusted host account before enabling it.

The model supplies `description`, `command`, optional workspace-relative `workdir`, and optional `timeoutMs` from 1 to 120000. Calls default to 30 seconds. Output includes the exit status and the first 51,200 bytes of combined stdout and stderr. The same `--shell-sandbox` choices apply as for Bash, including the Linux-only probe requirement. An unavailable requested sandbox prevents execution. Persistent Bash settings never change PowerShell process lifetime.
