# 本地计划与待办

`dsh-plugin` 提供可选的 `Planning` 工具组。调用方显式注册后，模型可以更新待办并提交 Markdown 计划供用户审阅。命令行的计划模式只允许读取工作区、更新待办和提交计划。启用写入权限、外部工具或委派时会拒绝执行，批准计划也不会在本轮中提升权限。Java 嵌入方需要自行限制工作区写入和外部扩展。

## 命令行

使用 `headless --planning` 启用待办。用户通过 `--plan-mode on` 进入计划模式，通过交互式审阅批准计划或显式传入 `--plan-mode off` 退出。使用同一工作区、数据目录和会话 ID 继续操作。无人值守的 JSON 模式不会代替你批准计划。

```sh
java -jar dsh-cli/target/dsh-java.jar headless --planning "用待办记录验证步骤"
java -jar dsh-cli/target/dsh-java.jar headless --plan-mode on "评估迁移范围并提交计划"
```

## Java 接口

先在当前工作区创建或验证会话，并使用相同的会话标识和应用数据目录。

```java
var planning = new Planning(home, cwd, sessionId, plan -> {
    var console = System.console();
    if (console == null) return false;
    console.printf("%s%n", plan);
    return "yes".equals(console.readLine("Approve this plan? Type yes to continue. "));
});
planning.setActive(true); // 仅在用户要求进入计划模式时调用
extensions.addAll(planning.tools());
```

每次恢复会话时重新创建 `Planning`。用 `active()` 读取现有状态，用户主动退出时调用 `setActive(false)`。没有交互式审阅渠道时传入 `null`，计划不会自动批准。

| 工具 | 输入与行为 |
| --- | --- |
| `todo_write` | 传入完整的 `todos` 数组，原子替换旧清单。空数组清空待办。 |
| `todo_read` | 传入 `{}`，读取待办、各状态计数、计划模式和最近提交的计划。 |
| `exit_plan_mode` | 只在计划模式下注册。传入以一级标题开头的 Markdown 字符串 `plan`，明确批准后退出。 |

例如，用以下参数更新待办。

```json
{
  "todos": [
    {"content": "复现问题", "status": "completed"},
    {"content": "核实影响范围", "status": "in_progress"},
    {"content": "验证修改", "status": "pending"}
  ]
}
```

每次最多提交 100 项，文本去除首尾空白后必须非空且不重复。每项最多 1024 个 UTF-16 代码单元，同时最多一个 `in_progress`。计划正文最多 32768 个 UTF-16 代码单元。审阅期间状态变化会使审批失效，要求再次提交。

## 保存与兼容性

清单与计划以 JSON 快照保存在应用数据目录的 `planning` 子目录。文件名由工作区真实路径和会话标识的 SHA-256 摘要生成。会话间不共享数据。请选择可信的私有数据目录，避免将计划、待办或会话提交到代码仓库。

此实现跨轮次保留清单，未复用上游 `plan/mode`、`todo/write` 会话投影。当前不支持通过原版日志导出这些快照，也未接入原版 Web 的 `/plan` 审阅界面。
