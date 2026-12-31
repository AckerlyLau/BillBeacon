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

package org.ezbook.server.ai.tools

import com.google.gson.JsonParser
import com.google.gson.JsonObject
import org.ezbook.server.ai.AiManager
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.tools.extractJsonObject
import org.ezbook.server.tools.runCatchingExceptCancel

class AssetTool(private val db: AppDatabase = Db.get()) {
    companion object {
        internal fun usableNames(assets: List<AssetsModel>) = assets.asSequence()
            .filter { it.type != AssetsType.BORROWER && it.type != AssetsType.CREDITOR }
            .map { it.name.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /**
     * 执行资产映射
     * @param asset1 目标账户线索
     * @param asset2 来源账户线索
     * @param app 来源应用
     * @param billType 账单类型
     */
    suspend fun execute(
        asset1: String,
        asset2: String,
        app: String,
        billType: org.ezbook.server.constant.BillType,
    ): JsonObject? {
        val prompt = SettingUtils.aiAssetMappingPrompt()
        // 记录输入参数，便于问题复现与排查
        ServerLog.d("资产匹配请求: type=$billType")
        val assets = db.assetsDao().load()
        val names = usableNames(assets)
        if (names.isEmpty()) return null
        ServerLog.d("资产候选统计：total=${assets.size}, usable=${names.size}")
        val user = PromptInputs.asset(app, billType, asset1, asset2, names.joinToString(","))
        return runCatchingExceptCancel {
            val response = AiManager.getInstance().request(prompt, user).getOrThrow()
            extractJsonObject(response)?.let { JsonParser.parseString(it).asJsonObject }
        }
            .onFailure { ServerLog.e("AI资产匹配解析失败") }
            .getOrNull()
    }
}