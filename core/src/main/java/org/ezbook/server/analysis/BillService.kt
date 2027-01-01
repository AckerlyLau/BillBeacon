/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package org.ezbook.server.analysis

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.ai.activeAiTarget
import org.ezbook.server.ai.tools.BillTool
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.engine.RuleGenerator
import org.ezbook.server.intent.BillInfoIntent
import org.ezbook.server.log.ServerLog
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.models.ResultModel
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.*
import java.io.Closeable

/**
 * 账单核心业务服务类
 *
 * 该类封装了账单分析、处理和管理的核心业务逻辑，包括：
 * - 基于规则引擎的账单分析
 * - 基于AI的账单分析
 * - 账单分类和处理
 * - JavaScript代码执行
 *
 * 所有与数据库、AI、JS引擎交互的细节都被隐藏在这里，
 * 使得Route层能够保持轻量和简洁。
 *
 * @param db 数据库实例，用于账单数据的存储和查询
 * @param ruleGenerator 规则生成器实例，用于生成JavaScript规则代码
 * @param jsExecutor JavaScript执行器实例，用于执行规则代码
 */
class BillService(
    private val db: AppDatabase = Db.get(),
    private val ruleGenerator: RuleGenerator = RuleGenerator,
    private val jsExecutor: JsExecutor = JsExecutor()
) : Closeable {

    private val categoryRules = CategoryRuleEvaluator(db, jsExecutor, ruleGenerator)
    private val manager = BillManager(db)

    /**
     * 分析账单数据的主要入口方法
     *
     * 根据参数配置，可以选择使用规则引擎或AI进行账单分析。
     * 如果规则分析失败，会自动回退到AI分析。
     * 分析完成后会进行分类处理和后续业务逻辑处理。
     *
     * @param analysisParams 分析参数，包含应用名、数据类型、是否使用AI等配置
     * @param context Android上下文，用于访问系统资源
     * @return 分析结果，包含账单信息、父级账单和是否需要用户操作的标识
     */
    suspend fun analyze(
        analysisParams: AnalysisParams,
        context: Context
    ): ResultModel<BillResultModel> =
        withContext(Dispatchers.IO) {
            val dataType = runCatchingExceptCancel { DataType.valueOf(analysisParams.type) }
                .getOrElse {
                    ServerLog.w("Invalid data type")
                    return@withContext ResultModel<BillResultModel>(
                        400,
                        "Invalid data type",
                        null
                    )
                }

            // 2) 仅对外部数据做重复触发过滤（OCR/图片不参与，每次截图均视为新数据）
            val skipDedup = analysisParams.fromAppData || dataType == DataType.OCR
            if (!skipDedup) {
                val key = MD5HashTable.md5(analysisParams.data)
                val repeated = synchronized(hash) {
                    if (hash.contains(key)) true else {
                        hash.put(key)
                        false
                    }
                }
                if (repeated) {
                    ServerLog.d("Duplicate analysis skipped")
                    return@withContext ResultModel<BillResultModel>(400, "检测到重复触发分析", null)
                }
            }
            // 3) 如有需要，先持久化原始数据
            val appDataModel: AppDataModel? = if (!analysisParams.fromAppData) {
                AppDataModel().apply {
                    data = analysisParams.data
                    app = analysisParams.app
                    type = dataType
                    time = System.currentTimeMillis()
                    image = analysisParams.image  // 必须在 insert 前设置，否则入库时 image 为空
                    id = db.dataDao().insert(this)
                    ServerLog.d("AppData saved: id=$id, type=$type")
                }
            } else null

            // 4) 分析：保持“先规则，后AI”的顺序
            val start = System.currentTimeMillis()
            val ruleMatchResult = analyzeWithRule(analysisParams.app, analysisParams.data, dataType)
            if (ruleMatchResult.discardCode != null) {
                // 前置忽略与禁用规则都留存命中依据，且不再请求 AI 或创建账单。
                appDataModel?.let { model ->
                    model.match = true
                    model.rule = ruleMatchResult.ruleName
                    model.version = SettingUtils.ruleVersion()
                    db.dataDao().update(model)
                    ServerLog.d("Rule matched, discarded: id=${model.id}")
                }
                return@withContext ResultModel<BillResultModel>(
                    ruleMatchResult.discardCode,
                    ruleMatchResult.ruleName,
                    null
                )
            }
            // 规则已命中时不再请求 AI，避免每笔规则账单都额外产生一次 AI 识别请求
            val (aiBill, aiError) = if (ruleMatchResult.billInfo != null) null to null
            else analyzeWithAI(
                analysisParams.app,
                analysisParams.data,
                dataType,
                analysisParams.image,
                analysisParams.manual
            )
            val billInfo: BillInfoModel = ruleMatchResult.billInfo ?: aiBill ?: run {
                ServerLog.w("No valid bill from rule or AI")
                return@withContext ResultModel<BillResultModel>(
                    404,
                    aiError ?: "未分析到有效账单。",
                    null
                )
            }
            ServerLog.d("Parsed bill: type=${billInfo.type}")
            billInfo.appDataId = appDataModel?.id ?: 0L
            billInfo.syncError = ""
            // 保存映射前的原始账户名，供编辑器"记住资产映射"使用
            billInfo.rawAccountNameFrom = billInfo.accountNameFrom
            billInfo.rawAccountNameTo = billInfo.accountNameTo
            // 设置资产映射
            AssetsMap(db).setAssetsMap(
                billInfo, useAi = !billInfo.isUncertain(), createPlaceholders = !analysisParams.fromAppData,
            )
            // 先根据已有的信息进行分类
            categorize(billInfo, dataType)
            val needsTemplate = billInfo.remark.isEmpty()
            if (needsTemplate) {
                billInfo.remark = BillMerger.getRemark(billInfo, context)
            }
            if (analysisParams.fromAppData) {
                return@withContext ResultModel.ok(BillResultModel(billInfo, null))
            }

            val source = requireNotNull(appDataModel).apply {
                match = true
                rule = billInfo.ruleName
                version = if (ruleMatchResult.billInfo != null) SettingUtils.ruleVersion() else ""
            }
            val result = manager.save(billInfo, source) { parent ->
                // 合并后的商户、渠道和识别规则名均可能改变分类。展示名在分类之后才替换。
                val explicitRemark = parent.appDataId == source.id && !needsTemplate
                if (!categorize(parent, dataType) && !explicitRemark) {
                    parent.remark = BillMerger.getRemark(parent, context)
                }
            }
            // 落库后再查已到达的一木镜像。未命中或不可用时仍照常分发浮窗。
            val parent = result.parentInfoModel ?: result.billInfoModel
            val resolved = parent.isUncertain() && runCatchingExceptCancel {
                reconcileUncertain?.invoke(parent.id) == true
            }.onFailure {
                ServerLog.w("Uncertain bill reconciliation failed: ${it.javaClass.simpleName}")
            }.getOrDefault(false)
            if (!resolved) BillPanelDispatcher.enqueue(result)
            BillExportSignal.notifyCommitted()
            ServerLog.d("Analysis done: ${System.currentTimeMillis() - start}ms")
            if (resolved) {
                val bills = db.billInfoDao()
                ResultModel.ok(BillResultModel(
                    bills.queryId(result.billInfoModel.id) ?: result.billInfoModel,
                    result.parentInfoModel?.let { bills.queryId(it.id) ?: it },
                ))
            } else ResultModel.ok(result)
        }

    /**
     * 执行JavaScript代码
     *
     * @param code 要执行的JavaScript代码
     * @param data 传递给JavaScript的数据参数，默认为空字符串
     * @return JavaScript执行结果
     */
    suspend fun executeJs(code: String, data: String = ""): String = jsExecutor.run(code, data)

    // region --- 私有辅助方法 ---

    /** 按顺序尝试本地忽略、本地记账、云端记账。停用的忽略规则不再拦截。 */
    private suspend fun analyzeWithRule(app: String, data: String, dataType: DataType): RuleMatchResult {
        val converted by lazy { DataConvert.convert(data) }
        val scopes = if (SettingUtils.ruleMatchIncludeDisabled()) RuleGenerator.RuleScope.entries
            else listOf(RuleGenerator.RuleScope.Enabled)
        for (scope in scopes) {
            for (creator in listOf("user", "system")) {
                for (js in ruleGenerator.recognitionScripts(app, dataType, creator, scope, db)) {
                    if (js.isBlank()) continue
                    val json = runRule(js, data)
                        ?: (if (creator == "user" && converted != data) runRule(js, converted) else null)
                        ?: continue
                    val ignore = json.safeGetBoolean("ignore")
                    if (ignore && (creator != "user" || scope != RuleGenerator.RuleScope.Enabled)) continue
                    if (ignore || scope == RuleGenerator.RuleScope.Disabled) {
                        return RuleMatchResult(
                            ruleName = formatRuleName(json.safeGetString("ruleName").trim(), dataType),
                            discardCode = if (ignore) CODE_RULE_IGNORED else CODE_RULE_DISABLED,
                        )
                    }
                    return RuleMatchResult(billInfo = parseBillInfo(json, app, dataType, creator))
                }
            }
        }
        return RuleMatchResult()
    }

    private suspend fun runRule(js: String, input: String): JsonObject? {
        val output = executeJs(js, input)
        return runCatchingExceptCancel { Gson().fromJson(output, JsonObject::class.java) }.getOrNull()
    }

    private data class RuleMatchResult(
        val billInfo: BillInfoModel? = null,
        val ruleName: String = "",
        val discardCode: Int? = null,
    )

    /**
     * 使用AI分析账单数据
     * 当 aiVisionRecognition 开启且 image 非空时，将图片直接发给大模型进行视觉识别。
     * @return 成功时返回 BillInfoModel，失败时返回 null 且 errorMsg 会反映 AI 错误信息
     */
    private suspend fun analyzeWithAI(
        app: String,
        data: String,
        dataType: DataType,
        image: String = "",
        manual: Boolean = false
    ): Pair<BillInfoModel?, String?> {
        if (!SettingUtils.featureAiAvailable()) {
            ServerLog.d("AI disabled, skip")
            return null to null
        }
        // 手动截图只表示允许本地 OCR，不能据此把截图或文字发送给 AI。
        if ((!manual || dataType == DataType.OCR) && !SettingUtils.aiBillRecognition()) {
            ServerLog.d("AI bill recognition disabled, skip")
            return null to null
        }
        val useVision = SettingUtils.aiVisionRecognition() && image.isNotBlank()
        ServerLog.d("AI analyzing, useVision=$useVision")
        val result = BillTool().execute(
            data, app, dataType, if (useVision) image else "",
            referenceTime = org.ezbook.server.ai.tools.referenceTimeOf(data, System.currentTimeMillis())
        )
        return result.fold(
            onSuccess = { bill ->
                if (bill == null) {
                    ServerLog.d("AI returned no valid bill")
                    null to null
                } else {
                    val target = activeAiTarget()
                    val provider = target.profile.name.ifBlank { target.protocol.id }
                    bill.apply {
                        ruleName = aiRuleName(provider, target.model)
                        state = BillState.Wait2Edit
                        this.app = app
                        ServerLog.d("AI parsed bill")
                    } to null
                }
            },
            onFailure = {
                val reason = (it as? org.ezbook.server.ai.AiFailure)?.message ?: "AI bill recognition failed"
                ServerLog.e("AI analysis failed: $reason")
                null to reason
            }
        )
    }

    /**
     * 解析账单信息
     * @param json 解析结果
     * @param app 应用
     * @param dataType 数据类型
     * @return 账单信息
     */
    private suspend fun parseBillInfo(
        json: JsonObject,
        app: String,
        dataType: DataType,
        creator: String,
    ): BillInfoModel {
        // 使用安全的 JSON 访问扩展函数
        return BillInfoModel().apply {
            type = runCatchingExceptCancel {
                BillType.valueOf(json.safeGetString("type", "Expend"))
            }.getOrDefault(BillType.Expend)

            this.app = app
            time = json.safeGetLong("time", 0)
            val timeText = json.safeGetString("timeText", "")
            if (time == 0L) {
                ServerLog.d("Time=0, try parse from timeText")
                if (timeText.isEmpty()) {
                    time = System.currentTimeMillis()
                } else {
                    runCatchingExceptCancel {
                        time = DateUtils.toEpochMillis(timeText)
                    }.onFailure {
                        ServerLog.e("Time parse failed, use now")
                        time = System.currentTimeMillis()
                    }
                }
            }
            //  DateUtils.toEpochMillis(timeText)


            money = json.safeGetDouble("money", 0.0).roundAmount()
            fee = json.safeGetDouble("fee", 0.0).roundAmount()
            remark = json.safeGetString("remark")
            shopName = json.safeGetString("shopName")
            shopItem = json.safeGetString("shopItem")
            accountNameFrom = json.safeGetString("accountNameFrom")
            accountNameTo = json.safeGetString("accountNameTo")
            channel = json.safeGetString("channel")

            // 构造 CurrencyModel：获取币种代码并查询汇率
            val rawCurrency = json.safeGetString("currency").trim().uppercase().ifEmpty { "CNY" }
            val multiCurrency = SettingUtils.featureMultiCurrency()
            val baseCurrency = SettingUtils.baseCurrency().trim().uppercase()
            currency = if (multiCurrency && rawCurrency != baseCurrency) {
                // 多币种启用且币种不同，获取汇率
                CurrencyService.buildCurrencyModel(rawCurrency, baseCurrency).toJson()
            } else {
                // 未启用多币种时保留原币种，缺汇率由同步入口提醒核对，不能默认按 1:1 入账。
                if (rawCurrency != baseCurrency) ServerLog.w("Foreign bill requires an exchange rate; multi-currency is off")
                CurrencyModel(
                    code = rawCurrency,
                    baseCurrency = baseCurrency,
                    rate = if (rawCurrency == baseCurrency) 1.0 else 0.0,
                    timestamp = System.currentTimeMillis()
                ).toJson()
            }

            // 格式化规则名称 - 添加数据类型前缀
            val rawRuleName = json.safeGetString("ruleName")
            ruleName = formatRuleName(rawRuleName, dataType)
            
            if (creator == "user" && json.safeGetBoolean("uncertain")) {
                setFlag(BillInfoModel.FLAG_UNCERTAIN, true)
                auto = false
            }
            cateName = json.safeGetString("cateName")
            // 这个地方不要带上bookName，因为这里的数据来源是JS生成的，Js里面不会输出bookName和cateName，但是AI会携带cateName
            if (!this.generateByAi()) {
                val rule = db.ruleDao().query(dataType.name, app, rawRuleName, creator)
                auto = !isUncertain() && rule?.autoRecord == true
                ServerLog.d("Rule matched: auto=$auto")
            }
        }
    }

    /** 返回分类规则是否明确提供了备注，合并时据此决定是否重新套用备注模板。 */
    private suspend fun categorize(bill: BillInfoModel, dataType: DataType): Boolean {
        if (bill.isUncertain()) {
            bill.auto = false
            bill.bookName = resolveBookByNameOrDefault("", db).name
            bill.cateName = "其他"
            bill.recordDecision(CategoryTrace(method = "uncertain", rule = bill.ruleName, result = bill.cateName))
            return false
        }
        if (bill.type == BillType.Transfer) {
            bill.cateName = ""
            bill.bookName = resolveBookByNameOrDefault(bill.bookName, db).name
            return false
        }
        val engine = CategoryEngine.load(categoryRules)
        val choice = engine.classify(bill, dataType)
        bill.bookName = choice.book
        bill.cateName = choice.category.ifBlank {
            CategoryTool.fallbackCategory(CategoryTool.categoryPaths(engine.catalog(choice.book, bill))) ?: "其他"
        }
        if (choice.remark.isNotBlank()) bill.remark = choice.remark
        if (choice.tags.isNotEmpty()) bill.setTagList((bill.getTagList() + choice.tags).distinct())
        bill.recordDecision(choice.trace.copy(result = bill.cateName))
        return choice.remark.isNotBlank()
    }

    /**
     * 关闭服务，释放资源
     *
     * 主要是关闭JavaScript执行器以释放相关资源
     */
    override fun close() {
        jsExecutor.close()
    }

    // endregion

    companion object {
        /** 已命中但不建单。msg 为命中的规则名（可为空），data 保持 null。 */
        const val CODE_RULE_IGNORED = 210
        const val CODE_RULE_DISABLED = 211

        private val hash = MD5HashTable(300_000)

        /** 由宿主按当前记账应用和端点启用，仅检查新捕获的存疑父单。 */
        @Volatile
        var reconcileUncertain: (suspend (Long) -> Boolean)? = null

        /** 宿主入口保留在门面上，队列生命周期独立于单次识账。 */
        var inProcessIntentHandler: ((BillInfoIntent) -> Boolean)?
            get() = BillPanelDispatcher.handler
            set(value) { BillPanelDispatcher.handler = value }
    }
}

/** 采集记录写入和规则试跑归属判定共用同一种来源名称。 */
internal fun formatRuleName(rawRuleName: String, dataType: DataType): String {
    if (rawRuleName.isEmpty()) return rawRuleName

    val prefix = when (dataType) {
        DataType.NOTICE -> "通知"
        DataType.DATA -> "数据"
        DataType.OCR -> "OCR"
    }

    return "$prefix·$rawRuleName"
}

/** AI 识别账单的规则名：优先显示模型名（本地/兼容服务下提供商名不具辨识度），格式保持 "{名称} 生成" */
internal fun aiRuleName(provider: String, model: String): String = "${model.ifBlank { provider }} 生成"
