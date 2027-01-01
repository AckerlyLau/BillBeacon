# Room 数据层

BillBeacon v1.4.0 使用 **Room v26**。运行中的库由 `context.getDatabasePath("autoAccount.db")` 定位，备份中的数据库名为 `auto.db`。`.pk` 文件格式版本 203 与数据库版本分别校验。

## 如何读写

[CoreRuntime.init](../runtime/CoreRuntime.kt) 初始化 [Db](Db.kt)。核心用 `Db.get()` 获取当前数据库，宿主通过[进程内 API](../../../../net/ankio/auto/http/api/) 访问。恢复时实例会被替换，避免在长生命周期对象中保存旧 DAO。先完成网络读取、规则解析或解压，再在短事务中提交关联变更。

| 数据 | 使用方式 |
| --- | --- |
| [BillInfoModel](model/BillInfoModel.kt) | 保存本地账单、分组、提交状态、失败原因及分类决策。`appDataId` 指向来源，`categoryTrace` 可为空。 |
| [AppDataModel](model/AppDataModel.kt) | 保存原始输入及规则命中信息。[清理逻辑](dao/AppDataDao.kt) 保留最近 2000 条，也保护账单及指定复核状态仍引用的更早记录。 |
| [external_bill](model/ExternalBillModel.kt) | 以外部来源与远端编号识别镜像。`isExcluded` 与 `isNotBudget` 分别表示不计收支和不计预算。`reviewState` 与 `suggestedPatchJson` 承载复核进度、建议和合并依据。 |
| `mcp_write_audit`、`refund_match` | 前者维护本地与远端账单的关联，后者记录退款匹配。自动清理时要考虑仍有效的关联。 |
| `rule_change_audit` | 记录助手对规则、映射等配置的变更及前后快照，供查看和回滚。 |
| `SettingModel` | 应用内只存脚本、哈希、汇率缓存和托管分类等核心状态。用户偏好由宿主直接提供，凭据键禁止入表。 |

## 疑似重复项如何结案

- [本地结案](../ledger/yimu/YiMuRemoteBills.kt)将复核状态改为 `ignored`，在 `suggestedPatchJson` 中保留合并依据。有待提交的关联父单时，建立关联并标为 `Synced`，避免它重新进入待提交队列。该状态表示已处理，不代表新增过一笔一木账单。
- 选择「两笔都不保留」时，按当前连接核对 `mcp_write_audit` 中的有效关联和退款保护。已删除或确认不存在的远端账单清理相应镜像。全部目标清理成功后，在本地事务中删除识别父单、合并子单及其关联。中途被拒时保留本地账单。
- URI 调起后的短期回执只存内存。[批次匹配](../ledger/yimu/YiMuSelfWrites.kt)沿用现有镜像状态，无需增加表或字段。

## 缓存何时清理

[BillCacheCleaner](BillCacheCleaner.kt) 在一木双向模式下按不同期限清理两种数据。缓冲区列表的时间筛选与数据库删除是两个操作。

- [本地识别记录](dao/BillInfoDao.kt) 的保留期可选 7 或 30 天。只清理父单有有效远端关联、整组均已过期且已同步的记录。任一成员有错误、待复核或相关有效退款时保留整组。单凭 `Synced` 不能删除本地账本的账单。
- [外部镜像](dao/ExternalBillDao.kt) 的到期清理使用 90 天界限，保护开放的复核、相关退款及仍关联待处理账单的记录。镜像和一木原单分开保存。

## 版本差异

以 [DatabaseMigrations.kt](DatabaseMigrations.kt) 的迁移 SQL 和 [Db.kt](Db.kt) 的注册顺序为准。[26.json](../../../../../../../schemas/org.ezbook.server.db.AppDatabase/26.json) 包含 19 张业务表、174 列、14 个索引。

| 升级 | 变化 |
| --- | --- |
| v23 → v24 | `BillInfoModel` 新增 `appDataId` 和 `syncError`，旧行初值为 0 和空串。 |
| v24 → v25 | `external_bill` 新增 `isNotBudget`、`location`、`currency`，旧行初值为 0、空串和空串。 |
| v25 → v26 | 相比 [25.json](../../../../../../../schemas/org.ezbook.server.db.AppDatabase/25.json)，仅 `BillInfoModel` 增加 `categoryTrace TEXT NOT NULL DEFAULT ''`。`MIGRATION_25_26` 为旧行保留空串，不推测过去的分类依据。 |

