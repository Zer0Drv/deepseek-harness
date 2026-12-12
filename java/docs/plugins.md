# Java 插件与 MCP 工具

Headless 命令只在显式传入插件目录或 MCP 启动参数时加载扩展。**只使用你已审查并信任的扩展。** Java 插件运行在 JVM 中，可以读取进程环境和文件。MCP 进程与 Node 桥接器以当前用户身份运行。内置文件工具的目录限制无法约束这些程序。请把插件及其配置放在智能体无法写入的独立位置。

## 使用 Java SPI

1. 使用 JDK 21 编译插件，编译期依赖 `io.github.zer0drv:dsh-core` 和 Jackson。可以从仓库的 `java/` 目录运行 `./mvnw -pl dsh-core -am install` 把本地版本装入 Maven 缓存。
2. 提供实现 `io.github.zer0drv.dsh.core.Tool` 的公开类，包含无参构造方法。工具可选实现 `AutoCloseable`，卸载时释放资源。
3. 在 JAR 的 `META-INF/services/io.github.zer0drv.dsh.core.Tool` 中按行填写实现类全名。将私有依赖打入同一个 JAR，避免在 Manifest 使用 `Class-Path`。
4. 运行以下命令。请替换插件目录。

```sh
java -jar dsh-cli/target/dsh-java.jar headless --plugin-dir /opt/my-tools "调用 echo 输出 hello"
```

加载器按文件名排序，为每个 JAR 创建单独的类加载器。插件名称限定为 1 至 64 个英文字母、数字、下划线或连字符。重名会中止加载并释放已经创建的资源。仓库的 `PluginsTest` 演示了如何动态构建和调用 SPI 插件。

### 服务生命周期和本地管理

多工具插件可以实现 `io.github.zer0drv.dsh.plugin.Plugin`。编译期依赖 `dsh-plugin`，把实现类名写入 `META-INF/services/io.github.zer0drv.dsh.plugin.Plugin`。每个 JAR 先加载 Plugin，再加载 Tool。服务提供者应当排在消费者前面。

| 接口 | 行为 |
| --- | --- |
| `start(Context)` | 启动时通过 `provide(name, service)` 提供共享服务，`require(name, type)` 获取已注册服务，`register(tool)` 注册工具 |
| `close()` | 逆序释放插件，包括未完成启动的实例。插件负责清理它注册的工具和服务 |
| `Plugins.tools()` | 返回当前工具实例，仅在不热重载的调用方中保留 |
| `Plugins.liveTools()` | 同名工具在下次调用时切换到最新版本。删除后拒绝调用。新工具名需要调用方重新读取目录 |

共享服务类型需要同时对相关的类加载器可见，例如 JDK 接口。避免将不同插件分别打包的同名私有类直接用于跨插件通信。

`PluginDirectory` 可以在 Java 中管理本地插件，不执行 JAR，也不从远程解析依赖。

```java
var directory = new PluginDirectory(Path.of("/opt/my-tools"));
directory.install(Path.of("/opt/downloads/echo.jar"));
System.out.println(directory.list());
directory.disable("echo.jar");
directory.enable("echo.jar.disabled");
```

命令行提供相同的管理操作。

```sh
java -jar dsh-cli/target/dsh-java.jar plugin --plugin-dir /opt/my-tools install /opt/downloads/echo.jar
java -jar dsh-cli/target/dsh-java.jar plugin --plugin-dir /opt/my-tools list
java -jar dsh-cli/target/dsh-java.jar plugin --plugin-dir /opt/my-tools disable echo.jar
java -jar dsh-cli/target/dsh-java.jar plugin --plugin-dir /opt/my-tools enable echo.jar.disabled
java -jar dsh-cli/target/dsh-java.jar headless --plugin-dir /opt/my-tools --watch-plugins "调用 echo"
```

安装要求插件包含 SPI 描述文件，不覆盖已有同名 JAR。禁用通过添加 `.disabled` 后缀实现。`remove` 会永久删除插件目录下指定的 JAR。命令行开启 `--watch-plugins` 后可在运行时替换同名工具。要使用新增的工具名，请重新启动命令。

调用 `Plugins.reload()` 主动刷新，或使用 `plugins.watch(error -> System.err.println(error.getMessage()))` 监控可信目录。重载会先加载一组新实例，等待正在执行的实时工具调用结束，再切换并释放旧实例。新实例加载失败时保留旧版本。启用监听等同于信任将来写入该目录的代码。

## 连接 MCP 服务

从命令行传入 JSON 字符串数组，每个元素是独立的程序参数。服务需要在标准输入输出上使用换行分隔的 JSON-RPC 消息。

```sh
java -jar dsh-cli/target/dsh-java.jar headless \
  --mcp-command '["/opt/my-tools/server","--stdio"]' "使用服务提供的工具"
```

也可以使用 `--mcp-url` 连接 Streamable HTTP 服务。它与 `--mcp-command` 互斥。

```sh
java -jar dsh-cli/target/dsh-java.jar headless \
  --mcp-url https://example.org/mcp "列出 remote 服务器的可用资源"
```

在 Java 中使用 `new McpClient(URI.create("https://example.org/mcp"))` 创建连接。该模式支持 POST 的 JSON 和 SSE 响应，并在服务提供会话标识时进行会话清理。远程地址仅接受 HTTPS，本地 HTTP 仅接受 localhost、127.0.0.1 或 [::1]。禁止重定向和在 URL 中传入用户信息、查询参数或片段。当前不传递身份凭据。

