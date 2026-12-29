# 参与烽火识账

欢迎向 [AckerlyLau/BillBeacon](https://github.com/AckerlyLau/BillBeacon) 反馈和贡献。烽火识账基于 [AutoAccounting](https://github.com/AutoAccountingOrg/AutoAccounting) 二次开发，主线为 `master`。应用内的上游规则样本上报通向原项目，本项目的功能建议和缺陷请提交到 [Issues](https://github.com/AckerlyLau/BillBeacon/issues)。

## 提交可复现的问题

写明应用版本、系统版本、操作步骤、预期和实际结果。按问题补充以下信息，使用虚构商户、金额和服务地址。

| 现象 | 能帮助定位的信息 |
| --- | --- |
| 识别遗漏或重复 | 来源应用、通知或短信等来源类型、脱敏后的最小样本、命中规则、期望分类。 |
| 账单提交异常 | 目标记账应用、MCP 或 URI、静默写入开关、目标应用和缓冲区各自的状态。再次提交前先核账。 |
| 模型请求异常 | 四种协议中的哪一种、识别模型或 AI 助手模型、是否跟随、是否在编辑档案、失败的是哪项测试。 |
| 页面错位 | 语言、屏宽、字号、显示比例、明暗模式和可复现的操作顺序。 |

请勿上传真实账单、原始短信、完整日志、备份、Token、密钥或恢复码。可能泄露数据或造成越权写入的问题请按[安全策略](SECURITY.md)私下报告。

## 准备环境

使用 JDK 21、Android SDK 37.1、Build Tools 37.0.0 和仓库内的 Gradle Wrapper。部分规则测试需在路径中找到 `node`。设置 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT`。项目的[五个模块](settings.gradle.kts)均随仓库提供。

先按改动选择测试。例如检查模型选择、迁移与助手交互，可在仓库根目录执行以下命令。

```bash
./gradlew :app:testDebugUnitTest --tests '*AiProfilesTest' --tests '*AgentChatPageTest'
./gradlew :core:testDebugUnitTest --tests '*MigrationTest'
```

需要完整回归时，可分别强制重跑五个测试任务。发布构建检查还需 `unzip` 和 `readelf`。

```bash
./gradlew :core:testDebugUnitTest --rerun :app:testDebugUnitTest --rerun \
  :ocr:testDebugUnitTest --rerun :tap:testDebugUnitTest --rerun \
  :test:test --rerun -PtestMaxParallelForks=2
./gradlew :app:assembleRelease
bash .github/workflows/verify-apk-pages.sh app/build/outputs/apk/release/app-*.apk
```

[对齐检查脚本](.github/workflows/verify-apk-pages.sh) 接收一个 APK。若输出目录有多个版本，请指定目标文件。脚本分别检查 APK 内文件对齐和 arm64 原生库的 ELF 加载段。

## 改动时关注哪些边界

- **界面。** Beacon Tonal 由 [`net.ankio.theme`](app/src/main/java/net/ankio/theme/) 封装官方 Material 3。业务页面用主题组件和[通用控件](app/src/main/java/net/ankio/auto/ui/screen/common/)。中英文、操作说明和无障碍描述一起维护。检查窄屏、键盘、放大字号、浅深色和动态色。
- **模型。** 共用档案库，`AI_ACTIVE_PROFILE_ID` 选择识别模型，`AI_AGENT_PROFILE_ID` 选择 AI 助手模型，空值跟随。改动选择逻辑时同时检查配置页与聊天页的 `AiProfilePicker`、草稿测试、删除回退和切换后的上下文估算。用本机回环服务验证协议与密钥路由。
- **账本和规则。** 用临时 Room 库与合成样本复现。覆盖离线、取消、业务拒绝和实际提交结果。测试助手写操作时分开验证提案、确认、执行和可用的撤销路径。勿连接真实账号、调用真实写入或上传数据。
- **兼容性。** 当前 Room **v26** 的 [schema](core/schemas/org.ezbook.server.db.AppDatabase/26.json) 在本地账单中新增 `categoryTrace`，旧行初值为空串。保留历史快照。结构变更应提供增量迁移、新快照和恢复用例，验证旧数据、失败回滚和设备凭据隔离。详见[数据层](core/src/main/java/org/ezbook/server/db/README.md)。
- **许可与变更范围。** 保留原作者版权头，新增文件注明贡献者和许可。说明第三方资源的来源及授权。贡献遵循 [GNU GPL-3.0](LICENSE)。排除凭据、真实样本、临时渲染代码和构建产物。

提交评审时说明解决的问题、用户可见的改变、已验证项和剩余限制。界面改动可附合成数据截图。涉及访问外部服务时，说明触发条件、发送的数据与失败后的处理。

[系统架构](ARCHITECTURE.md) · [工作原理](docs/developer-guide/principles.md) · [规则引擎](docs/rule-engine-design.md)
