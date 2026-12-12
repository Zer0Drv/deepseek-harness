# 会话目标

目标描述一项跨轮次的完成条件。每个工作区的每个会话有一个当前目标。它和 [待办清单](planning.md) 分开保存。更新目标不会启动后台任务、自动重复执行或提高工具权限。

## 命令行

在原工作区使用同一个数据目录和已有会话 ID。把示例中的 `SESSION_ID` 换成实际值。直接目标命令只改动本地状态，不请求模型。

```sh
java -jar dsh-cli/target/dsh-java.jar goal --session-id SESSION_ID "验证导入结果"
java -jar dsh-cli/target/dsh-java.jar goal --session-id SESSION_ID
java -jar dsh-cli/target/dsh-java.jar goal --session-id SESSION_ID edit "验证导入结果并检查错误日志"
java -jar dsh-cli/target/dsh-java.jar goal --session-id SESSION_ID pause
java -jar dsh-cli/target/dsh-java.jar goal --session-id SESSION_ID resume
```

使用 `clear` 清除当前目标。进行中的目标只能编辑或清除。完成后可创建带有新 ID 的目标。`pause`、`resume` 和 `clear` 只有单独出现时才是控制命令。

在需要模型读写目标时显式传入 `--goals`。

```sh
java -jar dsh-cli/target/dsh-java.jar headless --goals --session-id SESSION_ID \
  "读取当前目标，进行本次验证并汇报进度"
```

## 工具约定

| 工具 | 参数 |
| --- | --- |
| `get_goal` | `{}` 返回当前目标，缺省为 `{"goal":null}` |
| `create_goal` | 非空 `objective`，可选正整数 `max_goal_rounds`，默认值 256 |
| `update_goal` | `goal_id`、`revision` 和 `action`，按动作携带附加字段 |

调用 `update_goal` 前要读取当前的 `goal.id` 和 `goal.revision`。每次变更都会递增版本。遇到版本冲突时先重新读取，核对用户意图后再提交。

* `edit` 需要新的 `objective` 或 `max_goal_rounds`，不会改变阶段。
* `pause` 暂停活动目标，暂停后只能由用户直接执行恢复命令。
* `blocked` 需要具体的 `blocked_reason`，只适用于活动目标。
* `resume` 将受阻目标恢复为活动状态，并清除阻塞原因。
* `complete` 标记非完成目标已完成。

Java 调用方在验证会话归属后，创建 `new Goals(home, cwd, sessionId)`，通过 `tools()` 注册工具，使用 `command("/goal ...")` 处理用户指令。不要把模型生成的内容直接传给 `command`，这会绕开模型工具的人工恢复限制。

## 范围

JSON 快照保存在应用数据目录的 `goals` 子目录。路径由工作区真实路径和会话 ID 的摘要确定。尚未同步上游 `goal/change` 日志、分叉会话或自动续轮驱动。轮数上限作为兼容字段保留，`roundsStarted` 始终为 0，`activation` 始终为 `disarmed`。
