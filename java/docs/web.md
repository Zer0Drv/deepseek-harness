# 本地 Web 对话

默认的 `--ui compact` 使用随 JAR 分发的中文浏览器界面。它共用命令行的 Java 智能体、工作区和会话存储，无需 Node.js、CDN 或浏览器插件。若要使用仓库中的 React 界面，请选择 `--ui original`，并按下文准备 Node.js 宿主。

## 快速体验

在仓库的 `java/` 目录执行以下命令。最后一条命令会持续运行，按 Ctrl+C 关闭。

```sh
./mvnw package
java -jar dsh-cli/target/dsh-java.jar web --demo --port 0 --cwd .
```

1. 使用同一台机器上的浏览器打开终端输出的完整地址。浏览器取得会话 Cookie 后会自动跳转到不含令牌的地址。端口参数 `0` 表示由系统分配，省略时默认使用 `3080`。
2. 选择「列出文件」并按 Enter。演示模式下 `/list` 调用真实的目录读取工具，其他消息原样回显，可以用它们测试中文、换行和代码块。展开工具记录可查看调用参数和返回值。
3. 刷新页面会恢复当前标签页选中的对话。可以按标题搜索，从侧栏选择历史记录继续，或点击标题旁的「归档」。在「已归档」列表点击相应记录即可恢复。重启后通过相同的 `--home` 和 `--cwd` 找回对话。
4. 若需真实模型，先在进程环境中配置 `DEEPSEEK_API_KEY`，再去掉 `--demo` 并重新启动。参见 [模型配置](llm.md)。真实调用可能产生费用，并将提示词、会话上下文和工具读取到的内容发送给模型服务。建议用单独的 `--home` 区分离线与联网会话。

| 快捷键 | 操作 |
| --- | --- |
| Enter / Shift+Enter | 发送 / 换行 |
| Ctrl+K 或 ⌘K | 搜索历史标题 |
| Ctrl+Shift+O 或 ⌘⇧O | 新对话 |
| Esc | 收起移动端侧栏，或停止生成 |

## 原版 React 界面

需要同一份受信任的源码检出、JDK 21、Node.js 24.9+ 和仓库锁定的 pnpm。从仓库根目录构建两部分，再启动 Java 命令。将 `--cwd` 指向要打开的工作区。

```sh
pnpm install --frozen-lockfile
pnpm run build
cd java
./mvnw package
java -jar dsh-cli/target/dsh-java.jar web --ui original --demo --port 0 --cwd .
```

从仓库之外运行时，将 `DSH_UPSTREAM` 设为已构建的仓库根目录。若缺少构建产物，先完成构建或改用 `--ui compact`。请只使用可信的工作区和启动环境。浏览器自动化时加 `--browse-picker` 使用原版的页内目录选择器。

打开终端的完整地址并确认预览提示。工作区默认指向 `--cwd`，模型选择器会显示「Java · Demo」。输入一句普通文本，等到带 `[Demo]` 的回复出现，刷新后可以继续对话。联网使用时去掉 `--demo`，通过 Java 的 [模型配置](llm.md) 选择服务和密钥。Java 会在启动 Node 前移除子进程环境中的 `DEEPSEEK_API_KEY` 和 `OPENAI_API_KEY`。请勿在工作区的 `.env` 中存放凭证。

原版模式运行独立的 Node Web 宿主，保留 React、Cordis、Typert RPC、WebSocket 和界面会话。Java 在另一个随机回环端口提供智能体服务，专用管道传递连接信息。模型请求和只读工具由 Java 执行。原版对话通过稳定的 `react-` 前缀编号关联 Java 会话。Java 根据自己的会话历史处理新增的用户文本，原版界面显示返回的文本流。停止生成会请求取消对应 Java 轮次。

两边的历史记录分开保存。原版界面数据位于 Java 存储根下的 `original-web`，该界面关联的 Java 智能体记录位于 `original-agent`，与简版和命令行的默认会话隔离。桥接会基于工作区和原版会话编号定位对应的 Java 会话，核对已提交的用户输入，仅向智能体提交当前轮新增的文本。原版的归档、分支、回退操作不会同步修改 Java 记录。遇到历史不一致时会停止提交，请新建会话。

Java 桥接支持启动工作区中的文本对话。发送 `/list` 可以在离线演示中查看真实的工具调用与结果。原版页面会把工具名称、参数和结果显示为只读文本，单项预览上限为 2048 个字符。Node 不重复执行工具调用。原版附件、上下文引用、辅助模型任务和插件工具不会自动转换为 Java 输入或工具。

## 访问和数据边界

Web 配置默认只向模型开放[只读工作区工具](tools.md)。服务仅绑定 `127.0.0.1`。启动地址提供对该进程的访问权限，请勿分享、记录到公共日志或经反向代理转发。重启后请使用新的启动地址。页面与 API 需要 HttpOnly、SameSite=Strict 会话 Cookie，服务会检查请求的 Host 和 Origin。请在可信的本机使用，避免与不可信的本地服务共享浏览器环境。

进行中的回复通过流传输。停止生成会请求中断当前轮，浏览器断开后服务也会在检测到断开时请求中断。**仅完整提交的轮次可以从历史恢复**，停止请求无法撤销已完成的轮次或已发送给模型的请求。需要继续时，重新选择该会话。

## Java 版浏览器协议

简版页面使用同源 HTTP 接口，POST 请求使用 `application/json`，请求体上限为 256 KiB。会话均位于服务器启动时指定的工作区内。

| 方法和路径 | 请求体 | 成功响应 |
| --- | --- | --- |
| `GET /api/sessions` | 无 | 工作区路径 `cwd`、演示标志 `demo`、会话列表 `sessions`、默认模型 `model` 和候选 `models` |
| `GET /api/archived` | 无 | 已归档会话列表 |
| `POST /api/archive` 或 `/api/restore` | `{"id":"…"}` | 返回会话编号与归档状态 `archived` |
| `POST /api/events` | `{"id":"…","after":-1,"limit":100}` | 已提交的事件页 `events`，若 `hasMore` 为真，将 `next` 传给下一次的 `after`。每页支持 1 到 1000 条 |
| `POST /api/create` | `{}` | HTTP 201 和新会话 `id` |
| `POST /api/history` | `{"id":"…"}` | 已提交的 Messages 消息数组 |
| `POST /api/prompt` | `{"id":"…","prompt":"…"}` | UTF-8 NDJSON 事件流 |
| `POST /api/cancel` | `{"id":"…"}` | `cancelled` 表示是否找到活动轮次并请求中断 |

事件流每行一个 JSON 对象，空行用于保持连接。客户端按 `type` 处理 `text` 增量、`tool_call`、`tool_result` 和轮次进度事件。终止事件可以是 `done`、`error` 或 `cancelled`。`done.text` 是最终回答全文，已有对应增量时无需重复追加。同一会话同时提交第二个请求会得到 HTTP 409。

在 `java/` 运行 `./mvnw -pl dsh-server -am test` 可验证启动鉴权、静态资源、中文事件流、会话历史、归档、错误处理、并发与取消逻辑。首次构建需要下载 Maven 依赖。

完成两个构建后，在仓库根目录执行 `node --test java/dsh-web-bridge/provider.test.mjs java/dsh-web-bridge/web-smoke.mjs`，验证会话隔离、重复提交保护和两个界面。可以通过环境变量 `CHROMIUM_EXECUTABLE` 指定本机 Chromium 可执行文件。测试使用临时工作区和演示模型。
