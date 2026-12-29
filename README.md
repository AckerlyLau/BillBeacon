<h1 align="center">
  <img src="assets/billbeacon.svg" width="100%" alt="烽火识账 BillBeacon，支付通知、银行短信与屏幕识别汇成一笔咖啡账单">
</h1>

<p align="center">
  <strong>从一条付款通知，到一笔能查来源的账。</strong><br>
  本地记账，也可连接一木、钱迹、一羽或小星。
</p>

<p align="center">
  <a href="https://github.com/AckerlyLau/BillBeacon/releases"><img src="https://img.shields.io/badge/BillBeacon-v1.2.9-50559E?style=flat-square" alt="BillBeacon v1.2.9"></a>
  <img src="https://img.shields.io/badge/Android-15%2B-347D68?style=flat-square" alt="Android 15 及以上">
  <img src="https://img.shields.io/badge/ABI-arm64--v8a-47567A?style=flat-square" alt="arm64-v8a">
  <img src="https://img.shields.io/badge/No--Root-%E2%9C%93-347D68?style=flat-square" alt="无需 Root">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-925619?style=flat-square" alt="GNU GPL-3.0"></a>
</p>

<p align="center">
  <a href="https://github.com/AckerlyLau/BillBeacon/releases/latest"><strong>下载 APK</strong></a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#一木双向记账">一木 MCP</a> ·
  <a href="#ai-账务助手与模型档案">AI 助手</a><br>
  <a href="#界面一览">界面一览</a> ·
  <a href="#提示词管理">附加指令</a> ·
  <a href="#常见问题">常见问题</a> ·
  <a href="#编译与贡献">参与开发</a>
</p>

<p align="center"><sub>源自 <a href="https://github.com/AutoAccountingOrg/AutoAccounting">AutoAccounting</a>（© Ankio）· 非官方版 · <a href="LICENSE">GPL-3.0</a></sub></p>

## 界面一览

**今天花了 44 元。** 咖啡 18 元，午餐 26 元，代垫的 46 元车费标成了「不计收支」。午餐收到两条记录，为什么只记了一次？打开缓冲区，就能对照相差 3 秒的两条来源。

<p align="center">
  <a href="assets/home.png"><img src="assets/home.png" alt="首页显示一木 MCP 服务状态、本月收支、结余与快捷入口" width="31%"></a>
  <a href="assets/bills.png"><img src="assets/bills.png" alt="账单页按日分组，代垫车费同时标记为不计收支和不计预算" width="31%"></a>
  <a href="assets/buffer.png"><img src="assets/buffer.png" alt="缓冲区显示两条已合并的午餐记录，以及北岸咖啡的分类建议" width="31%"></a>
  <br>
  <sub>首页月度概览　·　按日收支　·　合并与复核</sub>
</p>

<p align="center">
  <a href="assets/bill_editor.png"><img src="assets/bill_editor.png" alt="编辑一笔港元午餐，核对折算金额、账户、标签和备注" width="31%"></a>
  <a href="assets/category_selector.png"><img src="assets/category_selector.png" alt="双栏选择器定位到餐饮下的咖啡，支持搜索或直接使用一级分类" width="31%"></a>
  <a href="assets/category_icons.png"><img src="assets/category_icons.png" alt="编辑咖啡分类，按关键词挑选内置彩绘图标" width="31%"></a>
  <br>
  <sub>外币账单编辑　·　双栏分类选择　·　彩绘图标库</sub>
</p>

<p align="center">
  <a href="assets/inbox.png"><img src="assets/inbox.png" alt="在待识别数据里找到咖啡通知，可查看原文、测试规则或请 AI 写规则" width="31%"></a>
  <a href="assets/rules.png"><img src="assets/rules.png" alt="云端识别规则按来源和应用筛选，左栏显示各应用规则数" width="31%"></a>
  <a href="assets/rules_local.png"><img src="assets/rules_local.png" alt="本地规则页单独设置启用与自动记账，支持编辑、删除和 AI 写规则" width="31%"></a>
  <br>
  <sub>待识别数据　·　按应用浏览云端规则　·　维护本地规则</sub>
</p>

