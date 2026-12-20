# Apollo Java 发布回归

用当前提交构建 Java SDK，启动一次性的 [Apollo Quick Start 3.1.0](https://github.com/apolloconfig/apollo-quick-start/releases/tag/v3.1.0)，通过真实的 Portal、Admin Service 和 Config Service 验证 Java 应用的读写、通知与恢复。回归工程独立于根 Maven 工程，日常 PR 和 main 分支的 push 都不会启动它。

## 在 GitHub Actions 执行

**单独验证时**，在 Actions 中选择 [Release regression](../../.github/workflows/release-regression.yml)，点击 **Run workflow**，选择要验证的分支。也可以执行下面的命令。这个工作流只需要读取仓库的权限，不签名、不发布。

```bash
gh workflow run release-regression.yml --repo apolloconfig/apollo-java --ref main
```

**正式发布时**，[publish sdks](../../.github/workflows/release.yml) 在同一个提交上并行执行 `verify` 和 `regression`。前者复用[日常构建](../../.github/workflows/build.yml)的编译、格式、单测、集测和兼容性矩阵，后者重新执行端到端回归。两项都成功后，`publish` 才会检出该提交、配置发布凭据并部署到 Maven Central。

在任务摘要中核对 SDK 版本、提交 SHA、服务端版本和各场景的结果。任一检查失败或取消都会阻止该次发布。排查时请单独运行 **Release regression**，不要用 **publish sdks** 试跑。

## 本地复现

在仓库根目录执行以下命令。需要 Git、Python 3.10+、curl、Maven 3.9 和 JDK 17。`java`、`javac` 和 `mvn` 应使用同一 JDK。请留出本机 `127.0.0.1` 的 8070、8080 和 8090 端口，每次只运行一份。

```bash
python3 e2e/release-regression/run.py
```

脚本会复制当前 SDK 源码，包括未提交的修改，并使用独立 Maven 本地仓库。首次运行会下载官方 ZIP，每次使用前都校验 SHA-256。可用 `--quick-start /path/to/apollo-quick-start-3.1.0.zip` 指定同一官方 ZIP，或用 `--cache /path/outside/checkout` 改变默认缓存目录 `~/.cache/apollo-java-regression`。

服务端使用内置测试账号、LOCAL 环境与进程内 H2 数据库，无需 Docker、外部 MySQL 或已有 Apollo 环境。请在没有外部 Spring 和 Apollo 配置覆盖的环境中运行。

## 自动检查及预期结果

| 场景 | 通过标准 |
| --- | --- |
| 候选构件与服务就绪 | 纯 Java 进程的类路径、两个 Boot 可执行包中的 Apollo JAR 分别与本轮构建产物逐字节一致。三个服务健康，服务发现能找到 Admin 和 Config，Portal 能读到 Admin 的配置。 |
| 发布与回滚 | 用候选 OpenAPI 客户端创建两个应用并发布 v1。Java 客户端首次从 `REMOTE` 读取。保存 v2 草稿不会改变生效版本或触发通知。发布、回滚后分别收到 v1 → v2 和 v2 → v1，读值与事件一致。 |
| 跨 AppId 隔离 [#140](https://github.com/apolloconfig/apollo-java/pull/140) | 同一个 JVM 读取两个应用的 `shared.yml`，分别得到 alpha 和 beta。只更新第二个应用，监听器收到 beta → beta2，第一个应用没有事件，值保持 alpha。 |
| OpenAPI | 关联公共 Namespace，单条与列表查询的 `extendInfo.parentAppId` 均指向发布方，旧重载仍能读取。只读令牌读操作成功，写入返回 HTTP 403，原值不变。 |
| 中断与恢复 | 仅阻断 SDK 到 Config Service 的连接。新 JVM 空缓存时来源为 `NONE`，有缓存时来源为 `LOCAL`、读到 v1。断网期间发布 v3，恢复连接后同一 JVM 收到 v1 → v3，来源回到 `REMOTE`。 |
| Spring Boot 可执行 JAR | 分别用 `java -jar` 启动 Boot 3.3.10 ConfigData 和 Boot 4.2.0 bootstrap。让首选缓存路径不可用，检查热更新前后 Spring Environment 与 SDK 的值。离线重启仍读到新值，来源为 `LOCAL`。 |

## 失败处理和清理

脚本在首个失败处以非零状态退出，后续场景未执行。先检查失败阶段和断言，再在相同 SHA 上复现。本地每轮会输出一个 `run-*` 目录，包含 `summary.txt`、`source-status.txt` 和按阶段命名的日志。正常退出或检查失败时，脚本停止自己启动的进程，删除临时源码、H2 数据和 SDK 配置缓存。ZIP、Maven 依赖和本地运行记录保留以便复查。Actions 仅展示摘要与诊断信息，请勿上传原始服务日志、令牌或缓存。

## 按版本补充验证

- 改动负载均衡或连接复用时，用两个 Portal 节点验证连接轮换及粘性 Cookie 的处理。单节点 Quick Start 无法证明跨节点分配。
- 改动公共 API、依赖或打包时，补测上一版编译的消费方直接换用新依赖、旧版服务端和目标数据库。
- 改动灰度、访问密钥、代理或 Kubernetes 集成时，在对应部署环境补测命中与未命中、撤销及长时间断网恢复。
