package net.ankio.auto.service

import android.content.Context
import android.content.Intent
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.annotation.MainThread
import androidx.lifecycle.lifecycleScope
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import net.ankio.auto.App
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.service.api.ICoreService
import net.ankio.auto.service.api.IService
import net.ankio.auto.service.ocr.OcrCapturePipeline
import net.ankio.auto.service.ocr.OcrTools
import net.ankio.auto.service.ocr.OcrViews
import net.ankio.auto.service.ocr.PageSignatureManager
import net.ankio.auto.service.overlay.SaveProgressView
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.dialog.RememberPageDialog
import net.ankio.auto.ui.utils.DisplayUtils
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.ui.utils.ruleDiscardMessage
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import net.ankio.ocr.OcrProcessor
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.intent.IntentType
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.models.ResultModel
import org.ezbook.server.tools.runCatchingExceptCancel

/**
 * OCR 服务：截取屏幕并完成 OCR / AI 分析。
 *
 * **双击背部触发**由独立子服务 [BackTapOcrTriggerService] 负责，通过 OCR Intent 与本服务协作。
 */
class OcrService : ICoreService() {

    // OCR处理器
    private lateinit var captureContext: Context
    private val processor = lazy {
        OcrProcessor().debug { PrefManager.debugMode }
            .log { string, type -> Logger.log(LogLevel.fromAndroidLevel(type), string) }
    }
    private val ocrProcessor by processor
    private var saveProgressView: SaveProgressView? = null

    private val ocrView = OcrViews()

    /**
     * 服务创建时的初始化
     * 检查必要权限并初始化相关组件
     */
    override fun onCreate(coreService: CoreService) {
        super.onCreate(coreService)

        captureContext = coreService
        coreService.lifecycleScope.launch {
            runCatchingExceptCancel { ocrProcessor.attach(coreService) }
                .onFailure { Logger.w("OCR model unavailable") }
        }
        Logger.i("OCR service initialized")

        refreshKeepAliveOverlay()
    }

