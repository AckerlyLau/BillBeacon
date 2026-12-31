---
title: 烽火识账的识别与分类规则
description: 用合成通知说明识别顺序、分类决策、规则试跑和撤销。
tags: [开发者, 规则引擎, OCR]
---

# 识别与分类规则

**识别规则**回答「有没有发生交易，金额和商户是什么」，**分类规则**回答「这笔交易属于哪个账本和分类」。如果交易已准确提取，只需调整归类，可从「分类映射」进入「映射与规则」，无需改金额正则。

## 用一条通知测试

假设应用收到合成文本 `午间食堂 消费 14.00 元`。在本地识别规则的表单中选择对应应用、通知来源和支出类型，填入下列字段。

| 字段 | 示例值 | 本次提取 |
| --- | --- | --- |
| 正则 | `(午间食堂) 消费 ([0-9]+[.][0-9]{2}) 元` | 两个捕获组 |
| 商户 | `$1` | 午间食堂 |
| 金额 | `$2` | 14.00 |

再测一条 `午间食堂 优惠券 14.00 元`，这条正则应当不命中。其他规则或 AI 仍可能给出结果，检查预览里的规则名。若要屏蔽某类消息，可对更具体的文本设置本地忽略规则，并用相似的真实消费格式验证不会误伤。

首页「识别规则」可按云端、本地、应用和来源查规则。「待识别」中的单条数据可用来测试规则或发起「AI 写规则 / 屏蔽」。[DataDialogs.testRule](../app/src/main/java/net/ankio/auto/ui/page/DataDialogs.kt) 以 `fromAppData = true` 重放原始样本，测试本身不再插入一笔交易。

## 执行顺序

宿主将应用、来源类型与内容交给 [JsAPI.analysis](../core/src/main/java/net/ankio/auto/http/api/JsAPI.kt)。[BillService](../core/src/main/java/org/ezbook/server/analysis/BillService.kt) 对新输入先检查重复触发，历史重放与 OCR 跳过这层内容摘要去重。新输入在匹配前保存，便于事后查漏。

[RuleGenerator.recognitionScripts](../core/src/main/java/org/ezbook/server/engine/RuleGenerator.kt) 按应用、来源、创建者和启用状态准备脚本。按以下次序查找首个有效结果。

1. **已启用的本地忽略规则。** 先试原文，必要时再试 `DataConvert` 转换后的不同文本。命中 `ignore: true` 就结束，不再试记账规则或 AI。
2. **已启用的本地记账规则。** 同样先原文后转换文本。单条 `get(data)` 调用失败可跳到下一条，正金额结果会附带规则名。
3. **已启用的云端规则。** 在原始输入上执行。前面已提取成功的账单不会再交给云端规则重新识别。
4. **可选的禁用规则检查。** 仅开启「允许禁用规则参与匹配」且上述均未命中时，依次检查禁用的本地记账规则和云端规则。命中后停止建单。禁用的本地忽略规则不会加入执行。
5. **可选的 AI 识账。** 未命中且开启 AI 功能时，自动识别还要求打开 AI 识账。手动测试非 OCR 样本可以请求模型。手动截图仍受 AI 识账开关约束。[OcrService](../app/src/main/java/net/ankio/auto/service/OcrService.kt) 只有在 AI 功能、AI 识账、AI 视觉均开启时才启用视觉截图路径。其余情况下可用设备 OCR 和规则。

| 测试结果 | 核心返回与页面处理 |
| --- | --- |
| 命中忽略规则 | `CODE_RULE_IGNORED`（210），提示规则名及忽略原因。 |
| 命中参与检查的禁用规则 | `CODE_RULE_DISABLED`（211），提示规则名并说明不记账。 |
| 未提取到账单 | 404，可能携带 AI 失败原因。测试页区分 AI 提示、执行错误与普通未匹配。 |

这三类结果都可有 `data == null`。前两类在新输入上还会记录命中标记与规则名。排查漏记时要同时看状态码和来源记录。

## 编译与运行

[RuleJsBuilder](../app/src/main/java/net/ankio/auto/ui/screen/ruleedit/RuleJsBuilder.kt) 委托 [LocalRuleCompiler](../core/src/main/java/org/ezbook/server/rule/LocalRuleCompiler.kt) 编译结构化表单。`rule_type` 表示通知、应用或 OCR 来源，`type` 表示账单方向或类型。`action` 可为 `record` 或 `ignore`。正则和字段映射以字符串字面量写入脚本。替换时按完整组号处理 `$1` 和 `$10`，已定义但未命中的可选组展开为空串。