<p align="center">
  <a href="assets/ai_skills.png"><img src="assets/ai_skills.png" alt="深色技能库按识别与过滤、分类与映射、账务与复核分组展示九项技能" width="31%"></a>
  <a href="assets/prompts.png"><img src="assets/prompts.png" alt="AI 助理设置列出五项提示词的状态、行数与字符数" width="31%"></a>
  <a href="assets/levels.png"><img src="assets/levels.png" alt="记账自动化可选先核对再入账、半自动、全自动无感或自定义" width="31%"></a>
  <br>
  <sub>深色技能库　·　五项提示词管理　·　记账自动化档位</sub>
</p>

所有截图均由 v1.2.9 的中文界面渲染，使用虚构的账本、通知、模型档案与对话。点击图片可查看原图。

## 核心功能

| 想做的事 | 从哪里开始 | 能看到什么 |
| --- | --- | --- |
| 找回漏记的一笔 | 首页 › 待识别 | 看原文、测试现有规则，或用这条样本编写本地规则 |
| 防止一笔记两次 | 账单 › 账单缓冲区 | 对照支付通知、短信与一木记录，查看合并依据和待办 |
| 看懂本月支出 | 首页 › 本月概览 | 切换月份、隐藏金额、查看收支和结余，带着统计结果追问助手 |
| 让分类更合用 | 分类、分类映射与分类规则 | 搜索父子分类，选择 49 枚内置图标，按商户、时段等条件归类 |
| 核对外币与退款 | 记账设置 › 多币种支持、账单编辑页 | 查看汇率更新时间与折算金额，为退款选择原消费 |
| 调整外观 | 设置 › 外观设置 | Beacon Tonal 基于官方 Material 3，支持明暗模式、动态取色、种子色、AMOLED 纯黑与显示比例 |

## 快速开始

