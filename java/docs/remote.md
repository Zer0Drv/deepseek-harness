# 远程工作区

`remote` 用本机 OpenSSH 在已信任的 POSIX 主机上启动预装的 Java 运行时。模型请求、工作区工具和会话存储都位于远端。本机只转接标准输入、标准输出、错误输出及退出状态。此命令不安装软件，不同步项目，不传输本机的模型密钥。

## 前置条件

- 本机使用支持 `StdinNull` 与 `ForkAfterAuthentication` 的 OpenSSH，提前设置好可信的 SSH 别名、非交互式身份验证和已知主机公钥。连接不会弹出密码或接受新主机密钥的提示。
- 远程主机已安装 Java 21，非交互式登录环境的 `PATH` 包含 `java`。使用与本机相同版本的 `dsh-java.jar`，由可信管理员部署在工作区之外。运行前自行核对远端文件来源、完整性、目录权限和实际路径。客户端只做参数检查，不检查远端符号链接或文件摘要。
- 远端提供独立的模型配置和会话目录。远程运行时会在自己的数据目录内记录会话。工作区工具固定为只读，不提供远程 Bash、插件安装或任意命令执行。SSH 的正常本地配置仍然适用，请使用可信的别名与配置。

## 调用

以下示例中的 `build-1`、`/opt/dsh/dsh-java.jar` 和 `/srv/project` 均需替换为预先配置的值。演示模型在远端运行，不访问模型服务。

```sh
printf '%s\n' '/list' | java -jar dsh-cli/target/dsh-java.jar remote headless \
  --host build-1 --jar /opt/dsh/dsh-java.jar --cwd /srv/project --demo --json
```

- 仅允许 `headless`、`sdk`、`acp` 三个入口。所有输入经由标准输入传输。`headless` 在收到 EOF 后执行，单个任务最多 1 MB，可加 `--json` 或 `--session-id ID`。
- `sdk` 和 `acp` 转接换行分隔的 JSON-RPC 消息。客户端声明的工作目录应为远程工作区路径。发送 `shutdown` 或关闭标准输入可结束进程。若远端登录脚本向标准输出打印额外文字，可能干扰协议。
- 主机参数只接受别名，用户、端口等由本机 SSH 配置决定。远端路径必须是规范化的绝对 POSIX 路径，不能是根目录，目录名和文件名仅允许 ASCII 字母、数字、下划线、短横线和点。
- 禁用伪终端、端口转发、SSH agent 转发、X11 转发和连接复用。连接失败会沿用 SSH 返回码和错误输出。真实远程会话需要用户已信任的主机。本仓库的 `RemoteTest` 只使用本地 Java 子进程模拟传输，不连接任何主机。
