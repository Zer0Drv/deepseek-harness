# 本地任务队列

`jobs submit` 保存一次性任务。运行 `jobs work` 或 `jobs worker` 会创建会话并请求模型。提交和查看任务不会启动常驻进程，`--at` 设置最早执行时间，不会唤醒进程。

## 离线试用

在临时目录中指定独立的 `--home` 和已有工作目录，避免读写日常使用的队列。

```sh
JAR=dsh-cli/target/dsh-java.jar
STATE=$(mktemp -d)
java -jar "$JAR" jobs submit --home "$STATE" "/list"
java -jar "$JAR" jobs work --home "$STATE" --demo
java -jar "$JAR" jobs list --home "$STATE"
```

以下命令保存一条将来才可运行的任务，接着通过提交时得到的 ID 取消它。

```sh
id=$(java -jar "$JAR" jobs submit --home "$STATE" --at 2035-08-01T09:00:00Z "总结项目结构")
java -jar "$JAR" jobs cancel --home "$STATE" "$id"
```

`jobs work` 使用本次执行命令的模型、配置和只读工具。省略 `--demo` 会使用已配置的真实模型，可能产生费用。每项任务创建独立会话。按到期时间先后顺序执行本次启动时已到期的任务，输出尝试执行的任务数。执行期间提交的任务留待下次运行。同一队列只允许一个执行进程，其他进程尝试执行时返回 0。

## 持续执行、等待与日志

在一个终端执行 `java -jar "$JAR" jobs worker --home "$STATE" --demo --poll-ms 1000`。进程会反复处理到期任务，批次间默认等待 1000 毫秒，直到进程被中断。另一个终端应使用相同的工作目录与存储路径。

```sh
id=$(java -jar "$JAR" jobs submit --home "$STATE" "/list")
java -jar "$JAR" jobs status "$id" --home "$STATE"
java -jar "$JAR" jobs await "$id" --timeout-ms 30000 --home "$STATE"
java -jar "$JAR" jobs log "$id" --home "$STATE"
```

`await` 默认最多等待 30 秒，超时会返回最新状态，任务继续执行。检查输出的 `status` 字段判断是否已结束。`log` 返回持久化的状态变更记录，包括从零开始的序号、毫秒时间、状态、会话 ID 和结果摘要。日志不保存原始工具输出。旧版队列仅能从迁移时的状态开始记录。

## 状态与恢复

`jobs list` 输出 JSON 数组。每条记录包含任务 ID、提示词、最早运行时间、状态、会话 ID 和结果摘要。会话 ID 及结果在生成之前为 `null`。

| 状态 | 含义 |
| --- | --- |
| `queued` | 等待执行，此时可取消 |
| `running` | 已领取，可请求取消 |
| `cancelling` | 进程已收到取消请求，等待运行中的任务响应中断 |
| `completed` | 顺利完成，保留回答前 512 个 Unicode 码点 |
| `failed` | 调用失败，结果记录异常类型，继续执行其余任务 |
| `cancelled` | 已取消 |
| `interrupted` | 执行中断。检查会话后再决定是否重新提交 |

对运行中任务发出 `jobs cancel` 后，执行进程通过共享队列读取请求并中断任务。取消是协作式的，无法撤销已产生的费用或文件更改。若任务在收到中断前已经完成，仍会保留实际结果。

执行前会先将任务状态写入临时文件并原子替换队列。进程异常退出后，下一次 `jobs work` 会将遗留的运行中任务标记为 `interrupted`。由于上一次执行可能已产生费用或完成部分操作，队列不会自动重试已领取的任务。损坏的队列会报错并保留原文件。

## 存储与限制

- 使用物理工作目录确定队列，切换目录请在每条命令上使用同一 `--cwd`。任务存放在 `--home` 目录下的 `jobs` 子目录中。默认使用 `DSH_JAVA_HOME` 或 `~/.dsh-java`。
- 提示词和结果以明文在本地保存。请使用本人独享、无符号链接且支持文件锁和原子替换的本地存储路径，避免放在项目仓库内。
- 每个工作区最多保留 128 条任务，单条提示词上限为 16384 个 UTF-8 字节。队列满时，提交新任务会淘汰最早提交的已结束任务。若全部任务仍在等待或执行中，提交会失败。淘汰任务记录不会删除独立的会话历史。
