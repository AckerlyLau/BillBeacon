# 烽火识账架构

本文对应 BillBeacon v1.4.4。先确认问题发生在哪一层。**没有识别出交易**时从输入和规则查起，**识别正确却没到账**时检查提交渠道、回执和缓冲区，**助手用了不同的模型**时检查两个用途各自选中的档案。

## 模块与进程

[构建配置](settings.gradle.kts)包含五个模块。安装 ID 是 `com.ackerly.billbeacon`，Android 源码命名空间保留 `net.ankio.auto`。核心包名中的 `server` 和门面路径中的 `http` 沿用项目历史命名。宿主通过 Kotlin 函数和 Flow 进程内调用核心，无需启动本地 HTTP 服务。

| 模块 | 责任与依赖方向 |
| --- | --- |
| [:app](app/) | Android 入口、Compose、偏好、权限、通知、浮窗、备份和外部 Intent。调用 `:core`、`:ocr`、`:tap`。 |
| [:core](core/src/main/java/org/ezbook/server/README.md) | 规则、分析、Room、账本适配、模型协议与助手工具。向宿主提供 [API 门面](core/src/main/java/net/ankio/auto/http/api/)。 |
| [:ocr](ocr/) | 用 PaddleOCR 在设备上识别截图文字。截图授权和触发由宿主负责。 |
| [:tap](tap/) | 背部双击检测，包含传感器处理和 LiteRT 推理。 |
| [:test](test/) | JVM 场景与回放支持。样本不随正式应用打包。 |

[App.onCreate](app/src/main/java/net/ankio/auto/App.kt) 初始化 MMKV，处理恢复交接，绑定模型、汇率开关和分析数据源，再调用 [CoreRuntime.init](core/src/main/java/org/ezbook/server/runtime/CoreRuntime.kt)。运行时复用已初始化的 Room 实例，启动 QuickJS 加载任务，并在后台恢复分析任务。`isReady()` 表示核心已就绪，执行 JS 时仍需等待原生库加载。宿主注册账单通知和分发回调，并配置导出、汇率和一木同步任务。

## 页面与主题

[HomeActivity](app/src/main/java/net/ankio/auto/ui/activity/HomeActivity.kt) 承载 [HomeScreen](app/src/main/java/net/ankio/auto/ui/screen/home/HomeScreen.kt)。底栏依次为首页、账单、AI、设置。子页由 [NavRegistry](app/src/main/java/net/ankio/auto/ui/nav/NavRegistry.kt) 注册，入栈从右侧滑入，返回时向右滑出。

- **主题层**集中在 [net.ankio.theme](app/src/main/java/net/ankio/theme/)。[Theme.kt](app/src/main/java/net/ankio/theme/Theme.kt) 负责官方 Material 3 接入及显示比例，[DesignTokens.kt](app/src/main/java/net/ankio/theme/DesignTokens.kt) 定义 Beacon Tonal 的颜色、排版和尺寸。[ThemeSettings](app/src/main/java/net/ankio/theme/ThemeSettings.kt) 将旧版 0–6 的组合值转换为明暗模式、壁纸取色与纯黑开关。自选色板独立保存。开启纯黑只在实际深色时覆盖背景，Material 表面色和业务页背景同步生效。
- **通用组件**从 `AnkioTheme.design` 取值。[Design.kt](app/src/main/java/net/ankio/auto/ui/screen/common/Design.kt) 提供页头、卡片、状态标签和宫格。业务页复用这些组件和主题封装，不直接导入 Material 3。窄屏下优先保证金额、可点击区域和确认按钮可见。
- **账单呈现**共用 [BillRow](app/src/main/java/net/ankio/auto/ui/screen/common/BillRow.kt)。分类图标优先用手选图标或可用的远端图。[CategoryIconResolver](app/src/main/java/net/ankio/auto/ui/screen/common/CategoryIconResolver.kt) 再按映射来源、当前名称、类型或通用图标解析。多个来源图标冲突时先看当前名称，仍无结果则取首个具体来源图标。