    @MainThread
    fun refreshKeepAliveOverlay() {
        if (!PrefManager.keepAliveOverlay) {
            saveProgressView?.destroy()
            saveProgressView = null
        } else if (saveProgressView == null) {
            saveProgressView = SaveProgressView().also { it.show(this, timeoutMs = 0L) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) {

        if (intent?.getStringExtra("intentType") == IntentType.OCR.name) {
            coreService.lifecycleScope.launch {
                val manual = intent.getBooleanExtra("manual", false)
                triggerOcr(manual, intent.getLongExtra(RESERVATION, 0L))
            }
        }

    }

    /**
     * 服务销毁时的清理工作
     */
    override fun onDestroy() {
        saveProgressView?.destroy()
        saveProgressView = null
        ocrView.destroy()
        if (processor.isInitialized()) ocrProcessor.close()
    }

    /* -------------------------------- 业务逻辑 ------------------------------- */

    private var ocrDoing = false

    /**
     * 触发振动反馈
     * 在OCR识别开始时提供触觉反馈
     */
    private fun triggerVibration() {
        try {
            val vibrator = captureContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?: return
            if (!vibrator.hasVibrator()) {
                Logger.w("Device does not support vibration")
                return
            }

            val vibrationEffect =
                VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE)
            vibrator.vibrate(vibrationEffect)
        } catch (e: Exception) {
            Logger.e("Vibration failed", e)
        }
    }

    /**
     * 触发OCR识别
     * 支持多种触发方式：双击背部、Intent、磁贴等
     * 优先展示顶部横幅，手动识别时无横幅则用系统提示。
     */
    @MainThread
    private suspend fun triggerOcr(manual: Boolean, reservation: Long = 0L) {
        if (ocrDoing || !captureLock.tryLock()) {
            SelectToSpeakService.releaseFailed(reservation)
            if (manual) android.widget.Toast.makeText(captureContext, R.string.ocr_busy, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        var recognized = false
        ocrDoing = true
        try {
            val ctx = captureContext
            if (ctx.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) {
                if (manual) ocrView.showError(ctx, ctx.getString(R.string.ocr_unlock_first), true)
                return
            }
            if (PrefManager.landscapeDnd && DisplayUtils.isWindowLandscape(ctx)) {
                if (manual) ocrView.showError(ctx, ctx.getString(R.string.ocr_landscape_paused), true)
                return
            }
            if (!(if (manual) OcrTools.requestPermission() else OcrTools.hasPermission())) return
            if (manual) OcrTools.collapseStatusBar()
            val pkg = OcrTools.getTopApp()
            if (pkg.isNullOrBlank()) {
                if (manual) ocrView.showError(ctx, ctx.getString(R.string.ocr_error_no_foreground_app), true)
                return
            }
            if (!manual && pkg !in PrefManager.appWhiteList) return
            triggerVibration()
            previousBanner?.get()?.destroy()
            previousBanner = java.lang.ref.WeakReference(ocrView)
            recognized = executeOcrFlow(pkg, manual, reservation)
        } catch (e: CancellationException) {
            ocrView.destroy()
            throw e
        } catch (e: Exception) {
            Logger.w("OCR failed: ${e.javaClass.simpleName}")
            ocrView.destroy()
            if (manual) android.widget.Toast.makeText(captureContext, R.string.ocr_error_ocr_failed, android.widget.Toast.LENGTH_SHORT).show()
        } finally {
            if (recognized) SelectToSpeakService.complete(reservation)
            else SelectToSpeakService.releaseFailed(reservation)
            ocrDoing = false
            captureLock.unlock()
        }
    }

    // 保持在同一协程里，取包名、截图或识别被取消都经过同一个 finally。
    private suspend fun executeOcrFlow(packageName: String, manual: Boolean, reservation: Long): Boolean {
        val ctx = captureContext
        try {
            val fingerprint = if (manual) SelectToSpeakService.instance?.collectStructureFingerprint()
                ?.takeIf { it.isNotBlank() } ?: SelectToSpeakService.structFp.orEmpty() else ""
            val activity = SelectToSpeakService.topActivity.orEmpty()
            val (useVision, data) = withContext(Dispatchers.IO) {
                val vision = visionEnabled()
                vision to OcrCapturePipeline(ctx, processor, ocrView).capture(vision, manual, packageName, reservation)
            }
            if (data == null) return false
            if (!useVision && (!AnalysisUtils.inWhitelist(data) || AnalysisUtils.inBlackList(data))) {
                ocrView.showError(ctx, ctx.getString(R.string.ocr_error_keyword_filtered), manual)
                return false
            }
            ocrView.updateStatus(ctx.getString(if (useVision) R.string.ocr_status_ai_analyzing else R.string.ocr_matching_rules))
            val result = withContext(Dispatchers.IO) { send2JsEngine(data, packageName, manual) }
            val bill = result.data?.billInfoModel
            if (bill != null) {
                ocrView.showSuccess(ctx, successAmount(bill)) {
                    if (manual && PrefManager.ocrAccessibilityAutoTrigger &&
                        !PageSignatureManager.matches(packageName, activity, fingerprint)) {
                        val host = if (ctx is CoreService) ctx
                        else net.ankio.auto.service.overlay.InProcessBillOverlayHost.hostContext
                        RememberPageDialog.show(host, packageName, activity, fingerprint)
                    }
                }
            } else {
                showNoBillResult(ctx, result, manual)
            }
            return bill != null
        } finally {
            if (!PrefManager.ocrAccessibilityKeepAlive) {
                runCatching { SelectToSpeakService.instance?.disableSelf() }
                    .onFailure { Logger.w("Disabling accessibility service failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    internal fun showNoBillResult(ctx: Context, result: ResultModel<*>, manual: Boolean) {
        val notice = result.ruleDiscardMessage(ctx)
        if (notice != null) {
            ocrView.dismiss()
            if (manual) ToastUtils.info(notice)
            return
        }
        // BillService 未命中时，404 的 AI 提示只来自本地生成的安全诊断。
        val message = result.msg.takeIf { manual && result.code == 404 && it.startsWith("AI ") }
        ocrView.showError(ctx, message ?: ctx.getString(R.string.ocr_no_bill), manual)
    }

    /**
     * 将识别结果交给 JS 引擎做规则/AI 识别。
     * 开启视觉识别时传 image，body 为 data:image/xxx;base64,xxx，核心据此识别为图片。
     */
    private suspend fun send2JsEngine(
        text: String,
        app: String,
        manual: Boolean = false
    ): ResultModel<BillResultModel> {
        val result = JsAPI.analysis(
            DataType.OCR,
            text,
            app,
            fromAppData = false,
            manual = manual,
        )

        if (result.data != null) {
            Logger.i("Bill recognized: id=${result.data?.billInfoModel?.id}")
        } else if (result.code >= 400) {
            Logger.w("Analysis failed: code=${result.code}")
        }
        return result
    }

    companion object : IService {
        private val captureLock = Mutex()
        private var previousBanner: java.lang.ref.WeakReference<OcrViews>? = null
        private const val RESERVATION = "ocr_reservation"

        internal fun successAmount(bill: BillInfoModel): String {
            val code = if (bill.currency.isBlank()) PrefManager.baseCurrency else bill.currencyCode()
            return BillTool.currencySymbol(code) + String.format("%.2f", bill.money)
        }

        internal fun visionEnabled(): Boolean {
            if (!PrefManager.featureAiAvailable || !PrefManager.aiVisionRecognition || !PrefManager.aiBillRecognition) {
                return false
            }
            // 超额时就地提取文字交给本地规则，避免只留下一张无法送往模型的截图。
            val profile = PrefManager.activeAiProfile()?.first ?: return true
            return !AiUsageLedger.backgroundPaused(profile)
        }

        /** 使用固定参数，避免把导出 Activity 的任意 extras 或 action 转给服务。 */
        fun request(context: Context, manual: Boolean, reservation: Long = 0L) {
            if (!PrefManager.noForegroundService) {
                val intent = Intent(context, CoreService::class.java)
                    .putExtra("intentType", IntentType.OCR.name).putExtra("manual", manual)
                    .putExtra(RESERVATION, reservation)
                if (runCatching { context.startForegroundService(intent) }.getOrNull() != null) return
                if (manual) net.ankio.auto.ui.utils.ToastUtils.warn(R.string.fgs_start_failed)
            }
            val app = context.applicationContext
            App.launch {
                val single = OcrService()
                single.captureContext = app
                try {
                    single.triggerOcr(manual, reservation)
                } finally {
                    // 结果横幅自带退场计时。单次识别不注册保活窗口或传感器。
                    if (single.processor.isInitialized()) single.ocrProcessor.close()
                }
            }
        }



        /**
         * 检查是否有使用情况访问权限
         */
        override fun hasPermission(): Boolean {
            return OcrTools.hasPermission()
        }

        /**
         * 启动权限设置页面
         */
        override fun startPermissionActivity(context: Context) = Unit
    }
}