[JsExecutor](../core/src/main/java/org/ezbook/server/engine/JsExecutor.kt) 在 QuickJS 中执行脚本，内存上限 32 MiB，栈上限 512 KiB，执行超时 3 秒，`print` 累计输出上限为 1 MiB。整段脚本执行失败时，识别路径可返回空结果继续匹配，调试路径会给出经过处理的错误类型和行号。

## 分类与映射

1. 提取后保留原始账户名，再执行资产映射。转账清空收支分类并解析账本。其他账单进入分类逻辑。
2. [CategoryRuleDao.loadEnabled](../core/src/main/java/org/ezbook/server/db/dao/CategoryRuleDao.kt) 只读取启用的分类规则，按 `sort` 升序、同序按 `id` 降序。自定义规则优先使用清洗后的商户和商品，未命中再运行云端分类脚本。编辑账单时可「记住分类」，也可加上当前时段条件。
3. [CategoryEngine](../core/src/main/java/org/ezbook/server/analysis/CategoryEngine.kt) 对每步输出做分类映射，再按账本及收支方向核对目录。若结果为空、属于「其他」「其它」「未分类」或不能解析，继续下一步。两种规则都未命中才按开关请求 AI。本地仍无有效结果时归入「其他」。
4. [YiMuReviewRules](../core/src/main/java/org/ezbook/server/ledger/yimu/YiMuReviewRules.kt) 对一木新单采用相同顺序。规则的商户与商品都取自一木备注。原分类只在模型复核或回退时提供参考。双边一致无需额外仲裁。有分歧时，开启 AI 分类可结合两侧结果、合并后的订单详情和相似历史作判断。
5. [SimilarBillMatcher](../core/src/main/java/org/ezbook/server/analysis/SimilarBillMatcher.kt) 清理支付渠道字样，比较商户、商品、备注和地点等信息。相似度至少 0.65 才入选，再结合时段、新近程度与金额排序，最多取 10 笔。分类提示优先参考相似历史，其次看本笔描述，最后参考一木原分类。

本地决策依据保存在 `BillInfoModel.categoryTrace`。在缓冲区点「详情」可查看已记录的来源和决策。旧记录可能没有追溯信息。分类建议与[跨渠道查重](user-guide/accounting-app-selection.md#多渠道合并与分类复核)分开处理。

## 通过助手调整规则

- 模型可检索原始样本、识别规则、缓冲区待办和有限的采集配置。通过 `propose_rule_changes` 提交结构化提案。新建、编辑、删除识别规则只针对本地用户规则。云端识别规则可提议切换启用或自动记账状态。
- [RuleChangeValidator](../core/src/main/java/org/ezbook/server/agent/RuleChangeValidator.kt) 检查提案。[CategoryRuleCompiler](../core/src/main/java/org/ezbook/server/rule/CategoryRuleCompiler.kt) 负责分类表达式。修改采集配置只涉及 [CaptureChanges](../core/src/main/java/org/ezbook/server/agent/CaptureChanges.kt) 中的白名单关键词、黑名单关键词、监听应用和备注模板。
分类规则试跑与真实识别共用 [CategoryRuleEvaluator](../core/src/main/java/org/ezbook/server/analysis/CategoryRuleEvaluator.kt) 的输入规整和分类目录校验。转账不参与分类。普通样本保留空商品字段，一木镜像则沿用一木单边规则输入，按原样使用备注。试跑沿用实际账本和资产开关，且不会调用 AI 生成新分类。

- [DryRunEvaluator](../core/src/main/java/org/ezbook/server/agent/DryRunEvaluator.kt) 可在目标样本和同应用同来源至多 50 条其他近期样本上试跑本地识别规则，显示提取、命中和误伤风险。对分类规则则比较变更前后的预测。零命中只说明这批样本没有命中。
- 用户勾选并确认后，[RuleChangeExecutor](../core/src/main/java/org/ezbook/server/agent/RuleChangeExecutor.kt) 复核目标，记录前后快照。撤销前核对当前状态，避免覆盖后续修改。修改历史一木账单需要另外确认，撤销本地规则不会把已改的远端账单一起还原。

云规则下载、激活和主动上报样本的边界见[安全策略](../SECURITY.md)。调试请使用合成输入。

[工作原理](developer-guide/principles.md) · [系统架构](../ARCHITECTURE.md) · [返回首页](../README.md)
