# Electron 桌面端

桌面入口在独立的 Electron 窗口里运行 [DSH Java 的 Web 界面](web.md)。主进程拉起一个 Java 子进程，模型、内置工具和会话存储都由这个子进程负责。当前提供从源码启动的方式，需自行安装 JDK 21 和 Node.js 22.12 或更新版本。

## 在仓库的 `java/` 目录启动

```sh
./mvnw package
npm --prefix dsh-desktop ci
npm --prefix dsh-desktop run install:runtime
npm --prefix dsh-desktop start -- --demo --cwd .
```

在 Windows 上可用 `mvnw.cmd package` 构建。桌面模块锁定 Electron 44.7.0。安装运行时依赖本机平台的 Electron 发布包，由官方安装器检查校验和。首次下载需要网络，安装完成后可使用离线演示。

点击「列出文件」后发送 `/list`，可检查桌面端是否连接到了所选目录。关闭窗口会一并退出 Java 子进程。在开始新一轮操作前，建议先确认侧栏底部的工作区位置。

## 参数和数据

桌面端接受 `--demo`、`--cwd`、`--home`、`--provider`、`--model`、`--effort` 和 `--max-steps`。参数前保留 npm 的 `--` 分隔符。相对路径从调用 npm 时的目录解析。通过 `JAVA_HOME` 可选择 JDK，否则使用 PATH 中的 Java。

- 未指定 `--home` 时，Java 服务使用 `DSH_JAVA_HOME` 或默认目录 `~/.dsh-java`。同一工作区、同一存储目录下的会话也能从命令行和 Web 端继续。
- 在线模式先在进程环境中配置 `DEEPSEEK_API_KEY`，再去掉 `--demo`。请勿在命令行参数和源码中写入密钥。真实请求可能将工作区文件内容发给模型，详见[模型设置](llm.md)与[权限边界](tools.md)。
- 桌面端使用 Web 的只读工具配置，需独立安装 Java 21。随[平台命令行包](packaging.md)提供的运行时只供该包直接启动。桌面端尚未提供签名安装程序、自动更新服务和原版 Electron 插件兼容层。

## 本地连接

每次启动固定使用 `web --port 0 --no-open --shutdown-on-stdin-close`，系统为本次服务分配可用的回环端口。Electron 主进程通过专用管道读取并验证启动地址，只对该地址发起认证请求。渲染进程接收到的是不带启动令牌的本地首页。独立内存会话只为对应来源的请求附加认证 Cookie。页面关闭了 Node 集成，启用上下文隔离和沙箱，禁止新窗口与跨站请求。

正常退出时，Electron 关闭 Java 子进程的标准输入，让 Java 服务释放资源。若进程在 3 秒后仍未退出，则尝试结束子进程，6 秒后仍未退出则强制终止。

## 测试

运行 `npm --prefix dsh-desktop test` 检查启动地址和参数校验，并实际启动已构建的 Java JAR，验证本地认证、网页、离线对话、历史读取和正常退出。此测试无需图形桌面或模型密钥。桌面界面需在有图形环境的机器上另行验证。
