# 烽火识账安全策略

安全修复面向 [BillBeacon 最新发布版](https://github.com/AckerlyLau/BillBeacon/releases)。应用 ID 为 `com.ackerly.billbeacon`。以下行为与 v1.3.1 对应。

## 私下报告问题

如果发现凭据外泄、未经确认的写账、越权采集或意外上传，请登录 GitHub，在本仓库的 [Security Advisories](https://github.com/AckerlyLau/BillBeacon/security/advisories) 中选择 [Report a vulnerability](https://github.com/AckerlyLau/BillBeacon/security/advisories/new)。若入口不可用，可在 [Issues](https://github.com/AckerlyLau/BillBeacon/issues) 只写受影响的版本和问题类别，请求私下联系。

私下提供安装来源、系统版本、必要开关、最短复现步骤以及预期和实际结果。请使用虚构样本，**不要发送真实密钥、恢复码、备份、数据库、原始短信、支付截图、会话或完整日志**。如凭据已经公开，请先在服务端撤销或轮换，再移除公开副本。

## 凭据与地址变更

[PrefManager](app/src/main/java/net/ankio/auto/utils/PrefManager.kt) 将设备凭据放在 `noBackupFilesDir` 下独立的 MMKV 存储中。模型档案的名称、协议、地址、模型名与两个用途 ID 可同步到 Room。档案密钥通过 `deviceSecret(Setting.AI_PROFILE_KEYS)` 读取，识别端兼容键 `API_KEY` 也属于设备凭据。请把密钥填在专用字段，勿写进档案名、URL、提示词或规则。

| 操作 | v1.3.1 的处理 | 建议 |
| --- | --- | --- |
| 改 AI 档案 | [编辑器](app/src/main/java/net/ankio/auto/ui/screen/intro/ai/AiViewModel.kt) 比较协议和解析后的地址。切换协议或改变地址会清空草稿中继承的密钥，单改名称或模型不会。取消编辑不改已保存的档案。 | 先确定协议与地址，再填密钥。手动输入的新密钥不再视为继承值，继续改地址时请自行核对。 |
| 恢复普通备份中的模型档案 | 本机已有密钥仅在档案 ID、协议和基础地址都对应时沿用。恢复旧格式配置另按旧配置迁移。 | 换机后重新输入密钥，分别测试识别和助手。 |
| 改一木 MCP 地址 | [一木设置页](app/src/main/java/net/ankio/auto/ui/page/settings/YiMuMcpPage.kt) 单改地址会保留令牌。粘贴带令牌的配置可同时替换两者。已使用的连接改址时记录切换时间，隔离旧镜像和关联。 | 测试连接前先确认令牌与新地址配对。优先保留本机回环限制。 |
| 改 WebDAV 地址或用户名 | 密码绑定到解析后的备份目录和用户名。同一目的地可沿用本机密码。更换目的地或恢复到不匹配的配置后，需重新确认。 | 重新保存密码，匿名服务也要确认空密码。 |
| 改 NAS 账单导出地址 | 导出令牌绑定上传 URL。地址变更后，旧绑定不再提供令牌。 | 确认接收端后重新保存令牌，再检查上传结果。 |

使用档案库时，兼容接口 `boundApiKey(provider, uri)` 只在协议和地址都与当前识别档案一致时返回该密钥。AI 助手按自己选中的档案取密钥。恢复普通备份时，[RestoreHandoff](app/src/main/java/net/ankio/auto/storage/backup/RestoreHandoff.kt) 会先记录本机档案信息，重启时据此判断哪些密钥仍可沿用。

一木本地 MCP 通常使用 `127.0.0.1:8067/mcp`。放开回环限制后仍有局域网地址检查。请只连接可信设备。为远程模型、WebDAV 与 NAS 选用可信的 HTTPS 服务，明文 HTTP 可能暴露内容和凭据。

## 什么数据会离开手机

- **识别和助手。** 本地 OCR 可以在设备上运行。开启相应 AI 功能后，文字、图像、账单、相似历史样本或会话上下文可能传到[各自选中的模型服务](README.md#ai-账务助手与模型档案)。切换 AI 助手模型会保留当前会话。若不想把原有上下文带给另一家服务，先新建会话。
- **助手附加指令。** 这段文字作为普通设置随 `.pk` 备份，也会随对话发给所选的助手模型。请勿填写口令、令牌或其他秘密。输入预览使用离线示例，不会请求模型。
- **工具和诊断。** [AgentPrivacy](core/src/main/java/org/ezbook/server/agent/AgentPrivacy.kt) 和 [LogPrivacy](app/src/main/java/net/ankio/auto/storage/LogPrivacy.kt) 遮蔽凭据等敏感内容。工具结果仍可能含账户、商户、金额、地点或备注。分享前请逐项复查。助手的改账与规则提案要单独确认，查询时已有可能使用账务数据。
- **外部应用。** URI 记账把字段交给目标应用，一木 MCP 可读取或修改远端账本。WebDAV 备份和 [NAS 账单导出](app/src/main/java/net/ankio/auto/export/BillExporter.kt) 是两条独立的数据传输路径。NAS 可导出已同步、待同步和待编辑的本地父单，备份加密开关不控制 NAS 导出。接收端重定向不能跨协议、主机或端口。
- **上游服务。** 云规则下载和激活由 AutoAccounting 作者提供。「系统设置 › 规则与上游服务 › 启用上游规则上报」初始关闭。开启后在待识别数据页主动上报会把样本发给 `bin.ankio.net`。请先去除个人内容。

## 一木冲突复核与删除

多选忽略疑似重复项，以及保留一木原单且未改字段，都只在本机结束复核。选择[两笔都不保留](README.md#多源自动合并与去重)前，请核对两侧来源和关联记录。该操作会请求一木删除原单及识别账单已关联的其他一木记录。

烽火先检查所有目标的本地退款记录。远端删除逐笔执行，无法随本地事务一起回滚。明确提示目标账单不存在时，可继续清理。遇到拒删或连接失败时，烽火保留本地识别账单。请先在一木核对哪些账单仍存在，再决定下一步。

## 保管本机数据和备份

只给需要的功能授权。展开的记账结果通知可能显示分类、金额、账户、商户和账本。可在「交互设置」关闭，或在系统设置中隐藏锁屏通知内容。[点击结果通知](README.md#点击记账结果通知)默认会尝试启动所选的外部记账应用。启动时使用应用入口，不附带这笔交易的金额、账户或备注。要在烽火内查看，可选择账单页或已提交记录。此设置只改变点击去向，不改变通知显示的内容或账单提交方式。

助手问答与压缩摘要保存在应用私有目录，可在助手里清空或删除会话。

[系统备份规则](app/src/main/res/xml/data_extraction_rules.xml) 排除了云备份和设备迁移。应用自己的 [`.pk` 备份](app/src/main/java/net/ankio/auto/storage/backup/BackupFileManager.kt) 不包含助手会话，**普通备份仍含账单、原始识别数据和设置**。如需保护这些内容，请在创建备份前开启「加密新备份」，并把恢复码与文件分开保存。

只有加密且选中「备份中包含服务凭据」时，备份才会另存设备凭据。恢复时，凭据条目中的非空值可替换对应的本机值。应用不会把旧备份普通偏好中的明文凭据当作这类条目导入。恢复前请保留当前备份，恢复后核对服务地址、账号和两个模型用途。

[返回首页](README.md) · [贡献指南](CONTRIBUTING.md)
