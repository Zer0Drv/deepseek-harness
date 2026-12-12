# 本地打包

在 Java 工程目录运行。需要 Python 3.11 及更新版本、带 `jpackage` 与 `jmods` 的完整 JDK 21。优先从 `JAVA_HOME` 查找 JDK。生成的应用镜像与打包主机的操作系统、CPU 架构相同。要生成三个平台的包，请分别在对应平台构建。

```sh
./mvnw clean verify
python3 scripts/package_local.py
```

Windows PowerShell 使用以下命令。

```powershell
.\\mvnw.cmd clean verify
python scripts/package_local.py
```

- 添加 `--portable-only` 只生成通用 ZIP，跳过 `jpackage`。
- 添加 `--desktop` 在通用 ZIP 中包含 Electron 宿主源码及 npm 锁文件。打包过程会额外运行桌面宿主测试，需要 Node.js 22.12 或更新版本。可以同时添加两个参数。
- 打包脚本直接读取上一步构建的可执行 JAR。改动代码后请重新构建。归档文件名使用 JAR 中记录的版本，包括开发版的 `-SNAPSHOT` 后缀。脚本不下载依赖，也不上传或发布产物。

## 输出与检查

默认输出目录为 `target/packages/`。同名归档会在验证通过后被替换。`SHA256SUMS` 仅列出本次生成的归档，生成其他变体前请另存需要保留的文件。

| 文件 | 用途 |
| --- | --- |
| `dsh-java-<版本>-portable.zip` | 通用 JAR、许可与使用说明，需另装 Java 21 |
| `dsh-java-<版本>-linux-<架构>.tar.gz` | Linux 命令行应用镜像，包含 Java 运行时 |
| `dsh-java-<版本>-macos-<架构>.tar.gz` | macOS 应用镜像，包含 Java 运行时 |
| `dsh-java-<版本>-windows-<架构>.zip` | Windows 命令行应用镜像，包含 Java 运行时 |

脚本解压通用 ZIP 并运行其中的 JAR，再运行本机应用镜像的启动器。两者都在临时工作区执行离线 `/list` 任务，并校验工具事件与最终结果。可选的桌面测试会用回环地址启动 Java 子进程，验证认证、离线对话和进程退出。此测试不启动图形界面。

在输出目录校验归档时，Linux 可运行 `sha256sum -c SHA256SUMS`，macOS 可运行 `shasum -a 256 -c SHA256SUMS`，Windows 可运行 `Get-FileHash *.zip -Algorithm SHA256` 并与 `SHA256SUMS` 对照。校验和用于确认文件完整性，无法证明发布者身份。

## 解压后运行

保留解压后的整个目录。通用包进入 `dsh-java-<版本>-portable/` 后运行以下命令。

```sh
java -jar dsh-cli/target/dsh-java.jar headless --demo /list
java -jar dsh-cli/target/dsh-java.jar web --demo --port 0
```

本机应用镜像可直接从命令行启动，无需另装 JDK。在解压位置根据平台选择命令。

| 平台 | 离线示例 |
| --- | --- |
| Linux | `./dsh-java/bin/dsh-java headless --demo /list` |
| macOS | `./dsh-java.app/Contents/MacOS/dsh-java headless --demo /list` |
| Windows | `.\\dsh-java\\dsh-java.exe headless --demo /list` |

默认工作区是运行命令时的当前目录，可通过 `--cwd` 指定项目目录。会话保存在用户目录的 `.dsh-java` 中，可用 `--home` 改到其他位置。在线模型使用方法见 [模型与服务商](llm.md)。

若选择了 `--desktop`，可在解压后的通用包根目录安装并启动 Electron。安装需要联网，具体配置见 [桌面端](desktop.md)。

```sh
npm --prefix dsh-desktop ci
npm --prefix dsh-desktop run install:runtime
npm --prefix dsh-desktop start -- --demo --cwd .
```

产物供本地测试使用。应用镜像没有集成 Electron 二进制、签名安装器、公证或自动更新。打包工具保留生成的 JDK 运行时及随附许可。外部分发前请核实 JDK 发行版的再分发条款、平台签名要求、运行时信任库及第三方许可。
