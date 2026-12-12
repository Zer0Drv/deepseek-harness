# DeepSeek Messages 适配器

`dsh-llm` 使用 JDK 21 HttpClient 实现 `Model`。应用调用一次 `complete` 就发起一个模型步骤。智能体负责执行工具，把结果写入下一步的历史。

## Java 用法

运行以下示例需要在进程环境中配置 `DEEPSEEK_API_KEY`。默认请求会将提示词和消息历史发送到 DeepSeek，可能产生费用。请仅向可信服务发送请求。

```java
import io.github.zer0drv.dsh.llm.DeepSeek;
import static io.github.zer0drv.dsh.core.Json.MAPPER;

var model = new DeepSeek(System.getenv("DEEPSEEK_BASE_URL"),
        System.getenv("DEEPSEEK_API_KEY"), "deepseek-flash", "high");
var messages = MAPPER.createArrayNode();
messages.addObject().put("role", "user").put("content", "用一句话介绍虚拟线程。");
var blocks = model.complete("请用中文回答。", messages,
        MAPPER.createArrayNode(), System.out::print);
```

- 默认根地址为 `https://api.deepseek.com/anthropic`，调用 `/v1/messages`。如果根地址已包含末尾的 `/v1`，适配器会复用它。配置地址时不要携带账号、密码、查询参数或片段。仅在本机测试时使用明文 HTTP。
- API 密钥通过 `x-api-key` 发送。适配器拒绝重定向，错误信息省略服务端返回的原始响应及密钥。自定义地址会收到显式传入的密钥，使用本地模拟服务时请传 `null`。
- 默认模型为 `deepseek-flash`。三参数构造方法将推理强度设为 `high`，第四个参数可指定 `off`、`low`、`high` 或 `max`。单次请求输出上限为 256000 个 token，兼容服务需支持该限制。
- 文本增量经回调传递，完整结果包含按启动顺序排列的 `text`、`thinking` 和 `tool_use` 块。推理签名随内容块保留。工具声明采用 `input_schema`，工具结果必须紧跟对应调用。工具参数在完整流结束且校验通过后才能交付给调用方执行。

## 故障与取消

连接超时为 20 秒，响应头等待上限和流空闲上限各为 5 分钟。中断调用线程可以取消请求。对于 HTTP 408、429、5xx、连接中断或空响应等可恢复错误，最多尝试 3 次。服务要求等待超过 60 秒时直接返回错误。任何文本增量送达后都不会自动重试，避免内容重复。输出达到上限、中途断流或工具参数格式错误都会让当前步骤失败。

## 验证与边界

在项目根目录运行 `./mvnw -pl dsh-llm -am test`。测试用本机随机端口模拟 Messages 服务，覆盖流式文本、签名、工具调用、兼容头、重试、凭据保护、超时与取消。不会连接真实模型。

当前适配器支持直接传入的图片内容块、已有文件引用和工具变更块。自动上传文件、过期文件刷新、账号授权、模型目录发现和计费统计尚未迁移。
