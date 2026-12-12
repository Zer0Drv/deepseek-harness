# 模型与服务商

DSH Java 的核心通过 `Model.complete` 发起一个模型步骤。模型可以直接回答，也可以请求执行工具。智能体负责校验权限、运行工具，并向下一步请求添加工具结果。

## 选择服务

启动前通过进程环境注入服务商对应的密钥。不要把密钥写入提示词、命令行参数或项目文件。

| 服务 | `--provider` | 密钥变量 | 根地址变量和默认值 | 模型变量和默认值 |
| --- | --- | --- | --- | --- |
| DeepSeek Messages | `deepseek` | `DEEPSEEK_API_KEY` | `DEEPSEEK_BASE_URL` → `https://api.deepseek.com/anthropic` | `DEEPSEEK_MODEL` → `deepseek-flash` |
| OpenAI Chat Completions 及兼容网关 | `openai` | `OPENAI_API_KEY` | `OPENAI_BASE_URL` → `https://api.openai.com/v1` | `OPENAI_MODEL` → `gpt-4o-mini` |

`--provider` 优先于环境变量 `DSH_PROVIDER`，默认选择 `deepseek`。`--model` 优先于当前服务商的模型变量。选择某个服务时只会读取该服务的地址、密钥和模型。不会在不同提供商之间自动切换。加上 `--demo` 可跳过远程模型，使用离线演示模式。

```sh
JAR=dsh-cli/target/dsh-java.jar
java -jar "$JAR" headless --provider deepseek --effort high "说明项目入口"
java -jar "$JAR" headless --provider openai --model gpt-4o-mini --json "列出项目结构"
```

真实模型请求将发送当前提示、可用工具定义和相关会话历史，可能产生费用。选择自定义网关时请确认目标地址可信。根地址应使用 HTTPS，不能包含用户信息、查询参数或片段。仅本地测试时使用明文 HTTP。适配器不会跟随重定向。

若已运行支持 SSE 和函数调用的本地 Chat Completions 服务，可按以下方式指定模型。在子 Shell 中清除原有密钥，避免将其发送给本地服务。将 `local-model` 换成已部署的模型名。

```sh
(
  unset OPENAI_API_KEY
  export DSH_PROVIDER=openai
  export OPENAI_BASE_URL=http://127.0.0.1:8000/v1
  export OPENAI_MODEL=local-model
  java -jar "$JAR" headless --json "阅读 README"
)
```

## 恢复会话

从 `--json` 输出的第一条 `session` 事件取出 `sessionId`。在同一工作目录、使用同一存储目录续聊，指定期望的服务商与模型。

```sh
java -jar "$JAR" headless --provider openai --session-id "$SESSION_ID" "继续"
```

切换服务商会将本次请求使用的历史消息和工具结果发给新服务商，请先确认允许共享这些数据。适配器使用请求副本转换历史。Chat Completions 路线会省略 DeepSeek 的私有推理与签名，保留普通文本、调用 ID、参数和结果，不改写原会话。

## Java 调用

```java
import io.github.zer0drv.dsh.llm.Providers;
import static io.github.zer0drv.dsh.core.Json.MAPPER;

var model = Providers.select("openai", null, "high");
var messages = MAPPER.createArrayNode();
messages.addObject().put("role", "user").put("content", "用一句话介绍虚拟线程。");
var blocks = model.complete("请用中文回答。", messages,
        MAPPER.createArrayNode(), System.out::print);
```

两个适配器共用 Messages 格式的输入和输出。工具声明包含 `name`、`description`、`input_schema`。工具结果须紧跟相应调用。只有流完整结束、工具输入解析为有效 JSON 对象后，调用方才能获得返回的内容块。

- **DeepSeek** 使用 `x-api-key`，在根地址下请求 `/v1/messages`。已有 `/v1` 后缀时复用。默认推理强度为 `high`，可通过 `--effort` 选择 `off`、`low`、`high` 或 `max`。默认单次输出上限为 256000 个 token。支持文本、推理、签名、工具调用、内联图片、已有文件引用及工具变更块。
- **Chat Completions** 使用 Bearer 密钥，在根地址下请求 `/chat/completions`。仅指定主机时会补上 `/v1`，自定义路径则完整保留。支持流式文本、内联图片、多个交错的函数调用、工具结果和可选的用量尾帧。服务须返回 `finish_reason` 和 `[DONE]`。此路线不发送 DeepSeek 的 `--effort` 参数，不将供应商特有的推理增量显示给用户。

调用 `model.complete(system, messages, tools, onText, maxTokens)` 可单独限制本次请求的输出。正整数将作为 DeepSeek 的 `max_tokens` 或 Chat Completions 的 `max_completion_tokens` 发送。部分旧版网关不支持后者。传 0 或省略参数时保留默认行为。负数在请求前即被拒绝。自定义模型如果未实现带上限的重载，传入正数时会抛出 `UnsupportedOperationException`。

## 故障与验证

连接超时为 20 秒，响应头等待上限和流空闲上限各为 5 分钟。中断调用线程可取消请求。对于 HTTP 408、429、5xx、连接中断或空响应等可恢复错误，最多尝试 3 次。服务要求等待超过 60 秒时直接返回错误。任何文本增量送达后都不会自动重试，避免内容重复。输出达到上限、中途断流或工具参数格式错误都会让当前步骤失败。

在 Java 工程根目录运行 `./mvnw -pl dsh-llm -am test`。测试用本机随机端口模拟两个服务，覆盖流式文本、签名、工具调用、图片编码、凭据保护、重试、超时与取消。无需真实密钥。

当前网关实现覆盖 Chat Completions 协议。尚未支持 OpenAI Responses API、第三方专用签名回放、自动文件上传、账号授权、完整 pi-ai 目录发现和计费统计。
