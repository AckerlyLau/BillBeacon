/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package net.ankio.auto.update

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.RequestsUtils
import net.ankio.auto.http.api.RulePackFailure
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.http.api.RuleManageAPI
import net.ankio.auto.http.license.RuleAPI
import net.ankio.auto.storage.CacheManager
import net.ankio.auto.storage.Logger
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.dialog.UpdateDialog
import net.ankio.auto.ui.utils.LoadingUtils
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.CoroutineUtils.launchOnMain
import net.ankio.auto.utils.CoroutineUtils.withMain
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.engine.RuleGenerator
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.File

/**
 * 规则更新工具类：负责检查并执行规则更新。
 *
 * 职责：
 * - 检查云端规则版本
 * - 展示更新对话框
 * - 下载并应用规则包（含规则与分类映射）
 */
object RuleUpdateHelper {
    private val updating = Mutex()

    /** 是否允许自动检查规则更新 */
    fun isAutoCheckEnabled(): Boolean = PrefManager.autoCheckRuleUpdate

    suspend fun check(fromUser: Boolean = false): UpdateModel? {
        if (fromUser) ToastUtils.info(R.string.check_update)
        return runCatchingExceptCancel {
            val json = RuleAPI.lastVer(fromUser || PrefManager.ruleVersion.isEmpty())
            val model = requireNotNull(VersionUtils.fromJSON(json))
            model.takeIf { VersionUtils.isCloudVersionNewer(PrefManager.ruleVersion, it.version) }
        }.onSuccess {
            if (it == null && fromUser) ToastUtils.info(R.string.no_need_to_update)
        }.onFailure {
            CacheManager.remove("rule_version")
            reportFailure(R.string.rule_check_failed, it, fromUser)
        }.getOrNull()
    }

    private fun reportFailure(stage: Int, error: Throwable, notify: Boolean) {
        val reason = when (error) {
            is RulePackFailure -> when (error.stage) {
                RulePackFailure.Stage.METADATA -> autoApp.getString(
                    R.string.rule_metadata_failed, LogPrivacy.clean(error.rule.orEmpty()).take(72)
                )
                RulePackFailure.Stage.COMPILER -> autoApp.getString(R.string.rule_compiler_failed)
                RulePackFailure.Stage.SCRIPT -> autoApp.getString(
                    R.string.rule_script_failed, LogPrivacy.clean(error.rule.orEmpty()).take(72)
                )
                RulePackFailure.Stage.CHANGED -> autoApp.getString(R.string.rule_changed)
                RulePackFailure.Stage.STORAGE -> autoApp.getString(R.string.rule_storage_failed)
            }
            is RequestsUtils.HttpException -> "HTTP ${error.code}"
            is java.net.UnknownHostException -> autoApp.getString(R.string.rule_dns_failed)
            is javax.net.ssl.SSLException -> autoApp.getString(R.string.rule_tls_failed)
            is java.net.SocketTimeoutException -> autoApp.getString(R.string.rule_timeout)
            is java.net.ConnectException -> autoApp.getString(R.string.rule_connect_failed)
            is com.google.gson.JsonParseException, is IllegalArgumentException ->
                autoApp.getString(R.string.rule_invalid_format)
            is java.io.IOException -> autoApp.getString(R.string.rule_io_failed)
            else -> error.javaClass.simpleName
        }
        val message = "${autoApp.getString(stage)} · $reason"
        Logger.w(message)
        if (notify) ToastUtils.error(message)
    }

    /**
     * 检查规则更新，如有更新则弹窗并在用户确认后执行更新。
     *
     * @param context 用于展示 UI
     * @param fromUser 是否用户主动触发（决定提示文案）
     * @param onUpdated 更新完成后的回调（用于刷新 UI）
     */
    suspend fun checkAndShow(context: Context, fromUser: Boolean, onUpdated: (() -> Unit)? = null) {
        val update = check(fromUser) ?: return

        withMain {
            BaseSheetDialog.create<UpdateDialog>(context)
                .setUpdateModel(update)
                .setRuleTitle(context.getString(R.string.rule))
                .setOnClickUpdate {
                    launchOnMain {
                        if (updateRule(context, update)) withMain { onUpdated?.invoke() }
                    }
                }
                .show()
        }
    }