[BufferRepository](app/src/main/java/net/ankio/auto/ui/screen/bill/BufferRepository.kt) 负责装载与操作前的快照核对，[BillBufferCards](app/src/main/java/net/ankio/auto/ui/screen/bill/BillBufferCards.kt) 负责渲染。编辑字段时 [BillEditorState](app/src/main/java/net/ankio/auto/ui/screen/billeditor/BillEditorState.kt) 通过副本替换界面状态。[BillEditorSaveController](app/src/main/java/net/ankio/auto/ui/screen/billeditor/BillEditorSaveController.kt) 在确认时冻结账单和记忆选项，分别走本地或一木提交，成功后再处理记忆。

## 用户设置与核心缓存

宿主在启动时通过 `PrefManager.bindSettings()` 注入 [SettingsProvider](core/src/main/java/org/ezbook/server/preferences/SettingsProvider.kt)。核心每次读取普通设置都以宿主当前值为准，未设置时由调用方使用默认值，空串则保留各键定义的含义。核心发起的设置写入也走同一入口。无需在启动、恢复或后台任务中复制一份用户偏好到 Room。独立运行 `:core` 时可注入测试实现，未注入时兼容原设置表。

- [PrefStoreBackend](app/src/main/java/net/ankio/auto/utils/PrefStoreBackend.kt) 用 `PrefKey<T>` 关联键名、类型、缺省值和备份读写。保留历史键名与 v203 备份的类型。[PrefManager](app/src/main/java/net/ankio/auto/utils/PrefManager.kt) 通过接口委托聚合记账、一木、交互、AI 与备份五个领域偏好模块。
- [DeviceSecretVault](app/src/main/java/net/ankio/auto/utils/DeviceSecretVault.kt) 隔离本机凭据与服务端点。[AiProfileStore](app/src/main/java/net/ankio/auto/utils/AiProfileStore.kt) 管理模型档案、两个用途的选择与旧配置迁移。业务调用仍经 `PrefManager`。
- Room 的 `SettingModel` 供脚本、摘要哈希、汇率缓存和托管分类等核心状态使用。[数据层说明](core/src/main/java/org/ezbook/server/db/README.md) 列出旧库与备份边界。

## 通知与后台任务

[BillNotification](app/src/main/java/net/ankio/auto/service/BillNotification.kt) 发送的普通记账结果通知和结果胶囊共用 `ACTION_RESULT`。冷启动和 `onNewIntent` 都由 `HomeActivity` 先撤下结果通知，再读取 `PrefManager.billResultClickAction`。默认的 `book_app` 复用[账单页的外部启动逻辑](app/src/main/java/net/ankio/auto/ui/page/BillPage.kt)，本地账本或启动失败时回退到已提交记录。`bills` 回到 `NavRegistry.TABS` 并选中 `HomeTabs.ORDER`，`buffer` 直接打开 `BufferFilter.COMMITTED`。应用内导航用递增序号区分对同一目标的多次点击。待复核、同步失败与待前台同步各自按原动作处理。

## 从来源到提交

```mermaid
flowchart TD
    Input["通知、短信、屏幕识别"] --> Filter["宿主筛选与来源去重"]
    Filter --> Analyze["JsAPI.analysis → BillService"]
    Analyze --> Rules["QuickJS 识别规则"]
    Rules -->|忽略或禁用命中| Discard["记录命中原因，结束"]
    Rules -->|提取成功| Map["账户映射与分类"]
    Rules -->|未命中且获准| AI["识别模型"]
    AI -->|提取成功| Map
    Map --> Persist["保存与合并本地账单"]
    Persist --> Host["宿主确认或自动提交"]
    Host --> Route["AppAdapterManager → ExternalLedger"]
    Route --> Local["本地保存"]
    Route --> URI["调起外部应用"]
    Route --> MCP["一木本地 MCP"]
```

