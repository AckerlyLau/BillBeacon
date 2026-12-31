---
title: 烽火识账工作原理
description: 从一笔支付定位采集、识别、合并和提交，再检查助手与识账各自使用的模型。
tags: [原理, 开发者]
---

# 一笔账如何进入账本

假设午餐付款后，支付软件先推送通知，银行随后发来短信。应用可能保存两条来源、生成一个本地父单，再关联一木已有的一笔消费。排查时要区分**输入记录、本地账单和目标账本中的交易**。

## 从来源开始定位

| 观察到的现象 | 先查哪里 | 原因 |
| --- | --- | --- |
| 「待识别」中找不到输入 | [通知服务](../../app/src/main/java/net/ankio/auto/service/NotificationService.kt)、[短信接收器](../../app/src/main/java/net/ankio/auto/service/SmsReceiver.kt) 或 [OCR 服务](../../app/src/main/java/net/ankio/auto/service/OcrService.kt) | 系统权限、监听范围、过滤和重复触发检查可能在建单前结束处理。识别截图还要区分本地 OCR 与 AI 视觉。 |
| 输入存在但没账单 | [BillService.analyze](../../core/src/main/java/org/ezbook/server/analysis/BillService.kt) 与[规则测试](../../app/src/main/java/net/ankio/auto/ui/page/DataDialogs.kt) | 命中忽略规则、命中参与匹配的禁用规则以及未能提取交易的结果均可能没有账单。按返回码和命中规则名区分。 |
| 金额正确，分类不对 | [分类与映射](../rule-engine-design.md#分类与映射) | 识别阶段给出的分类可能经过分类规则、目录映射、AI 和合并后的重算。查看最终分类和决策详情。 |
| 两个来源只显示一张卡 | [账单缓冲区](../../app/src/main/java/net/ankio/auto/ui/screen/bill/BillBufferViewModel.kt) | 本地父子单分组和一木跨来源关联都能折叠记录。合并卡可分别查看两侧的依据。 |
| 本地已处理，外部找不到 | [AppAdapterManager](../../app/src/main/java/net/ankio/auto/adapter/AppAdapterManager.kt) | 核对所选应用、账本、渠道与同步失败原因。URI 成功调起无法证明外部账本已保存。 |

## 进程内如何协作

[App](../../app/src/main/java/net/ankio/auto/App.kt) 在启动时接入偏好和宿主回调。[CoreRuntime](../../core/src/main/java/org/ezbook/server/runtime/CoreRuntime.kt) 初始化 Room，异步加载脚本环境并恢复分析任务。`net.ankio.auto.http.api` 是进程内 Kotlin 门面。`JsAPI.analysis` 调用核心，执行脚本时等待 QuickJS 就绪。访问在线模型、上游规则、WebDAV 或一木 MCP 才涉及各自的网络连接。

新输入可先保存为 `AppDataModel`。提取成功后，`BillInfoModel.appDataId` 把本地账单连回输入。重放历史样本可复用提取和分类流程，不重复插入账单。正式处理会保存账单、检查分组，再按需重算父单信息。核心通过回调把结果交回宿主，后者根据配置处理浮窗、确认和提交。

## 一木的读取与写入

- **浏览和拉取分开。** 双向模式下，账单列表在线读一木并更新镜像。断连时只读缓存。浏览历史不会自动把旧账当成待复核的新单。哨兵与手动拉取使用[增量拉取逻辑](../../core/src/main/java/org/ezbook/server/ledger/yimu/YiMuBillPuller.kt)，仅完整查询成功后推进同步进度。
- **先查重，再决定写入。** 写前查重与哨兵拉取都会比较方向、金额、时间、币种、账本和账户信息。查重失败不应继续发起 MCP 新增。多来源合并与分类建议可同时存在。详见[合并和复核](../user-guide/accounting-app-selection.md#多渠道合并与分类复核)。
- **保留交易身份。** 修改和删除使用远端编号。编辑已有外币账单保留原币口径。远端删除成功后清理对应镜像与关联，保留本地识别历史。失败时保留可供用户判断的原因。
- **退款另走匹配流程。** [候选查找](../../core/src/main/java/org/ezbook/server/refund/RefundCandidateFinder.kt) 优先读一木，必要时由缓存补充未覆盖的时间段。写前重新核对消费与可退余额。用户可换单或解除关联。

## 从界面追到模型请求

首页、账单、AI、设置共用主 Activity。[HomeScreen](../../app/src/main/java/net/ankio/auto/ui/screen/home/HomeScreen.kt) 管理底栏和页面切换。业务页使用 Beacon Tonal 的 [`AnkioTheme`](../../app/src/main/java/net/ankio/theme/Theme.kt) 和通用组件，官方 Material 3 的引用集中在主题层。AI 标签页的会话状态归 Activity，切换标签可保留正在生成的回复。从规则等页面带入的提示使用独立编辑状态。

1. 在 [PrefManager](../../app/src/main/java/net/ankio/auto/utils/PrefManager.kt) 查两项选择。`AI_ACTIVE_PROFILE_ID` 选择**识别模型**，用于自动识账、视觉、分类、资产映射和退款匹配。`AI_AGENT_PROFILE_ID` 选择 **AI 助手模型**，用于对话、技能、手动财务报告及分类选图，空字符串表示跟随识别模型。两者读取同一套 `AI_PROFILES`，密钥按档案 ID 从设备凭据区取得。
2. 在 [AI 配置页](../../app/src/main/java/net/ankio/auto/ui/page/settings/AiConfigPage.kt) 查测试目标。编辑档案时，文本、视觉和工具测试只用草稿。主页面的上下文上限查询和工具探测，以及正常对话，都由 [AgentSettings.client()](../../app/src/main/java/net/ankio/auto/ai/AgentSettings.kt) 取得生效的助手档案，再调用 [AgentProfileResolver.resolve(options, selected)](../../core/src/main/java/org/ezbook/server/agent/AgentProfileResolver.kt)。
3. 在 [AiProfilePicker](../../app/src/main/java/net/ankio/auto/ui/screen/intro/ai/AiProfilePicker.kt) 和 [AgentChatViewModel](../../app/src/main/java/net/ankio/auto/ui/screen/agent/AgentChatViewModel.kt) 查快捷切换。生成、保存或载入会话时不可切换。切换后若目标或模式改变，清除旧的用量校准并用 `AgentLoop.estimateContext(...)` 重估占用。聊天页的选择不改识别模型。
4. [AgentLoop](../../core/src/main/java/org/ezbook/server/agent/AgentLoop.kt) 通过客户端支持 OpenAI Chat、OpenAI Responses、Google Gemini、Anthropic Claude。单轮主循环最多 **16 步**，工具请求累计最多 16 次。压缩和重试可能另发请求。接近阈值时可折叠旧工具结果、把早期问答压成摘要。查账可直接返回，改账和改规则要等用户确认。

## 数据兼容

Room **v26** 在 `BillInfoModel` 新增 `categoryTrace TEXT NOT NULL DEFAULT ''`。升级后过去的记录可能没有分类依据。应用内 `.pk` 备份使用格式 203。恢复先迁移并验证数据库副本，再替换运行库。旧本地账本标识 `net.ankio.auto` 兼容映射到 `com.ackerly.billbeacon`。换机后需要单独核对权限、服务地址和凭据。

[数据库与恢复](../../core/src/main/java/org/ezbook/server/db/README.md) · [安全策略](../../SECURITY.md) · [系统架构](../../ARCHITECTURE.md) · [返回首页](../../README.md)