1. **安装**　从 [Releases](https://github.com/AckerlyLau/BillBeacon/releases) 下载适用于 **Android 15 及以上、arm64-v8a** 的 APK。无需 Root。首次尝试可选「仅烽火识账」，暂时不用配置模型。
2. **选来源**　按需授权，在「设置 › 识别与规则」检查应用白名单和数据过滤。回到首页确认服务状态。
3. **先核对一笔**　在「设置 › 记账设置」选「先核对再入账」。收到支付通知后，检查金额、收支方向、分类、账户与账本再保存。
4. **确认到账**　打开账单页。遇到待提交或待复核提示，进入缓冲区看详情。使用外部应用时，可点筛选栏右侧的「打开记账软件」核对原单。

### 采集渠道

| 来源 | 需要开启 | 适合的场景 |
| --- | --- | --- |
| 支付通知 | 通知使用权，允许对应应用 | 微信、支付宝或其他应用发来的支付及到账提醒 |
| 银行短信 | 短信接收权限，允许对应来源 | 银行扣款、还款和入账提醒，可与支付通知交叉核对 |
| 屏幕识别 | 「烽火识账 OCR」无障碍服务 | 在支付详情页用快捷方式或磁贴触发，也可配置记忆页面、双击背部 |

关闭 AI 识账后仍可使用本地 OCR 和规则。想先了解数据如何被处理，可读[一条通知的识别过程](docs/rule-engine-design.md#用一条通知测试)。

### 选择记账软件

在「设置 › 记账设置 › 记账软件」选择目标。切换目标不会搬运旧账单。

| 记账应用 | 烽火的账单页 | 提交与修改方式 |
| --- | --- | --- |
| 仅烽火识账 | 本地账单 | 直接保存在本机，可本地编辑 |
| 一木记账，已启用 MCP | 一木实时账单，离线只读缓存 | 按已授权工具查询、写入、修改与删除，可同步目录 |
| 一木记账，未启用 MCP | 本地账单 | 允许 URL Scheme 时可调起一木录入 |
| 钱迹 | 本地账单 | URI 新增，支持账本、账户、手续费和支出报销等字段 |
| 一羽记账 | 本地账单 | URI 新增，支持账本、账户、手续费和标签 |
| 小星记账 | 本地账单 | URI 新增，支持账本、账户、标签和币种 |

> [!TIP]
> URI 会打开目标应用。保存结果请在目标应用核实，改删也请在那里完成。系统限制后台跳转时，点待处理通知或回到前台同步即可。详见[记账应用选择指南](docs/user-guide/accounting-app-selection.md)。

## 一木双向记账

一木和烽火可以在同一部手机上通过 MCP 连接。在线时，烽火的账单页直接查一木，也能看到你在一木手记的账。断开连接后，页面会提示正在使用只读缓存。

1. 在一木开启本地 MCP，按需授权查询和写入工具。在烽火选择「一木记账」，打开「设置 › 记账设置 › 一木本地 MCP」。
2. 粘贴连接配置，点「测试连接并探测工具」。同机使用建议保留「仅允许本机回环地址」，常用地址为 `http://127.0.0.1:8067/mcp`。
3. 需要目录一致时，先备份，再点「立即同步目录」。**一木的账本、分类、账户和标签会替换烽火本地目录。** 名称不同的账户和分类可另设映射。
4. 希望直接入账时，开启「优先 MCP 静默记账」。首次自动拉取会把近 7 天的存量记录标为历史。需要回看这批账单时，手动点「立即拉取一木账单」。

<p align="center">
  <a href="assets/yimu_mcp.png"><img src="assets/yimu_mcp.png" alt="一木本地 MCP 的连接测试、回环限制、静默写入和缓存设置" width="42%"></a>
  <a href="assets/compare.png"><img src="assets/compare.png" alt="对比一木原单与烽火识别结果，选择保留原单、更新一木或两笔都留" width="42%"></a>
  <br>
  <sub>左图配置同机连接，右图对照同一笔午餐的两条来源</sub>
</p>

### 同一笔，还是两笔

一木已经录入午餐，微信又来了一条通知。写入前或拉取账单时，烽火会比对方向、金额、时间和账户等信息。**自动合并保留一木的金额**，上下两条记录各有「详情」，可以追溯原始来源。两张卡的尾号冲突时，留给你核对。

「多渠道自动合并强度」可选关闭、保守、标准或激进。初次使用可保留标准。若遇到疑似重复，在缓冲区展开两侧详情，决定保留一木原单、用识别结果更新一木，或两笔都留。调整规则后，可在「全部」或「待复核」退出多选，点「按规则自动合并全部候选」处理积压项。

### 记过了，分类还要核对吗

**合并与分类复核分开处理。** 北岸咖啡只记了一次，但分类仍是「其他」。烽火会先看分类规则和映射。没有明确结果且已开启 AI 分类时，可参考最多 10 笔相似历史交易复核，一木给出的原分类也能重新检查。

想自己把关，选「仅建议」，先看依据，再改分类、忽略或写回一木。「自动修改」仍受写入权限、规则置信度和退款保护等条件限制。详见[合并与复核策略](docs/user-guide/accounting-app-selection.md#多渠道合并与分类复核)。

> [!IMPORTANT]
> 双向模式下确认删除会删除一木原单。转账、还款和一木的只读标记请在一木修改。提交中断时先查目标账本，确认没有入账再重试。

## AI 账务助手与模型档案

### 从一条漏记通知开始

在「待识别」找到「零钱向北岸咖啡支付18.00元」，点 **AI 写规则 / 屏蔽**。也可以在「识别规则 › 本地规则」点 **AI 写规则**。告诉助手哪条通知漏记了、希望提取哪些字段，或者哪类提醒应当忽略。

<p align="center">
  <a href="assets/ai_rule_review.png"><img src="assets/ai_rule_review.png" alt="助手提议新增本地规则，QuickJS 提取北岸咖啡支出 18 元，另试跑 24 条样本，等待勾选确认" width="42%"></a>
  <a href="assets/ai_assistant.png"><img src="assets/ai_assistant.png" alt="四周工作餐柱状图、笔数与每笔均价对比表，第 2 周支出最高" width="42%"></a>
  <br>
  <sub>左图试跑识别规则，右图追问四周工作餐支出</sub>
</p>

1. **看提案**　助手用结构化条件描述要记录或忽略的内容。本机编译规则，用 QuickJS 在目标报文和同应用、同来源的近期样本上试跑。
2. **看误伤**　图中提取出支出 18 元、北岸咖啡和微信钱包，另外 24 条样本均未命中。试跑最多检查 50 条其他近期样本，结果只代表这批数据。
3. **再确认**　逐项勾选后点「应用选中变更」。要撤销，可在助手抽屉的历史记录中找到对应批次。修改一木历史账单需要另行确认，撤销规则不会反向修改那些账单。[了解试跑与撤销](docs/rule-engine-design.md#通过助手调整规则)

### 从一张图继续追问

点首页「用 AI 助手深入分析」，或在 AI 页提问「最近四周，哪周的工作餐花费最高？」。可以继续问「第 4 周少花了 64 元，是少吃了几次，还是每次便宜了？」助手能用表格、柱状图、折线图、环形图或排行展示结果。

- **技能库**有九个常用任务，可从排查误抓、整理分类规则、补全账户映射开始，也能巡检缓冲区、比较月份或核对异常账单。
- **会话**可新建、切换、重命名和删除。顶部显示上下文占用，长对话可以自动或手动压缩。
- **改账**先出确认卡。核对新增明细、修改差异或删除目标，勾选后再执行。可撤销时卡片会提供「撤销写入」。本地依靠执行快照，一木需要有效的写入日志凭证。只支持 URI 新增的应用无法远程改删。

### 一份档案库，两个用途

在「设置 › AI 助理 › AI 配置」维护模型档案，支持 **OpenAI Chat、OpenAI Responses、Google Gemini、Anthropic Claude** 四种协议。

<p align="center">
  <a href="assets/ai_config.png"><img src="assets/ai_config.png" alt="AI 配置中识别模型选日常识账，AI 助手模型选账务分析，下方列出四种协议的演示档案" width="42%"></a>
  <a href="assets/ai_model_switch.png"><img src="assets/ai_model_switch.png" alt="点击聊天顶部模型名，选择跟随识别模型、指定助手档案或管理模型档案" width="42%"></a>
  <br>
  <sub>同一份档案库　·　聊天中切换助手模型</sub>
</p>

| 用途 | 负责什么 | 配置页如何测试 |
| --- | --- | --- |
| **识别模型** | 账单识别、视觉识图、分类复核、资产映射、退款匹配与月度总结 | 文本测试、视觉测试 |
| **AI 助手模型** | 对话、查账、分析、规则建议与工具调用 | 获取上下文上限、探测工具能力 |

正在编辑档案时，四项测试均指向编辑草稿。平时助手可选 **跟随识别模型**，也可固定到任意一份档案。即使两个用途当前指向同一档案，只有选了「跟随识别模型」，下次切换识别模型时助手才会跟着切换。

点聊天页顶部的模型名即可切换，保留对话和草稿。没有档案时会直接进入配置页。删除助手指定的档案或恢复后找不到该档案时，助手自动回到跟随。删除识别档案后会改用剩余的首个档案。旧格式的独立助手配置迁移时会生成「原助手模型」档案并绑定助手。

### 提示词管理

在「设置 › AI 助理 › 提示词管理」可以编辑五项内容。关闭 AI 功能也能查看、对比和恢复提示词。

**v1.2.9 新增「AI 助手附加指令」**。把常用的提问习惯写一次，以后换话题或切换助手档案也能沿用。比如可以写下这段偏好。

> 先用一句话告诉我结论。<br>
> 请按周对比餐饮开销，分列金额、笔数和每笔均价。<br>
> 把咖啡和工作餐分开列出。

<p align="center">
  <a href="assets/prompt_editor.png"><img src="assets/prompt_editor.png" alt="深色全屏编辑器，按行填写助手回答和对账偏好，当前草稿未保存" width="31%"></a>
  <a href="assets/prompt_diff.png"><img src="assets/prompt_diff.png" alt="账单识别提示词的逐行差异，绿色为新增行，红色为删除行" width="31%"></a>
  <a href="assets/prompt_preview.png"><img src="assets/prompt_preview.png" alt="助手输入预览，可切换工具协议、展开只读系统提示，查看附加指令和合成提问" width="31%"></a>
  <br>
  <sub>带行号编辑　·　逐行对比内置版本　·　离线预览助手输入</sub>
</p>

- **账单识别、资产映射、分类识别、月度总结**可各自修改。清空或恢复默认并保存，以后跟随应用内置版本。
- **AI 助手附加指令**只在助手对话中追加。内置工具契约、数据隔离、写入确认和输出格式始终优先。留空即可停用，不影响其他四项。个人偏好计入上下文，不用于会话压缩或工具能力探测。
- **输入预览**使用合成样例，不查真实账单，也不请求模型。可以切换原生工具和 JSON ReAct，展开查看完整系统提示。在 JSON ReAct 模式下，最终的输出约束位于附加指令之后。预览切换不会更改聊天设置。

> [!IMPORTANT]
> 附加指令会发给你选择的助手模型，也会随普通设置进入备份。请勿在提示词里写入密钥、口令或私人账户信息。

## 设置预设与实时更新

每组预设都能先看变更，再决定是否应用。确认面板只列出会变化的设置及影响。手动调整细项后，应用会按实际值重新判断档位。不符合任何一档时显示「自定义」。

| 在设置里打开 | 可选档位 |
| --- | --- |
| 系统设置 › 后台与保活 | 最小占用、标准、最高保活 |
| 记账设置 › 记账自动化档位 | 先核对再入账、半自动、全自动无感 |
| 交互设置 › 通知设置 | 静默免打扰、灵动胶囊（Android 16 及以上）、完整提示 |
| AI 助理 › AI 参与程度 | 仅手动使用、规则优先 + AI 辅助、全链路 AI 增强、关闭所有 AI |

<p align="center">
  <a href="assets/preset.png"><img src="assets/preset.png" alt="切换到先核对再入账前，预览自动记账、MCP 静默写入与合并强度的变化" width="42%"></a>
  <a href="assets/live.png"><img src="assets/live.png" alt="交互设置中的灵动胶囊、记账结果通知、系统实时更新权限与发送测试胶囊" width="42%"></a>
  <br>
  <sub>应用前核对每项变更　·　检查实时更新权限与试发胶囊</sub>
</p>

Android 16 及以上可在「交互设置 › 通知设置」开启**实时更新胶囊**。收起时，记账结果只显示金额。展开可查看分类图标、账户、商户、账本和时间。点结果会优先打开当前外部记账应用，使用本地账本或无法启动时转到缓冲区的「已提交」。

> [!TIP]
> **在 ColorOS 17 上试试流体云。** 开启记账结果通知与实时更新权限，点「发送测试胶囊」后回到桌面。3 秒后会发送一条模拟支出，显示 10 秒，不会入账。实际展示由系统决定。Android 15 或无法使用实时更新时，按原有通知设置提醒。

## 常见问题

### 支付成功了，为什么没看到记录？

先检查首页服务状态，再看「待识别」。没有原文时，核对来源权限、应用白名单、数据过滤和系统后台限制。有原文但未识别时，点「测试」查看规则匹配结果。已识别但没到账时，去缓冲区的「未提交」查看原因。

### 为什么账单页的金额与流水相加不同？

先检查「不计收支」标记。「不计预算」是另一项独立设置。外币账单还需核对币种与折算汇率。开启「设置 › 记账设置 › 多币种支持」后可以手动刷新，联网失败时可用 14 天以内的有效缓存。缺少有效汇率时不会按 1 比 1 折算，请更新汇率再重试。

### 一木离线或退款没有匹配，应该怎么办？

离线时先看缓存，恢复连接后点重试。退款可手选原消费，提交前核对原单与已退金额。遇到一木拒单或断连，先确认远端结果，再处理本地待办。详见[外币与退款](docs/user-guide/accounting-app-selection.md#外币与退款)。

### 只想用规则，能关闭 AI 吗？

可以。在「AI 助理」选择「关闭所有 AI」。本地规则仍能处理已授权的来源。若只希望主动提问时用 AI，可选「仅手动使用」。

## 安装与升级

当前版本 **v1.2.9**，应用 ID 为 `com.ackerly.billbeacon`。从 v1.0.0 至 v1.2.8 升级，请使用同签名、版本代码更高的安装包。v1.2.2 至 v1.2.9 沿用 Room **v26**。更早的数据库会按版本迁移，升级前建议先备份。

| 版本 | 主要变化 |
| --- | --- |
| **v1.2.9** | 新增 AI 助手附加指令与两种工具模式的输入预览。重制中文界面图集。构建优先尝试 Google 托管的 Maven Central 镜像，保留原仓库兜底。 |
| v1.2.8 | 四项识账提示词可全屏编辑、逐行对比并预览输入。 |
| v1.2.7 | 实时更新展开卡显示更多交易信息，结果通知可打开记账软件，支持延迟试发。 |
| v1.2.6 | 增加四组设置预设与变更预览，集中管理外观和通知。 |
| v1.2.5 | 支持 Android 16 及以上的实时更新胶囊。 |
| v1.2.4 | 桌面、自适应图标与应用内图标统一为靛蓝烽火配色。 |
| v1.2.3 | 统一模型档案库，识别模型与 AI 助手模型可以分开指定。 |
| v1.2.2 | 修正一木读写、外币编辑、退款关联和规则编辑器。支持按规则合并全部候选及从账单页打开外部应用。 |
| v1.2.1 | 多币种开关独立于资产管理。 |
| v1.2.0 | Beacon Tonal 界面、明暗配色与左右滑页过渡。 |

[完整发布记录](https://github.com/AckerlyLau/BillBeacon/releases)

## 备份与迁移

<p align="center">
  <a href="assets/backup.png"><img src="assets/backup.png" alt="数据管理页，加密新备份已开启，备份中包含服务凭据已关闭" width="42%"></a>
  <a href="assets/about.png"><img src="assets/about.png" alt="关于应用显示烽火识账 1.2.9、开源仓库、更新日志、协议及上游致谢" width="42%"></a>
  <br>
  <sub>本地备份与加密选项　·　版本、源码与上游致谢</sub>
</p>

- **换机前**　在「数据管理」创建本地或 WebDAV 的 `.pk` 备份。需要加密时请单独保存恢复码。助手会话留在应用私有目录，不随 `.pk` 迁移。
- **恢复前**　暂停采集，先备份目标设备的现有数据。恢复会替换本地数据库与设置。支持旧应用 `net.ankio.auto` 的 v203 备份，恢复后请核对账本、服务地址和模型用途。
- **服务凭据**　普通备份排除凭据。只有开启加密并主动勾选「备份中包含服务凭据」才会携带相应条目。NAS 账单导出单独配置，无法用来恢复整套应用设置。

## 隐私与反馈

只为要用的采集渠道授权。启用在线 AI 后，文字、图像、交易样本、对话上下文等可能发给所选服务。切换到另一家模型服务前，若不想携带旧上下文，先新建会话。云规则下载和激活由上游 AutoAccounting 作者提供，上游样本上报默认关闭。

[凭据与地址变更](SECURITY.md#凭据与地址变更) · [私下报告安全问题](SECURITY.md#私下报告问题) · [提交一般问题](https://github.com/AckerlyLau/BillBeacon/issues)

## 编译与贡献

使用 JDK 21、Android SDK 37.1、Build Tools 37.0.0 和仓库内的 Gradle Wrapper。部分规则测试需要 `node` 在命令路径中可用。

```bash
./gradlew :app:assembleDebug
./gradlew :core:testDebugUnitTest :app:testDebugUnitTest :ocr:testDebugUnitTest :tap:testDebugUnitTest :test:test
```

[贡献指南](CONTRIBUTING.md) · [系统架构](ARCHITECTURE.md) · [开发原则](docs/developer-guide/principles.md) · [规则引擎](docs/rule-engine-design.md) · [核心模块](core/src/main/java/org/ezbook/server/README.md)

## 致谢与许可

本项目基于 [AutoAccountingOrg/AutoAccounting](https://github.com/AutoAccountingOrg/AutoAccounting) 二次开发，遵循 [GNU GPL-3.0](LICENSE)。烽火识账是非官方独立版本，按原样提供，无任何担保。感谢原作者 [Ankio](https://www.ankio.net)、上游开源的 `theme` 和 `ai` 模块，以及参与开发、测试和反馈的社区贡献者。

Copyright © 2026 [Ankio](https://www.ankio.net) & AutoAccounting Custom Contributors.<br />
Copyright (C) 2026 BillBeacon Contributors.