从 v1.2.2 到 v1.4.0 沿用 v26。宿主通过 [SettingsProvider](../preferences/SettingsProvider.kt) 读写用户偏好，包括模型的两个用途 ID 与助手附加指令。旧库中的用户设置行不会覆盖已注入的偏好。

分类、账本和资产沿用各自的 `icon` 列。内置图标按[分类](../constant/CategoryIconCatalog.kt)、[账本](../constant/BookIconCatalog.kt)和[资产](../constant/AssetIconCatalog.kt)目录分别存为 `builtin:cate_icon_<key>`、`builtin:book_icon_<key>`、`builtin:asset_icon_<key>`。自动匹配和单项推荐预览不写库。批量配图在事务内按 ID 只更新图标，前后快照保存在 `RuleChangeAuditModel`。确认及按批撤销均复验目标，避免覆盖之后的手动修改。

[ExternalReviewPayload](../ledger/yimu/ExternalReviewPayload.kt) 统一读写 `external_bill.suggestedPatchJson`。复核状态和来源沿用 v26 既有字符串，`localBillId`、`appDataId` 保持在 JSON 顶层，供 SQLite 查询关联与保留期。[RefundMatchMetadata](model/RefundMatchMetadata.kt) 统一读写退款选择依据，保留旧版 `reason` 的各代前缀和原始原因文本。两者均不要求迁移或重写历史行。v1.4.0 在退款元数据中记录收入提交阶段，仍识别旧版已确认但缺少收入关联的记录。

[Db.init](Db.kt) 在正式库缺失时优先检查同目录的 `autoAccount.db.backup`。通过完整性、版本与关键表检查后才将其改回正式文件名。无法确认安全时保留文件并暂停打开数据库，避免创建空库。

[一木目录同步](../ledger/yimu/YiMuCatalogSyncer.kt)优先用远端 ID 匹配旧账本，找不到再按名称匹配。资产按账户名保留本地 ID 和已选图标。

v1.3.2 在 `AI_PROFILES` 的档案 JSON 内增加可选的 [budget](../ai/AiBudgetConfig.kt)，保存单价、币种、周期限额、预警比例和暂停选项。旧备份缺少该字段时计费设置为空。档案密钥仍由宿主单独保管。

[AiUsageLedger](../ai/AiUsageLedger.kt) 使用 `noBackupFilesDir/ai-usage.json` 按档案 ID、周期和币种记录当期用量及提醒标记，不写入 Room 或 `.pk`。重置只影响当前档案的本期记录，删除档案移除其全部用量。请求重试由 [AiWire](../ai/AiWire.kt) 处理，限流与异常通知无需数据库队列。

v1.3.0 的 `bill_result_click_action` 只用于界面跳转，由宿主的 [PrefManager](../../../../../../../../app/src/main/java/net/ankio/auto/utils/PrefManager.kt) 保存在 MMKV，随普通 `.pk` 备份恢复，无需同步到 Room。旧备份缺少该项，或值为空白、无法识别时，使用 `book_app`。

后续若调整结构，应增补迁移和新版本快照，并保留旧文件。

## 导出与恢复

1. `Db.export` 通过 `VACUUM INTO` 生成独立快照。在副本中清除日志、已知凭据设置和含敏感信息的 AI 地址或档案镜像，再压实并导出。运行库的日志不受影响。
2. [BackupFileManager](../../../../../../../../app/src/main/java/net/ankio/auto/storage/backup/BackupFileManager.kt) 将 `auto.index`、`auto.db` 和非凭据偏好等打包。[PreferencesSnapshot](../../../../../../../../app/src/main/java/net/ankio/auto/storage/backup/PreferencesSnapshot.kt) 以活跃键值生成 XML，恢复仍兼容旧 MMKV 快照和旧版 `settings.xml`。支持旧应用标识 `net.ankio.auto`。仅显式开启携带凭据的加密备份才另存 `device_credentials.json`。
3. `Db.import` 在暂存副本中清理、迁移并校验。首次打开后在副本上移除 Room 身份表，重新打开以校验表结构。通过后才关闭当前库并替换。安装偏好期间保留旧库，失败时回滚。

[MigrationTest](../../../../../../test/java/org/ezbook/server/db/MigrationTest.kt) 覆盖 v18 和 v21 至 v25 升到 v26 及导入旧快照。[BackupRoundTripTest](../../../../../../../../app/src/test/java/net/ankio/auto/storage/backup/BackupRoundTripTest.kt) 覆盖备份恢复。变更时同时检查旧记录、偏好、设备凭据和恢复失败后的原库。

[核心模块](../README.md) · [安全策略](../../../../../../../../SECURITY.md)
