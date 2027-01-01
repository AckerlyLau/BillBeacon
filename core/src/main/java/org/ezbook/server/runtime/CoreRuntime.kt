package org.ezbook.server.runtime

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiRuntime
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.analysis.AnalysisTaskService
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.db.BillCacheCleaner
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.preferences.SettingsProvider
import org.ezbook.server.tools.runCatchingExceptCancel
import org.ezbook.server.engine.JsNativeLoader
import org.ezbook.server.platform.CoreProcess

/** 进程启动入口。Room 可用后即可接收请求，只有 JS 执行需要等待原生库。 */
object CoreRuntime {
    val application get() = CoreProcess.application
    val versionName get() = CoreProcess.versionName
    val versionCode get() = CoreProcess.versionCode
    val packageName get() = CoreProcess.packageName
    val debugPackage get() = CoreProcess.debugPackage

    @Volatile private var ready = false
    @Volatile var recoveryBlocked = false
        private set

    /** 在 init 和待执行任务恢复前安装。独立核心不绑定宿主。 */
    fun setSettingsProvider(provider: SettingsProvider?) {
        SettingsProvider.current = provider
    }

    fun setDebugMode(enabled: Boolean) {
        ServerLog.debugMode = enabled
    }

    fun setAiSecretProvider(provider: (() -> Collection<String>)?) {
        AiRuntime.secrets = provider
    }

    fun setAiProfileProvider(provider: (() -> Pair<AiModelProfile, String>?)?) {
        AiRuntime.active = provider
    }

    fun setAssistantProfileProvider(provider: (() -> Pair<AiModelProfile, String>?)?) {
        AiRuntime.assistant = provider
    }

    fun setAiNoticeHandler(handler: ((String, String) -> Unit)?) {
        AiRuntime.noticeHandler = handler
    }

    fun setBoundApiKeyProvider(provider: ((String, String) -> String)?) {
        CoreProcess.boundApiKeyProvider = provider
    }

    fun setApiKeyProvider(provider: () -> String) {
        CoreProcess.apiKeyProvider = provider
    }

    fun init(application: Application) = init(application, resumePending = true)

    private fun loadNativeJs() {
        try {
            JsNativeLoader.load()
        } catch (error: LinkageError) {
            Log.w("QuickJS", "Native initialization failed (${error.javaClass.simpleName})")
            throw error
        }
    }

    @Synchronized
    internal fun init(
        application: Application,
        resumePending: Boolean = true,
        loadJs: suspend () -> Unit = ::loadNativeJs,
    ) {
        if (ready && CoreProcess.application === application) return
        ready = false
        try {
            Db.initIfNeeded(application)
            recoveryBlocked = false
        } catch (_: Db.RecoveryRequired) {
            recoveryBlocked = true
            return
        }
        val load = CoreProcess.scope.async(start = CoroutineStart.LAZY) {
            loadJs()
        }
        CoreProcess.attach(application, load)
        AiUsageLedger.attach(application.noBackupFilesDir)
        load.start()
        ServerLog.debugMode = SettingsProvider.current?.get(Setting.DEBUG_MODE)
            ?.toBooleanStrictOrNull() ?: CoreProcess.debugPackage
        if (resumePending) {
            val db = Db.get()
            withIO {
                if (SettingsProvider.current == null) SettingUtils.refreshDebugMode()
                AnalysisTaskService.resumePendingTasks(db)
            }
        }
        ready = true
    }

    fun pruneBillCache(useYiMuLedger: Boolean, days: Int) = withIO {
        runCatchingExceptCancel {
            val result = BillCacheCleaner.pruneIfNeeded(useYiMuLedger, days)
            ServerLog.i("BillCacheCleaner pruned synced=${result.synced} external=${result.external} " +
                "retentionDays=${result.retentionDays}")
        }.onFailure { ServerLog.w("BillCacheCleaner failed") }
    }

    fun isReady(): Boolean = ready
    suspend fun ensureJsLoaded() = CoreProcess.ensureJsLoaded()
    fun withIO(block: suspend () -> Unit) = CoreProcess.withIO(block)
}
