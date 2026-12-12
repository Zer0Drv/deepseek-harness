# Notices

DSH Java is an independent port based on [DeepSeek Harness](https://github.com/Zer0Drv/deepseek-harness/tree/ce7073d51254c26cd63b22a60835b8f948deb447), originally developed by DeepSeek. See LICENSE for the original MIT notice. The project does not imply endorsement by DeepSeek.

## Executable JAR

The shaded JAR combines the Java modules with the following dependencies. The distribution retains the available third-party notices and license texts in META-INF.

| Component | Version | License |
|---|---|---|
| Jackson annotations, core and databind | 2.19.4 | Apache 2.0 |
| picocli | 4.7.7 | Apache 2.0 |
| SQLite JDBC | 3.50.3.0 | Apache 2.0, additional Zentus notice included in the driver |
| SnakeYAML | 2.5 | Apache 2.0 |
| RE2/J | 1.8 | Go license (BSD 3-Clause) |
| zstd-jni | 1.5.7-6 | BSD 2-Clause |
| Zstandard | 1.5.7 | BSD 3-Clause |

## Development and clients

Maven Wrapper scripts 3.3.4 and Maven 3.9.12 are licensed under Apache 2.0. Tests use JUnit Jupiter 5.13.4 under EPL 2.0. The optional desktop launcher uses Electron 44.7.0 under MIT. The Electron installer supplies its own runtime notices. Its npm dependencies are pinned in the desktop lockfile. The external upstream checkout, Node runtime, live model services and third-party plugins are not bundled with the Java distribution.