1. [BillService](core/src/main/java/org/ezbook/server/analysis/BillService.kt) 处理新输入和历史样本重放。新输入可关联 `AppDataModel`。重放在提取、映射和分类后返回预览，跳过新账单入库。识别、分类和资产映射分别判断是否需要模型。详见[规则引擎](docs/rule-engine-design.md)。
2. [BillPanelDispatcher](core/src/main/java/org/ezbook/server/analysis/BillPanelDispatcher.kt) 通过宿主安装的 `BillService.inProcessIntentHandler` 分发账单。前台浮窗服务不可用或用户关闭前台服务时，由 [InProcessBillOverlayHost](app/src/main/java/net/ankio/auto/service/overlay/InProcessBillOverlayHost.kt) 接收。浮窗编排集中在 [BillWindowManager](app/src/main/java/net/ankio/auto/service/overlay/BillWindowManager.kt)。
3. [AppAdapterManager](app/src/main/java/net/ankio/auto/adapter/AppAdapterManager.kt) 负责读取所选应用、组装同步选项和注入 URI 调起能力。[ExternalLedger](core/src/main/java/org/ezbook/server/ledger/ExternalLedger.kt) 声明能力并返回 `LedgerSyncResult`。同一版本的并发提交共享结果，回执只能确认对应版本。URI 调起成功只表示系统接受跳转。

[BillManager](core/src/main/java/org/ezbook/server/analysis/BillManager.kt) 在短事务里查找同一交易。没有候选时直接入库，有候选时复制父单，在锁外合并字段并运行分类。提交时重新读取父单，比对通过才在同一事务内更新父单、插入子单并关联来源。如果用户已经编辑、删除或同步该父单，新输入单独存为 `Wait2Edit`，留给用户核对。

### 分类与双边仲裁

[CategoryEngine](core/src/main/java/org/ezbook/server/analysis/CategoryEngine.kt) 依次检查自定义规则、云端分类脚本和可选的 AI 兜底。[CategoryRuleEvaluator](core/src/main/java/org/ezbook/server/analysis/CategoryRuleEvaluator.kt) 负责规则评估。分类结果经映射和当前账本、收支方向的目录校验。试跑共用输入规整和目录校验逻辑，跳过转账。[YiMuReviewRules](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuReviewRules.kt) 将一木备注分别填入商户与商品字段。原分类与地点不参与一木单边规则匹配。

合并时先独立计算两侧分类，一木侧没有有效结果则参考原分类。两侧一致可省去仲裁请求。有实质分歧且允许 AI 分类时，再将合并详情、双方分类与最多 10 笔相似历史交给模型。分类判断不能越过合并安全检查。疑似重复保留原单快照，详情另读 `CategoryTrace` 中的分类来源、映射、两侧候选和参考记录，旧 JSON 缺失的新字段默认为空。

## 一木与本地数据

[YiMuConnection](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuConnection.kt) 根据 MCP 启用状态声明双向能力。断连或关闭静默写入时仍保持原来的主账本。其他应用和一木单向模式使用本地账单列表。