* 本地 stdio 命名空间默认为 `local`，HTTP 默认为 `remote`。例如，模型看到 `mcp__local__search`，服务端收到原名 `search`。替换特殊字符或截断长名称时会追加与上游一致的哈希后缀。
* 服务进程仅继承系统路径、语言及临时目录相关环境变量。请勿将密钥写入命令行。
* 客户端协商 2025-11-25、2025-06-18、2025-03-26 或 2024-11-05 协议版本。启动时读取分页工具列表。调用结果支持文本和资源链接，其他内容块显示类型提示。
* 握手与每页发现请求的超时为 15 秒，工具调用为 60 秒，每帧上限 4 MiB。stdio 中断时发送取消通知，连接超时后结束子进程。
* 对声明了资源能力的服务，提供 `list_mcp_resources`、`list_mcp_resource_templates`、`read_mcp_resource`。每次都传入 `server` 命名空间。列表可用上次返回的 `nextCursor` 作为本次请求的 `cursor`，读取时传入 `uri`。资源地址由服务端解析。
* 调用 `McpClient.refresh()` 更新工具清单后，用 `tools()` 获取新清单。发现失败会保留之前的清单。尚未接入自动重连、订阅推送、图像附件或 2026 版协议。

## 运行测试

```sh
./mvnw -pl dsh-plugin,dsh-mcp -am test
```

## 通过 MCP 使用已有 Cordis 工具

`dsh-node-bridge/bridge.mjs` 使用 Node.js 加载原版的 Cordis、系统提示、工具注册表和原生执行器。它支持全局注册并且依赖均已满足的工具。需要 Agent、会话投影、Web 服务或额外权限服务的插件，须自行提供其依赖。桥接器不会模拟缺失的服务。条件激活工具、界面插件和原版插件管理器尚未接入。

准备 Node.js 24.9 或更高版本和已构建 Host 模块的上游工作区。相关依赖由原项目的锁文件管理。以下示例中的所有路径都要替换为你信任的绝对路径。将配置保存到工作区之外的 `/opt/dsh/config.json`。

```json
{
  "upstream": "/opt/deepseek-harness",
  "plugins": [
    {
      "module": "/opt/dsh-java/dsh-node-bridge/echo.mjs",
      "config": { "prefix": "Echo " }
    }
  ]
}
```

```sh
java -jar dsh-cli/target/dsh-java.jar headless \
  --mcp-command '["node","/opt/dsh-java/dsh-node-bridge/bridge.mjs","--trust","/opt/dsh/config.json"]' \
  "请调用 mcp__local__echo，text 为你好"
```

`--trust` 表示你信任指定文件、上游工作区、所有模块和插件参数。桥接器不自动安装依赖。启动问题可用 `node /opt/dsh-java/dsh-node-bridge/bridge.mjs --trust /opt/dsh/config.json` 查看标准错误输出，直接启动成功后会等待 MCP 请求。不要在插件中直接向标准输出写入非协议内容。

配置行除了 `module` 绝对路径，也可使用已构建的上游包名，例如 `{"name":"@deepseek-ai/dsh-tool-workspace-dependencies","config":{"source":"/opt/runtime"}}`。每行只用一种定位方式。`disabled: true` 跳过对应行。

需要动态变更参数时，在桥接命令的配置路径后增加 `--watch-config`。桥接器在没有活动请求时、收到下次工具查询或调用前检查变更。无效配置会阻止新请求，修复后可继续使用。同名工具的参数随配置更新，修改模块源代码仍需重启 Node。

以下测试无需模型密钥。它通过 Java 客户端实际启动 Node 桥接器，检查插件配置、中文回显、参数校验以及上游 `load_workspace_dependencies` 工具对临时数据的读取。

```sh
./mvnw package
java -cp dsh-cli/target/dsh-java.jar dsh-node-bridge/BridgeSmoke.java --trust /opt/deepseek-harness
```

## 加载本地技能

指定可信的技能目录后，模型可以通过 `skill` 工具按名称读取 Markdown 指令。例如，创建 `/opt/dsh/skills/review/SKILL.md`，内容如下。

```markdown
---
name: review
description: 评审一组变更，说明缺少的测试。
---

先列出影响范围，再按风险排序。为每项问题给出文件位置与复现步骤。
```

```sh
java -jar dsh-cli/target/dsh-java.jar headless --skills-dir /opt/dsh/skills "用 review 评审当前变更"
```

* 启动时只读取指定目录下的 `<目录>/SKILL.md` 和顶层 `*.md`，不递归搜索，不跟随技能目录或文件的符号链接。请重启命令加载更改。
* YAML 文件头必须包含名称和非空描述。名称最多 64 个字符，使用小写字母、数字和分隔各段的单个连字符。目录按名称排序，描述最多显示 240 个字符。
* `disable-model-invocation: true` 隐藏该技能。`user-invocable` 只描述人工调用权限，本工具只处理模型请求。无效的文件头会被略过。没有可用技能或存在重名时，启动会报错。
* 目录最多有 1024 个直接条目，最多启用 128 个技能，每个文件最多 128 KiB，文件头最多 16384 个字符。工具只返回匹配的正文，不运行脚本。技能指令仍会影响模型行为，请只选择可信内容。
