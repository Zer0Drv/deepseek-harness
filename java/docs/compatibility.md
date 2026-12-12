# 验证会话兼容性

基准为同一仓库内的会话样本。测试从仓库根目录读取公开样本，不复制其代码、用户会话或凭据。Java 运行时不依赖本页的 Node 验证器。

## 复现

使用 JDK 21、Node.js 24.9 以上和 Corepack。在同一个仓库的 `java/` 目录运行。固定的样本数对应上述基准，更新基准时一并审查样本差异。

```sh
export DSH_UPSTREAM="$(cd .. && pwd)"
(cd "$DSH_UPSTREAM" && corepack pnpm install --frozen-lockfile)
./mvnw -pl dsh-cli -am package
java -cp dsh-cli/target/dsh-java.jar dsh-integration/Parity.java "$DSH_UPSTREAM"
```

上游依赖安装需要访问 npm 和 `cdn.sheetjs.com`。仅运行兼容性检查时，若 SheetJS 下载受限，可将上方安装命令换为以下命令。会话解析器无需文档预览模块。

```sh
(cd "$DSH_UPSTREAM" && corepack pnpm --filter '!@deepseek-ai/dsh-client-ui-sidebar-documentpreview' install --frozen-lockfile)
```

验证器会执行上游项目中的 TypeScript 代码，请只使用可信检出目录。测试过程使用临时数据库和独立文件夹，结束时清理测试数据，无需模型密钥。

## 客户端与界面联合检查

在受信任的 Linux 检出目录中，先在仓库根目录运行 `pnpm run build`，然后在 `java/` 目录构建可执行 JAR。准备好 Python 3.11+、`pydantic>=2.12,<3` 和 Playwright Chromium 浏览器后运行以下命令。使用系统的 Chromium 时，可通过 `CHROMIUM_EXECUTABLE` 指定可执行文件路径。

```sh
python3 scripts/verify_upstream.py
```

脚本使用同一仓库的 Python SDK、TypeScript SDK、ACP 客户端、Cordis 插件、会话解码器及 React 应用。它会启动本地测试服务和浏览器，清除子进程环境中的模型服务商配置，任一命令失败即停止。它不会调用在线模型，也不会安装依赖。

## 验证内容

1. **历史记录往返。** 设置 `DSH_UPSTREAM` 后，Maven 构建会运行 `dsh-session` 的额外样本测试。可用 `./mvnw -pl dsh-session -am test` 单独运行。基准包含 V0 至 V4 的 407 份主会话与子会话记录，其中 V4 共 181 份。每份记录都要成功导入、逐字节取回原文件、从日志回放、核对模型回复与结果数量、导出为压缩 V4，并在重新导入后得到相同的 Java 消息。另有 12 项本地测试。
2. **上游解码与逐条比较。** `Parity.java` 选择 161 份主会话 `session.v4.jsonl`。Java 导入后逐份核对分页游标和 V4 源记录的每个字段，再导出 Zstandard 文件。Node 解压并调用上游 `scanLog`，检查完整字节数和事件行数。随后独立比较原文与导出的 159 条用户消息、483 条模型回复、325 次工具调用和 325 条工具结果。核对项包括消息顺序、文本块、调用 ID、工具名、解析后的参数、结果内容及错误标记。调用启动与结果写入能够交错，调用列表按启动顺序独立比较。任一文件缺失或字段不符都会使命令失败。
3. **实际智能体循环。** 测试模型依次返回上游记录的回复。Java 智能体实际执行只读文件工具，检查模型下一步收到的调用 ID、行号和行文，再核对最终回复、完成事件和重新打开的会话。四组场景分别为 `text-turn`、`fs-read`、`fs-read-window` 和 `parallel-tool-calls`。每组先直接运行一次，再通过 SDK 和 ACP 的 JSON-RPC 接口依次恢复同一会话并各运行一次，共 12 轮。检查每次续聊收到的历史与持久化日志。最后一组验证同一步的两个读取请求及其结果关联，不测量并行调度性能。

## 解释结果

这些检查覆盖用户可见对话记录的转换，以及四组场景的运行行为。任何历史 shell 命令都不会执行。图片引用转为明确的不可用提示，无效工具参数按上游 Messages 规则转为空对象。内部注入、原始时间戳、流式增量、压缩摘要与运行权限只在 V4 原始事件检查中核对，不参与导出后的模型消息比较。读文件工具只比较有效的编号行，忽略两种实现不同的路径和分页提示。详细数据边界见[会话存储说明](sessions.md)。

更换上游基准时需重新核对样本清单、会话格式、验证器导入路径和场景内容。161 份主会话检查通过不代表全部上游功能都已迁移。
