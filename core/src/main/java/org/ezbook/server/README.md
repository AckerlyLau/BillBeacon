# 烽火识账进程内核心

`org.ezbook.server` 是历史包名。核心与 Android 宿主同进程，宿主通过 [Kotlin API 门面](../../../net/ankio/auto/http/api/) 调用，核心无需监听 HTTP 端口。访问模型服务和一木 MCP 时，应用作为客户端发起网络请求。

## 从一次操作找代码

| 操作 | 入口与数据流 |
| --- | --- |
| 启动与恢复 | [CoreRuntime](runtime/CoreRuntime.kt) 初始化数据库和脚本环境，恢复分析任务。[Db](db/Db.kt) 管理连接、快照和恢复。 |
| 测试识别规则 | [JsAPI](../../../net/ankio/auto/http/api/JsAPI.kt) 调用 [BillService](analysis/BillService.kt)。[RuleGenerator](engine/RuleGenerator.kt) 生成脚本，[JsExecutor](engine/JsExecutor.kt) 用 QuickJS 运行。历史样本重放返回预览。 |
| 提交账单 | [ExternalLedger](ledger/ExternalLedger.kt) 声明各应用能力。URI 由宿主调起。[一木适配器](ledger/yimu/YiMuAdapter.kt) 负责写前查重、MCP 写入、退款分流和允许的降级。 |
| 查看账单 | [BillAPI](../../../net/ankio/auto/http/api/BillAPI.kt) 提供本地账单访问。[YiMuLedgerReader](ledger/yimu/YiMuLedgerReader.kt) 为双向模式提供实时账单与月统计，离线可查本地镜像。 |
| 排查分类或重复 | [YiMuReviewPipeline](ledger/yimu/YiMuReviewPipeline.kt) 复核新单，[YiMuFusion](ledger/yimu/YiMuFusion.kt) 处理多来源合并。[Room v26](db/README.md) 在 `BillInfoModel.categoryTrace` 记录分类依据，旧记录初值为空串。 |
| 处理助手工具 | [AgentToolRegistry](agent/AgentToolRegistry.kt) 分发只读查询和提案。确认后分别交给 [LedgerWriteExecutor](agent/LedgerWriteExecutor.kt) 和 [RuleChangeExecutor](agent/RuleChangeExecutor.kt)。 |

## 一套档案库，两个模型用途

应用通过 [SettingsProvider](preferences/SettingsProvider.kt) 读取当前用户偏好，Room 保留核心内部状态和缓存。[设置常量](constant/Setting.kt) 中的 `AI_PROFILES` 保存档案元数据。宿主 [PrefManager](../../../../../../../app/src/main/java/net/ankio/auto/utils/PrefManager.kt) 将密钥另存到设备凭据区。核心读取配对的档案与密钥，不能从 Room 设置表取密钥。

- **识别模型**由 `AI_ACTIVE_PROFILE_ID` 指定。[AiManager.getInstance()](ai/AiManager.kt) 负责自动任务，涵盖文本和视觉识别、分类复核、资产映射与退款匹配。
- **AI 助手模型**由 `AI_AGENT_PROFILE_ID` 指定，空值跟随识别模型。宿主 [AgentSettings.client()](../../../../../../../app/src/main/java/net/ankio/auto/ui/page/settings/AiConfigPage.kt) 获取生效档案。[AgentProfileResolver.resolve(options, selected)](agent/AgentProfileResolver.kt) 将档案、密钥和助手选项组装为一次调用使用的配置。没有档案时保留旧配置回退。
- 用户主动发起的[财务报告](analysis/AnalysisTaskService.kt)和[单个分类选图](ai/tools/CategoryIconTool.kt)通过 `AiManager.assistant()` 使用同一助手档案。批量选图走助手会话与提案，单个和批量都只接受 [CategoryIconCatalog](constant/CategoryIconCatalog.kt) 内的 key。
- 两条路径共用 [AiProtocol](ai/AiProtocol.kt)，支持 OpenAI Chat、OpenAI Responses、Google Gemini 和 Anthropic Claude。[AgentLoop](agent/AgentLoop.kt) 的 `maxSteps` 为 16，单轮工具调用总数也限制为 16。上下文估算、压缩和工具结果折叠见 [AgentContextManager](agent/AgentContextManager.kt)。
- 宿主在配置和聊天两处复用 [AiProfilePicker](../../../../../../../app/src/main/java/net/ankio/auto/ui/screen/intro/ai/AiProfilePicker.kt)。切换后使用 `AgentLoop.estimateContext(...)` 重新估算，沿用对话内容。Beacon Tonal 和官方 Material 3 的实现留在 [`:app` 主题层](../../../../../../../app/src/main/java/net/ankio/theme/)。

## 验证

使用[核心测试](../../../../../test/java/org/ezbook/server/)中的临时数据库、合成样本和回环服务。涉及取消、远端写入或恢复时，分别检查本机状态和外部调用次数。诊断只记录必要的阶段与原因，避免输出凭据、原始请求、账单或完整响应。

[系统架构](../../../../../../../ARCHITECTURE.md) · [规则引擎](../../../../../../../docs/rule-engine-design.md) · [项目首页](../../../../../../../README.md)
