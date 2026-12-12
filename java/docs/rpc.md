# SDK 和 Agent Client Protocol

## Java 嵌入

Java 21 程序可以使用 `dsh-sdk` 中的 `HarnessSdk`。构造时传入由应用配置的 `Harness` 和工作目录。以下示例使用 `dsh-agent` 的离线模型。

```java
import io.github.zer0drv.dsh.agent.Agent;
import io.github.zer0drv.dsh.agent.DemoModel;
import io.github.zer0drv.dsh.sdk.HarnessSdk;
import io.github.zer0drv.dsh.session.Sessions;
import java.nio.file.Path;

class Example {
    public static void main(String[] args) throws Exception {
        var runtime = new Agent(new Sessions(Path.of(args[0])), new DemoModel());
        try (var sdk = new HarnessSdk(runtime, Path.of("."))) {
            var session = sdk.create();
            System.out.println(session.run("你好"));
            var next = sdk.resume(session.id());
            var answer = next.runAsync("/list", System.err::println);
            System.out.println(answer.get());
        }
    }
}
```

`runAsync` 返回的 `Future` 可以用 `cancel(true)` 请求中断。同一会话由运行时拒绝并发执行，调用方应等上一轮结束后再提交下一轮。

Java 客户端可以向 `run` 或 `runAsync` 的第三个参数传入 `Harness.TurnOptions`。配置包括当前轮次的模型、推理力度、单次模型请求的输出上限、审批函数和结构化问答函数。传入 `null` 作为输出上限时采用模型默认配置。

## 标准输入输出

构建后选择一个入口，每行收发一条 UTF-8 JSON-RPC 2.0 消息。程序只在启动工作区中运行，工作目录必须与启动目录一致。离线测试时使用 `--demo`。要调用真实模型，移除该选项并在启动环境中配置 `DEEPSEEK_API_KEY` 和可选的 `DEEPSEEK_MODEL`。

```sh
java -jar dsh-cli/target/dsh-java.jar sdk --demo
java -jar dsh-cli/target/dsh-java.jar acp --demo
```

### SDK

```jsonl
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}
{"jsonrpc":"2.0","id":2,"method":"session/query","params":{"sessionId":"demo-1","contentBlocks":[{"type":"text","text":"你好"}]}}
{"jsonrpc":"2.0","id":3,"method":"session/wait","params":{"sessionId":"demo-1"}}
```

- `session/prompt` 与 `session/query` 返回带有 `messageId` 的入队回执。后者还返回 `kind=prompt`。每个会话按顺序执行，多会话互相独立。
- 客户端用 `agent/inbox/spliced` 关联回执，通过 `session.event` 接收分片、工具调用、最终答复及终止原因，通过 `session.status` 获取运行状态。等待 `idle` 或 `session/wait` 成功后再发送 `shutdown`。
- 重启后先发送 `session/resume` 恢复已有的 `sessionId`。可通过 `session/working-directory/get` 查询工作区。`session/working-directory/set` 只接受同一工作区。
- `initialize` 可指定 `model` 和 `reasoningEffort`。模型由启动器限制，推理力度可选 `off`、`low`、`high` 或 `max`，离线演示固定使用回显模型。
- 传入 `approvalRequests: true` 启用 `approval/request`。仅返回 `{"outcome":"allowed-once"}` 才放行当前操作。写入还需在启动时显式使用 `--permission-mode workspace-write`。未答复、连接中断或无效授权均不会执行写入。
- 传入 `capabilities.userQuestions: true` 启用 `ask_user_question` 工具。客户端应在等待模型输出时继续读取请求。收到 `user-question/ask` 后按问题 ID 返回 `{"answers":[{"id":"q1","selected":[],"custom":"示例"}]}` 或 `{"cancelled":true}`。扩展通知 `session/cancel` 接收 `sessionId`，取消轮次时用 `user-question.cancelled` 通知正在等待的客户端。
- 握手中的 `maxTokens` 必须为正整数。该值应用于每一步模型请求，包括工具调用后的后续请求。可用范围还取决于模型服务。
- 当前 `sdk-minimal` 共用 `sdk` 实现。队列在内存中，完整的成功轮次由运行时落盘。事件是运行时的投影，未覆盖上游所有底层事件。暂不支持嵌入图片和原版斜杠命令路由。

### ACP v1

先发送 `initialize` 和 `session/new`，将返回的 `sessionId` 用于后续请求。

```jsonl
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}
{"jsonrpc":"2.0","id":2,"method":"session/new","params":{"mcpServers":[]}}
```

- `session/prompt` 接受由文本块组成的 `prompt` 数组。读取 `session/update` 中的文本分片与工具进度，直到请求得到 `stopReason` 或错误。
- 发送 `session/cancel` 或 `$/cancel_request` 通知取消当前轮次。每个会话同时只允许一个提示。
- `session/close` 关闭会话后可通过 `session/list` 和 `session/resume` 恢复。列表每页最多 100 条，仅列出当前工作区的非活动会话。
- 如果 `configOptions` 返回可用选项，可通过 `session/set_config_option` 设置 `model` 或 `reasoning_effort`。使用返回的原始选项值。变更在该会话下一次提示时生效，重新打开会话时恢复启动默认值。
- 工作区写权限需在启动时显式开启。客户端收到 `session/request_permission` 后，可通过 `{"outcome":{"outcome":"selected","optionId":"allow-once"}}` 授权单次操作。拒绝、取消或无效回复均不会授予权限。暂不支持非文本输入及每会话 MCP 服务。

## 上游客户端互操作测试

`dsh-sdk/src/main/node/dsh.mjs` 可直接作为 TypeScript 的 `dshBin` 或 POSIX Python 的 `dsh_bin`。该启动器需要 Node.js，默认使用本仓库构建出的 JAR。可通过 `DSH_JAVA_JAR` 指定其他位置。存储优先使用 `DSH_JAVA_HOME`，否则在客户端指定的 `DSH_HOME` 下使用 `java` 子目录。启动器不支持原版 YAML 补丁。

通过启动器使用写入功能时，显式设置 `DSH_JAVA_PERMISSION_MODE=workspace-write`，同时启用客户端审批回调。默认权限为只读。

在仓库的 `java/` 目录执行。需要上游 Python SDK 的依赖、已编译的 TypeScript 客户端及 ACP 客户端依赖。测试使用临时目录、离线模型或本机模拟的 Messages 服务，验证提示、工具事件、进程重启、续聊、问答与审批。

```sh
UPSTREAM="$(cd .. && pwd)"
PYTHONPATH="$UPSTREAM/python/sdk/src" python dsh-sdk/src/test/clients/upstream.py
PYTHONPATH="$UPSTREAM/python/sdk/src" python dsh-sdk/src/test/clients/question.py
node dsh-sdk/src/test/clients/upstream.mjs "$UPSTREAM/packages/sdk/client/lib/index.js"
ACP="$UPSTREAM/packages/acp/acp/node_modules/@agentclientprotocol/sdk/dist/acp.js"
node dsh-acp/src/test/clients/upstream.mjs "$ACP"
node dsh-acp/src/test/clients/permissions.mjs "$ACP"
```