    /**
     * 执行规则更新：下载、解压、落库并更新本地版本信息。
     */
    suspend fun updateRule(context: Context, updateModel: UpdateModel): Boolean = updating.withLock {
        withContext(Dispatchers.IO) {
            val file = context.cacheDir.resolve("rule.zip")
            val zipDir = context.cacheDir.resolve("rule")
            var stage = R.string.rule_prepare_failed
            var loading: LoadingUtils? = null
            try {
                runCatchingExceptCancel {
                    withMain {
                        loading = LoadingUtils(context).also { it.show(context.getString(R.string.downloading)) }
                    }
                    check(zipDir.deleteRecursively())
                    if (file.exists()) check(file.delete())
                    stage = R.string.rule_download_failed
                    check(RuleAPI.download(updateModel.version, file))
                    val passwd = if (VersionUtils.isCloudVersionNewer("v0.5.6", updateModel.version)) {
                        PrefManager.token
                    } else null

                    stage = R.string.rule_unpack_failed
                    ZipUtils.unzip(file.absolutePath, zipDir.absolutePath, passwd) { filename ->
                        loading?.setText(
                            context.getString(R.string.unzip, filename.substringAfterLast("/"))
                        )
                    }
                    loading?.setText(context.getString(R.string.unzip_finish))
                    val distDir = if (VersionUtils.isCloudVersionNewer("v0.5.6", updateModel.version)) {
                        zipDir
                    } else {
                        zipDir.resolve("home/runner/work/AutoRule/AutoRule/dist")
                    }

                    stage = R.string.rule_install_failed
                    applyPack(distDir, updateModel.version)

                    stage = R.string.rule_version_failed
                    PrefManager.ruleVersion = updateModel.version
                    PrefManager.ruleUpdate = updateModel.date
                    withMain { ToastUtils.info(R.string.update_success) }
                }.onFailure {
                    CacheManager.remove("rule_version")
                    reportFailure(stage, it, notify = true)
                }.isSuccess
            } finally {
                zipDir.deleteRecursively()
                file.delete()
                withContext(NonCancellable + Dispatchers.Main) { loading?.close() }
            }
        }
    }

    internal suspend fun applyPack(dist: File, version: String) {
        require(version.isNotBlank())
        val root = dist.canonicalFile
        val gson = Gson()
        fun read(path: String): String {
            val file = root.resolve(path)
            require(file.isFile && file.canonicalFile == file.absoluteFile)
            return file.readText().also { require(it.isNotBlank()) }
        }
        fun array(path: String) = gson.fromJson(read(path), JsonArray::class.java)
            .also { require(it.size() > 0) }
        fun text(value: com.google.gson.JsonElement?) = requireNotNull(value).asJsonPrimitive.run {
            require(isString && asString.isNotBlank())
            asString.trim()
        }
        val categories = array("category.json").map(::text)
        require(categories.distinct().size == categories.size)
        val scripts = mutableSetOf("common.js", "category.js")
        val auto = PrefManager.autoRecordBill
        fun parseRule(row: com.google.gson.JsonObject, key: String): RuleModel {
            val path = text(row["path"]).removePrefix("./")
            require(path.endsWith(".js") && scripts.add(path) && '\\' !in path)
            require(path.split('/').none { it.isBlank() || it == "." || it == ".." })
            return RuleModel().apply {
                name = text(row["ruleChineseName"])
                systemRuleName = key
                app = text(row["ruleApp"])
                type = when (text(row["ruleType"])) {
                    "app", "helper" -> DataType.DATA.name
                    "notice" -> DataType.NOTICE.name
                    "ocr" -> DataType.OCR.name
                    else -> error("Unsupported rule type")
                }
                js = read(path)
                creator = "system"
                updateAt = System.currentTimeMillis()
                autoRecord = auto
            }
        }
        val rules = array("rules.json").mapIndexed { index, item ->
            var label = "#${index + 1}"
            try {
                val row = item.asJsonObject
                val key = text(row["ruleName"])
                require(RuleGenerator.validIdentifier(key))
                label = key
                parseRule(row, key)
            } catch (_: RuntimeException) {
                throw RulePackFailure(RulePackFailure.Stage.METADATA, label)
            }
        }
        RuleManageAPI.applyRulePack(rules, read("common.js"), read("category.js"), categories, version)
    }
}
