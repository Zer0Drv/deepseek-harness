# 会话存储与上游记录交换

Java 版将会话写入 `$DSH_JAVA_HOME/java-sessions.sqlite`，默认目录是 `~/.dsh-java`。每次追加都会在 SQLite 中提交一条完整的对话轮次。重新启动后，可以用原会话 ID 在相同工作目录续聊。程序会解析工作目录的真实路径，拒绝访问其他目录的会话。SDK 可提供 1 到 128 个字母、数字、下划线或连字符组成的新 ID，重复创建会失败。

## 命令行

以下示例假设已构建项目，输入文件来自可信的原版记录。导入后会得到新的 Java 会话 ID。导出路径的父目录必须已存在，目标文件不能已存在。

```sh
jar=dsh-cli/target/dsh-java.jar
id=$(java -jar "$jar" session import /path/to/session.v4.jsonl.zstd)
java -jar "$jar" session list
java -jar "$jar" session export --session-id "$id" copy.v4.jsonl.zstd
java -jar "$jar" headless --session-id "$id" "继续上一次的任务"
```

前三条 Java 命令在本地处理数据。最后一条会将会话历史发给配置的模型，可能产生费用。会话记录包含提示词、模型回复和工具结果，可能包含敏感信息。SQLite 和导出文件都没有加密，请妥善控制访问权限。

## 检索和统计

```sh
java -jar "$jar" session search --query "测试" --limit 20
java -jar "$jar" session stats --session-id "$id"
```

搜索只覆盖当前工作目录中未归档会话的用户与助手文本，排除推理、工具参数、工具结果和运行时注入。每个会话返回最近一个匹配片段，按更新时间排序。支持 1 至 160 个字符的字面查询，默认返回 20 项。至少三个字符使用 SQLite FTS5 的三字符索引，更短的查询只扫描提取的文本。统计按事件增量更新，含轮次、事件、工具调用、工具错误、失败轮次和取消轮次的数量。

## 事件与归档

`Sessions` 将工作目录解析为真实路径。每个会话的事件从 0 开始连续编号。分页读取以最后收到的事件编号为游标，`after` 不包含自身，页大小为 1 至 1000。下面的代码假定已有 `Sessions sessions`、会话 ID 和工作目录。

```java
long cursor = -1;
while (true) {
    var page = sessions.events(id, cwd, cursor, 100);
    for (var event : page.path("events")) {
        System.out.println(event.get("seq") + " " + event.get("type").asText());
    }
    cursor = page.get("next").longValue();
    if (!page.get("hasMore").asBoolean()) break;
}
var messages = sessions.replay(id, cwd);
```

- 每次追加都在同一个 SQLite 写事务内保存消息和事件。仅提交后的事件会出现在分页结果中。成功轮次包含步骤、用户与模型消息、工具调用和配对结果。`recordFailure` 为失败或取消的轮次写入开始与结束事件，避免把未提交的输入带进下次对话。
- `replay` 根据持久化日志重新生成模型历史，不调用模型和工具。原生消息中未能用 V4 表达的内容，例如签名和字符串形式的工具结果，会额外保留在私有数据库中。
- `archive` 隐藏会话并阻止继续写入。`archived` 列出当前工作区已归档的会话，`restore` 恢复正常读写。归档期间仍可分页、回放与导出。归档不会删除数据或撤销已执行的操作。
- 旧版 Java 数据库首次打开时在事务内补齐事件，保留原有的会话 ID 与工作目录。升级前请关闭旧版程序并备份数据库。不要混用新旧写入器。发生异常时 SQLite 会回滚未提交的更改，外部工具产生的文件修改不在事务中。

## 数据边界

- 导入可读取 V0 至 V4 的 JSONL，按文件内容识别 Zstandard 压缩，压缩前后均限制为 64 MiB。原文件保持不变。数据库保留导入文件的完整字节，使用 `sessions.exportOriginal(id, cwd, path)` 可取回该文件。此操作不包含后续新增的会话轮次，扩展名也不改变字节编码。遇到未关闭的轮次、缺少配对结果的调用、损坏的压缩帧或不受支持的版本时，整个导入失败。
- V4 事件分页保留原始字段，对脱敏样本缺失的序号与时间补齐默认值。V0 至 V3 由对话内容生成 V4 事件。导入保留用户原文、已提交的模型消息和工具调用及其结果。不会执行历史命令或采纳原权限、工作目录、运行时提示与插件配置。无有效 JSON 对象的历史工具参数按上游 Messages 适配器规则转换为空对象。图片附件在历史中标为不可用。
- 导入按完整对话记录读取，忽略上游的上下文压缩摘要，早期用户消息仍会进入续聊上下文。请在续聊前核对历史内容和长度。此功能不恢复子代理关系、外部文件、失败尝试或增量流时序。
- 导出生成新的 V4 对话记录。扩展名为 `.zstd` 或 `.zst` 时启用 Zstandard，每个头部和轮次使用独立的校验帧。其余文件名使用 UTF-8 明文 JSONL。导出支持文本、推理文本、工具调用和文本工具结果，使用本地提交时间与新消息 ID。模型来源标为 `dsh-java/transcript`，不生成虚构的流式计时或模型用量。普通导出包含对话内容，原始事件及运行策略请通过原文件导出读取。

## 验证

运行 `./mvnw -pl dsh-session -am test` 可验证并发追加、工作目录隔离、分页、回放、归档、数据库升级、写入中断后回滚、错误输入及压缩往返。可选地将 `DSH_UPSTREAM` 指向原项目检出目录，再运行同一命令。测试会逐个导入 `snapshots/session` 下的主会话和子会话样本，对照原始记录核对已提交的回复与工具结果数量，然后导出为压缩 V4 并再次导入，比较消息内容。测试使用临时数据目录，不调用在线模型。