| 路径 | 关键约束 |
| --- | --- |
| [账单列表](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuLedgerReader.kt) | 在线查询并刷新 `external_bill`。浏览历史与新单复核分开。仅完整窗口允许清理已消失且可清理的镜像。离线账单页显示只读缓存。展示 ID 与远端 ID 分开。 |
| [首页月统计](app/src/main/java/net/ankio/auto/ui/screen/home/home/cards/month/MonthlyCardViewModel.kt) | 本地使用 `BillAPI.getMonthlyStats`。双向模式通过 `monthlyStatsOrNull` 读取一木汇总，失败时可复用同来源、月份和本位币的完整月报。同源刷新失败保留已有有效总额，不把最近几笔当作全月数据。 |
| [增量拉取](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuBillPuller.kt) | 首次自动拉取回看 7 天并建立历史基线。增量从上次水位回退 5 分钟，按本地日期分页后按毫秒筛选，窗口完整才推进水位。设置页手动拉取可回溯近 7 天。 |
| [写前查重](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuDuplicateReview.kt) | 普通本地新单提交前实时查重。查询失败不继续盲写或仅凭旧镜像确认。只有异常允许安全降级且用户启用降级时，才可因该异常转用 URI。 |
| [URI 回执](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuSelfWrites.kt) | 在内存保留 3 分钟。首次、增量与手动拉取都先对整批合格候选匹配交易指纹，再按时间差由小到大匹配剩余同方向、同额候选。一条回执只标记一笔 `self_written`，其余候选继续正常复核。 |
| [来源融合](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuFusion.kt) | 锁外评估分类与仲裁，同一笔写回按账单编号互斥，事务内复验来源和镜像。检查方向、金额、时间、币种、卡尾号、既有关联和退款。合并保留远端金额，记录关联及双侧快照。已合并的交易仍可有分类建议。 |
| [复核](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuReviewPipeline.kt) | 没有差异可记作 `reviewed`，有建议为 `pending`，疑似重复为 `duplicate_suspected`。单边新单和多来源融合的自动应用条件不同，见[用户指南](docs/user-guide/accounting-app-selection.md#多渠道合并与分类复核)。 |
| [远端编辑与删除](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuRemoteBills.kt) | 用远端 ID 操作原单。直接编辑外币原单沿用原币金额。账单页删除成功清理对应镜像和关联，保留本地识别历史。冲突对比页的「两笔都不保留」另有清理流程。 |
| [退款](core/src/main/java/org/ezbook/server/refund/) | 候选优先读一木，查询失败可用镜像补充。执行前重新核对原单和可退余额。按策略冲减原消费，或标记原消费并记退款收入。 |

[YiMuRpcClient](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuRpcClient.kt) 负责工具调用和协议解析，不访问数据库。[McpJsonRpc](core/src/main/java/org/ezbook/server/ledger/mcp/McpJsonRpc.kt) 将工具结果一次解包为 `McpToolResponse`，保留外层分页信息与业务数据，解析时不改动原始报文。[YiMuMirrorUpdater](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuMirrorUpdater.kt) 负责已确认写入的镜像与关联更新。通用下载和汇率查询支持取消网络请求，下载先写同目录临时文件，成功后原子替换。

[YiMuBillLocks](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuBillLocks.kt) 协调同笔复核、写入、删除和退款，独立交易可以继续处理。`YiMuSyncBatch` 跟踪写入期间变化的镜像，阻止较早的拉取结果覆盖新状态。月度拉取批量读取镜像主键和退款保护信息，写后使月度缓存失效。

[YiMuLedgerReader](core/src/main/java/org/ezbook/server/ledger/yimu/YiMuLedgerReader.kt) 按连接与查询时间范围记录并发刷新的先后顺序。较新的完整拉取覆盖同一时间段后，较早响应不能再改写该段明细或裁剪更新的记录。被动刷新避开正在处理的账单，业务字段相同时保留原同步时间。自动融合有实际写入计划时，持有对应账单锁后按 ID 回读，核对金额、币种、已退金额和待改字段。

[RefundVerification](core/src/main/java/org/ezbook/server/refund/RefundVerification.kt) 与同步队列共用退款阶段判断。提交收入的结果不明确时，同一连接、同一消费下的其他退款也要等人工核实。确认已入账只在本地核销，确认未入账后才允许再次提交。

[BillBufferViewModel](app/src/main/java/net/ankio/auto/ui/screen/bill/BillBufferViewModel.kt) 把本地父单和外部复核项整理为列表。合并卡保留两侧详情。自动合并条只在「全部」或「待复核」有候选且未进入多选时出现，作用范围为全部疑似重复候选。缓存保留和数据库恢复详见[数据层](core/src/main/java/org/ezbook/server/db/README.md)。

疑似重复的「忽略」只在本地关闭提示，不确认关联。`KEEP_REMOTE` 即使没有改字段也会在线核对原单，归并前重新检查当前连接、待复核项和本地快照。

加载对比卡时批量读取当前连接的活跃关联。已同步的账单再次编辑后也可能关联另一笔一木账单。选择 `DISCARD_BOTH` 后，先核对待删编号集合与展示时一致，再检查所有目标的退款关联，最后逐笔请求删除。只有全部目标确认删除或明确不存在，才清理本地识别账单及其合并子单。此路径不涉及金额换算或 URI 新增。

## 报表与摘要

[PeriodFigures](core/src/main/java/org/ezbook/server/analysis/PeriodFigures.kt) 用汇率快照折算本币，并把缺失汇率的笔数单列。[PeriodMetrics](core/src/main/java/org/ezbook/server/analysis/PeriodMetrics.kt) 统一计算净支出、储蓄率、分类占比和商户排名。按金额和频次分别取前 20 名。图表由 [ChartSeriesBuilder](core/src/main/java/org/ezbook/server/analysis/ChartSeriesBuilder.kt) 与 [ConsumptionInsightsBuilder](core/src/main/java/org/ezbook/server/analysis/ConsumptionInsightsBuilder.kt) 生成，无需把逐笔记录传给页面。AI 摘要仅在构造模型输入时限取每个方向的前 50 个分类和最多 1,000 条交易。

## 模型档案与路由

[PrefManager](app/src/main/java/net/ankio/auto/utils/PrefManager.kt) 维护一份档案库。`Setting.AI_PROFILES` 保存 `id / name / protocol / baseUrl / model` 和可选的 `budget`。[AiProfiles](app/src/main/java/net/ankio/auto/utils/AiProfiles.kt) 显式读写字段与周期 ID，旧档案缺少计费设置时沿用原有行为。档案密钥由 `deviceSecret(Setting.AI_PROFILE_KEYS)` 按 ID 取用。识别端兼容字段 `API_PROVIDER`、`API_URI`、`API_MODEL` 与档案选择一同由宿主管理。

| 用途 | 持久化与取值 | 请求路径 |
| --- | --- | --- |
| 识别模型 | `AI_ACTIVE_PROFILE_ID` → `activeAiProfile()` | `bindAi()` 安装档案与密钥提供者。[AiManager.getInstance()](core/src/main/java/org/ezbook/server/ai/AiManager.kt) 用于自动文本与视觉识账、分类和一木复核、资产映射、退款匹配。 |
| AI 助手模型 | `AI_AGENT_PROFILE_ID` → `effectiveAgentAiProfile()`。空 ID 跟随识别模型。 | [AgentSettings.client()](app/src/main/java/net/ankio/auto/ai/AgentSettings.kt) 读取助手参数和生效档案，由 [AgentProfileResolver.resolve(options, selected)](core/src/main/java/org/ezbook/server/agent/AgentProfileResolver.kt) 组装 `AgentLlmClient`。无档案时保留旧配置解析路径。 |

[App](app/src/main/java/net/ankio/auto/App.kt) 在恢复待处理报告前调用 `PrefManager.bindAi()`，向 `CoreRuntime` 安装两种用途的档案提供者。[AnalysisTaskService](core/src/main/java/org/ezbook/server/analysis/AnalysisTaskService.kt) 创建用户要求的财务报告，[CategoryIconTool](core/src/main/java/org/ezbook/server/ai/tools/CategoryIconTool.kt)、[BookIconTool](core/src/main/java/org/ezbook/server/ai/tools/BookIconTool.kt) 与 [AssetIconTool](core/src/main/java/org/ezbook/server/ai/tools/AssetIconTool.kt) 分别为单个分类、账本和资产推荐图标。这些入口通过 `AiManager.assistant()` 取得生效的助手档案。报告解析失败重试时沿用同一快照。这些请求都计入该档案用量，错误交由报告或编辑页呈现，后台暂停开关与后台错误通知不参与。

[AiProfilePicker](app/src/main/java/net/ankio/auto/ui/screen/intro/ai/AiProfilePicker.kt) 供配置页和聊天页复用。显式选择与识别相同的档案也会固定其 ID。删除或恢复后无效的助手 ID 归为空串。旧的独立助手配置在旧格式迁移分支创建单独档案并绑定。

配置页顶部的两个选择器负责模型分配。档案卡反映实际用途，点击卡片进入编辑。编辑页用当前草稿测试文本、视觉和工具调用，工具探测结果与生效助手的能力缓存隔离。主页面的对话参数、上下文上限获取和工具探测面向当前 AI 助手模型。[AiViewModel](app/src/main/java/net/ankio/auto/ui/screen/intro/ai/AiViewModel.kt) 将草稿与已保存值分开。切换协议、地址和恢复备份时的凭据边界见[安全策略](SECURITY.md#凭据与地址变更)。

[AgentParamsViewModel](app/src/main/java/net/ankio/auto/ui/screen/intro/ai/AgentParamsViewModel.kt) 保存页面内的参数草稿、上下文预算和探测进度。配置重建保留任务。切换模型或进入编辑时取消上一个档案的请求。只有合法的整组预算才写入偏好。

## 用量计费与异常提醒

识账与助手请求使用各自选中的完整档案。两个用途选到同一 ID 时，共用 [AiUsageLedger](core/src/main/java/org/ezbook/server/ai/AiUsageLedger.kt) 的累计值。[ModelReply](core/src/main/java/org/ezbook/server/ai/ModelReply.kt) 归并用量帧，上下文校准用总输入，计费分开计算未命中输入、缓存命中和输出。

| 协议 | 输入与缓存 | 输出 |
| --- | --- | --- |
| OpenAI Chat、Responses | 从总输入扣除缓存命中，Chat 也兼容 `prompt_cache_hit_tokens` | `completion_tokens` 或 `output_tokens` |
| Gemini | 从 `promptTokenCount` 扣除 `cachedContentTokenCount` | 候选与思考 token 相加 |
| Anthropic | 普通输入加缓存创建按输入价计，缓存读取按命中价计。分帧累积时保留起始帧的输入。 | 采用已报告的累计输出 |

账本按每次实际报告的用量乘以当次单价，再除以一百万。缺少用量的回复只增加请求数，输出截断但已报告的用量仍计费。聊天上下文的本地估算不参与计费。周期按设备本地日期从周一、月初、季度首月或元旦起算。计费设置与本机计数的存储边界见[数据层](core/src/main/java/org/ezbook/server/db/README.md#版本差异)。

[AiWire](core/src/main/java/org/ezbook/server/ai/AiWire.kt) 对尚未输出正文、思考或工具增量的临时 HTTP 429 最多重试三次。优先采用 `Retry-After` 的秒数或日期，单次最多等待 15 秒，否则按 1、2、4 秒指数退避并加抖动。HTTP 402 或明确表示配额耗尽的 429 返回 `quota_exceeded`。本机开启超额暂停后，后台请求达到限额时在联网前返回 `budget_exceeded`。

宿主在恢复后台任务之前注册 `CoreRuntime.setAiNoticeHandler`。前后台共享预警与达额提醒。鉴权、接口配置、上游配额和最终限流等请求错误仅由后台任务发通知，同一档案同类错误更新原通知。`ACTION_AI_CONFIG` 经 [HomeActivity](app/src/main/java/net/ankio/auto/ui/activity/HomeActivity.kt) 直达 AI 配置，独立于记账结果的点击偏好。

## 提示词与附加指令

[AiPrompt](core/src/main/java/org/ezbook/server/settings/AiPrompt.kt) 定义五项设置。前四项留空时取内置文本，第五项 `AGENT` 只存用户的附加指令。空白归一为空串，有内容时保留缩进和换行。[全屏编辑器](app/src/main/java/net/ankio/auto/ui/page/settings/PromptEditorPage.kt) 只编辑用户可写部分，[预览](app/src/main/java/net/ankio/auto/ui/screen/prompt/PromptViews.kt) 与对话共用 [systemPrompt](core/src/main/java/org/ezbook/server/agent/AgentProtocol.kt)，示例提问来自本地合成数据。

`AgentSettings.client()` 通过 `AgentOptions` 把附加指令传给助手档案。`ConversationContext.payload` 在脱敏后拼入系统消息，估算上下文时也计入。JSON ReAct 模式把输出约束与工具定义放在附加指令之后。会话压缩和工具探测均不附加个人偏好。

## 助手上下文

[AiAssistantChatPage](app/src/main/java/net/ankio/auto/ui/page/AiAssistantChatPage.kt) 使用 Activity 级 `AgentChatViewModel`，键为 `ai_tab`。跨底栏标签保留对话。业务页带入的技能提示使用独立编辑状态。[深入分析](app/src/main/java/net/ankio/auto/ui/screen/agent/AgentAnalysis.kt) 传入分析时段和可用的汇总，无法取得完整数据时标明不可用。

聊天页切换档案受 `ready` 保护，生成、保存或加载会话时禁用。切换后清除旧用量校准，调用 `AgentLoop.estimateContext(...)` 按新协议估算请求大小，无需发送模型请求。

- [AiProtocol](core/src/main/java/org/ezbook/server/ai/AiProtocol.kt) 统一 OpenAI Chat、OpenAI Responses、Google Gemini、Anthropic Claude。[AgentLoop](core/src/main/java/org/ezbook/server/agent/AgentLoop.kt) 支持原生工具与 JSON ReAct。`maxSteps` 来自 [MAX_MODEL_CALLS](core/src/main/java/org/ezbook/server/ai/ModelReply.kt)，每轮主循环最多 **16 步**，工具请求累计也受 16 次限制。压缩、能力回退等可能涉及额外请求，步数不能当作 HTTP 请求计数。
- [AgentContextManager](core/src/main/java/org/ezbook/server/agent/AgentContextManager.kt) 用模型返回的输入用量校准估算。初始上下文长度 128000，最大输出 8192，压缩阈值 85%。触发线为 `max(1024, (上下文长度 - 输出预留) × 阈值 / 100)`，取整数，初始为 101836。最大输出留空或填 0 时，不强传上限，仍预留 8192 与上下文四分之一中的较小值。
- 超线时可折叠早期工具结果，并把较早的完整问答归纳成摘要，自动压缩保留最近两轮。上下文超限时每轮至多紧急压缩重试一次。
- [SessionCoordinator](app/src/main/java/net/ankio/auto/ui/screen/agent/SessionCoordinator.kt) 负责切换会话与持久化。[PlanExecutionController](app/src/main/java/net/ankio/auto/ui/screen/agent/PlanExecutionController.kt) 处理勾选、应用、撤销和历史记录。单条回复的两种卡片各自持有状态，落盘使用同一份会话快照。
- [AgentSessions](app/src/main/java/net/ankio/auto/ui/screen/agent/AgentSessions.kt) 通过 `AtomicFile` 在 `filesDir/agent_sessions/` 保存索引、问答、摘要、分析上下文及脱敏后的时序轨迹（[TraceTool](core/src/main/java/org/ezbook/server/agent/TraceTool.kt) 白名单展示码与终态）、确认卡和受白名单校验的失败码。进行中通过 [AgentTimeline](app/src/main/java/net/ankio/auto/ui/screen/agent/AgentTimeline.kt) 实时展开思考与工具调用列表；失败或中断的轮次保留轨迹、部分正文与失败码供重进会话后回看或原地重试，且不加入后续上下文。原生工具一次返回多个调用时，先处理该步，再分别交付规则与账单提案。需要继续请求模型的中间说明按首调用序号归入「思考过程」，最终说明与两类卡片共用一条回复。
- [PlanSnapshots](core/src/main/java/org/ezbook/server/agent/PlanSnapshots.kt) 和会话存储之间直接传递 Gson 的 JSON 对象，保留旧版字段与卡片版本。快照区分只读展示和待验证指令。待应用规则按当前库重新提案并核对指纹，旧值变动时保留只读快照。已应用规则按审计记录核对撤销状态。待执行账单在用户再次确认时复验目标与原单，已执行回执不能重放。会话文件不保存可执行脚本、数据库实体或账单撤销凭据。

## 工具与写入确认

[AgentTools](core/src/main/java/org/ezbook/server/agent/AgentTools.kt) 用 `AgentToolDef` 和 `ParamSpec` 定义参数、说明、作用域及执行入口。原生工具和 JSON ReAct 使用同一份定义。通常提供 14 项工具，配图时只追加当前对象的 2 项查询。

### 分类、账本和资产图标

[IconDomain](core/src/main/java/org/ezbook/server/constant/IconDomain.kt) 对应三套白名单及旧的持久化前缀。应用层的 [BuiltinIconResolver](app/src/main/java/net/ankio/auto/ui/screen/common/BuiltinIconResolver.kt) 在搜索时去掉首尾空格，并统一下划线、连字符和空格。AI 返回的键仍按原始白名单精确校验。三个编辑页共用 [IconEditorGrid](app/src/main/java/net/ankio/auto/ui/screen/common/IconPicker.kt) 与 [IconSuggestState](app/src/main/java/net/ankio/auto/ui/screen/common/IconSuggestState.kt)，管理页通过 [rememberIconAssistantLauncher](app/src/main/java/net/ankio/auto/ui/page/IconAssistantLauncher.kt) 发起配图。

- [CategoryIconCatalog](core/src/main/java/org/ezbook/server/constant/CategoryIconCatalog.kt) 定义 97 个稳定 key、`builtin:cate_icon_<key>` 值和中英文检索词。Android 端按 key 绑定 WebP 和本地化标签。分类编辑页只向助手提供文字目录、分类名、父分类和收支类型。返回的 JSON 数组经精确白名单过滤、去重、保序，最多预览 5 个，保存仍需用户操作。
- [匹配分类图标](app/src/main/java/net/ankio/auto/ui/screen/agent/AgentSkills.kt) 使用 [两个只读工具](core/src/main/java/org/ezbook/server/agent/CategoryIcons.kt)。`list_builtin_icons` 按需查目录，`list_category_icons` 可按账本、方向和缺失状态分页查真实分类。批量修改走 `propose_rule_changes`，每批 1 至 50 个不同的分类 ID，只接受 `UPDATE_CATEGORY_ICON`、`id` 和 `iconKey`。确认与撤销均核对快照，数据库只改对应分类的 `icon` 字段。
- [分类管理](app/src/main/java/net/ankio/auto/ui/page/CategoryPage.kt) 从当前账本发起匹配。快捷浮层与全屏聊天共用 Activity 的 `ai_tab`，扩大时保留流、提案与勾选。关闭浮层后刷新分类列表。设备进程结束后可回看会话，未确认的提案不会自行执行。
- 账本和资产沿用同一套交互。编辑页按 [BookIconCatalog](core/src/main/java/org/ezbook/server/constant/BookIconCatalog.kt) 的 28 个 key 或 [AssetIconCatalog](core/src/main/java/org/ezbook/server/constant/AssetIconCatalog.kt) 的 26 个 key 过滤推荐。显式内置图优先，已有自定义图加载失败时按名称匹配。资产还按类型兜底。匹配结果不会自动写入数据库。
- [账本工具](core/src/main/java/org/ezbook/server/agent/BookIcons.kt)与[资产工具](core/src/main/java/org/ezbook/server/agent/AssetIcons.kt)分别提供 `list_builtin_book_icons` / `list_book_icons` 和 `list_builtin_asset_icons` / `list_asset_icons`。变更类型为 `UPDATE_BOOK_ICON` 和 `UPDATE_ASSET_ICON`。每批只处理同一类目标，每个 ID 一次，确认时原位更新，沿用批次审计与撤销。

### 账本与规则

[AgentToolRegistry](core/src/main/java/org/ezbook/server/agent/AgentToolRegistry.kt) 分发查询与提案。`AppAdapterManager.agentLedger()` 按当前记账应用选择 [McpLedgerAdapter](core/src/main/java/org/ezbook/server/agent/McpLedgerAdapter.kt) 的一木、本地或 URI 实现。

- [账本查询参数](core/src/main/java/org/ezbook/server/agent/LedgerQuery.kt) 对按日期的统计、明细与巡检分别限制为 366、180 和 90 天。按 ID 查明细时忽略日期。工具返回值经 `AgentPrivacy` 处理。实时数据不可用时明确报告缺失，离线结果标注来源。
- `propose_ledger_writes` 预读改删目标并生成提案。待用户勾选确认后，[LedgerWriteExecutor](core/src/main/java/org/ezbook/server/agent/LedgerWriteExecutor.kt) 才执行。可撤销性取决于一木回执或本地操作快照，URI 目标仅支持调起新增。
- `propose_rule_changes` 经校验和试跑生成规则卡。[RuleChangeExecutor](core/src/main/java/org/ezbook/server/agent/RuleChangeExecutor.kt) 在确认时复查目标并记录前后快照。[ManagedEntity](core/src/main/java/org/ezbook/server/agent/ManagedEntity.kt) 区分规则、映射、配置及各类图标，[ManagedEntityJson](core/src/main/java/org/ezbook/server/agent/ManagedEntityJson.kt) 在持久化边界保留旧快照字段和确认指纹，支持原有的审计撤销。规则回滚与历史账单修正分开处理。

[开发与验证](CONTRIBUTING.md) · [识别链路](docs/developer-guide/principles.md) · [项目首页](README.md)
