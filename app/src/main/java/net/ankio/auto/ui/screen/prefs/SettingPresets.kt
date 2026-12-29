package net.ankio.auto.ui.screen.prefs

import android.content.Context
import androidx.annotation.StringRes
import net.ankio.auto.R
import net.ankio.auto.service.YiMuSentinelCoordinator

/** 预览是当前细项的一次快照。只有确认时仍然相同的差异才可应用。 */
internal sealed interface PresetChange {
    val key: String
    @get:StringRes val title: Int
    fun before(context: Context): String
    fun after(context: Context): String
    fun apply(store: PrefStore)

    data class Toggle(override val key: String, override val title: Int, val target: Boolean) : PresetChange {
        // 只创建实际变化的项，所以原值一定等于目标值的反值。
        override fun before(context: Context) = context.getString(if (target) R.string.preset_off else R.string.preset_on)
        override fun after(context: Context) = context.getString(if (target) R.string.preset_on else R.string.preset_off)
        override fun apply(store: PrefStore) = store.setBool(key, target)
    }

    data class Choice(
        override val key: String, override val title: Int,
        val old: String, val target: String, val labels: Map<String, Int>,
    ) : PresetChange {
        override fun before(context: Context) = labels[old]?.let { context.getString(it) } ?: old
        override fun after(context: Context) = context.getString(labels.getValue(target))
        override fun apply(store: PrefStore) = store.setStr(key, target)
    }

    data class ImmediateSync(val threshold: Int) : PresetChange {
        override val key = "delayedSyncThreshold"
        override val title = R.string.setting_delayed_sync_threshold
        override fun before(context: Context) = context.getString(R.string.preset_threshold, threshold)
        override fun after(context: Context) = context.getString(R.string.preset_realtime)
        override fun apply(store: PrefStore) = store.setInt(key, 0)
    }
}

internal data class PresetLevel(
    val id: String,
    @param:StringRes val label: Int,
    @param:StringRes val description: Int,
    val changes: List<PresetChange>,
    @param:StringRes val impact: Int? = null,
)

internal class PresetPref(
    override val key: String,
    override val title: Int,
    private val store: PrefStore,
    private val recommended: String? = null,
    val explanation: () -> Int? = { null },
    val levels: () -> List<PresetLevel>,
    private val onApplied: (PresetLevel) -> Unit = {},
) : Pref {
    override val icon = R.drawable.setting2_icon_rule
    override val enabled = { true }

    // 条件项移除后两档可能完全等价。优先回显推荐档，绝不记录上次点击的档位。
    fun current(options: List<PresetLevel> = levels()): PresetLevel? {
        val matches = options.filter { it.changes.isEmpty() }
        return matches.firstOrNull { it.id == recommended } ?: matches.firstOrNull()
    }

    fun apply(level: PresetLevel) {
        level.changes.forEach { it.apply(store) }
        onApplied(level)
    }
}

internal object SettingPresets {
    private val reviewLabels = mapOf("suggest" to R.string.pref_review_suggest, "auto_apply" to R.string.pref_review_auto)
    private val mergeLabels = mapOf(
        "off" to R.string.pref_merge_off, "conservative" to R.string.pref_merge_conservative,
        "standard" to R.string.pref_merge_standard, "aggressive" to R.string.pref_merge_aggressive,
    )

    private class Diff(val store: PrefStore) {
        val changes = mutableListOf<PresetChange>()
        fun flag(key: String, @StringRes title: Int, target: Boolean) {
            if (store.bool(key) != target) changes += PresetChange.Toggle(key, title, target)
        }
        fun choice(key: String, @StringRes title: Int, target: String, labels: Map<String, Int>) {
            val old = store.str(key)
            if (old != target) changes += PresetChange.Choice(key, title, old, target, labels)
        }
    }

    fun background(store: PrefStore, fx: SystemPrefs.Effects): PresetPref {
        fun level(id: String, label: Int, desc: Int, persistent: Boolean, periodic: Boolean): PresetLevel {
            val diff = Diff(store).apply {
                flag("noForegroundService", R.string.setting_no_foreground_service, !persistent)
                flag("keepAliveOverlay", R.string.setting_keep_alive_overlay, persistent)
                flag("ocrAccessibilityKeepAlive", R.string.setting_ocr_accessibility_keep_alive, persistent)
                if (!persistent) flag("ocrBackTapTrigger", R.string.setting_ocr_back_tap_trigger, false)
                if (store.bool("yimuMcpEnabled")) flag("yimuSyncWorkEnabled", R.string.yimu_work, periodic)
            }
            val impact = when {
                persistent -> R.string.preset_background_impact
                diff.changes.any { it.key == "ocrBackTapTrigger" } -> R.string.preset_back_tap_paused
                else -> null
            }
            val description = if (periodic && !persistent && !store.bool("yimuMcpEnabled"))
                R.string.preset_standard_basic else desc
            return PresetLevel(id, label, description, diff.changes, impact)
        }
        return PresetPref("backgroundPreset", R.string.preset_background, store, "standard",
            explanation = { if (!store.bool("yimuMcpEnabled")) R.string.preset_background_equal else null },
            levels = { listOf(
                level("minimal", R.string.preset_minimal, R.string.preset_minimal_desc, persistent = false, periodic = false),
                level("standard", R.string.preset_standard, R.string.preset_standard_desc, persistent = false, periodic = true),
                level("maximum", R.string.preset_maximum, R.string.preset_maximum_desc, persistent = true, periodic = true),
            ) },
            onApplied = { fx.applyBackgroundPolicy(store.bool("noForegroundService"), store.bool("keepAliveOverlay")) },
        )
    }

    fun recording(store: PrefStore, fx: RecordingPrefs.Effects): PresetPref {
        fun yiMu() = store.str("bookApp") == YiMuSentinelCoordinator.PACKAGE && store.bool("yimuMcpEnabled")
        fun level(id: String, label: Int, desc: Int, record: Boolean, mode: String, merge: String): PresetLevel {
            val diff = Diff(store).apply {
                flag("autoRecordBill", R.string.setting_auto_record_bill, record)
                flag("manualSync", R.string.setting_manual_sync, false)
                val delay = store.int("delayedSyncThreshold")
                if (delay != 0) changes += PresetChange.ImmediateSync(delay)
                if (yiMu()) {
                    flag("yimuMcpSilentWrite", R.string.yimu_silent, record)
                    choice("yimuReviewMode", R.string.yimu_mode, mode, reviewLabels)
                    choice("yimuAutoMergeLevel", R.string.yimu_merge_level, merge, mergeLabels)
                }
            }
            val impact = if (diff.changes.any { it.key == "autoRecordBill" }) R.string.preset_record_impact else null
            val description = when {
                yiMu() -> desc
                record -> R.string.preset_auto_basic
                else -> R.string.preset_check_basic
            }
            return PresetLevel(id, label, description, diff.changes, impact)
        }
        return PresetPref("recordingPreset", R.string.preset_recording, store, "semi",
            explanation = { if (!yiMu()) R.string.preset_recording_equal else null },
            levels = { listOf(
                level("check", R.string.preset_check, R.string.preset_check_desc, false, "suggest", "conservative"),
                level("semi", R.string.preset_semi, R.string.preset_semi_desc, true, "suggest", "standard"),
                level("auto", R.string.preset_automatic, R.string.preset_automatic_desc, true, "auto_apply", "aggressive"),
            ) },
            onApplied = { level ->
                if (level.changes.any { it.key == "autoRecordBill" }) fx.onAutoRecordBillChanged(store.bool("autoRecordBill"))
            },
        )
    }

    fun notifications(store: PrefStore, supportsLive: Boolean, requestPromotion: () -> Unit): PresetPref {
        fun level(id: String, label: Int, desc: Int, live: Boolean, full: Boolean): PresetLevel {
            val diff = Diff(store).apply {
                flag("billResultNotification", R.string.setting_bill_result_notification, live || full)
                flag("billAttentionNotification", R.string.bill_attention_channel, true)
                if (supportsLive) flag("billLiveUpdate", R.string.bill_live_switch, live)
                flag("showSuccessPopup", R.string.setting_bill_auto_record, full)
                flag("showDuplicatedPopup", R.string.setting_duplicated, full)
                flag("landscapeDnd", R.string.setting_landscape_dnd, !full)
            }
            return PresetLevel(id, label, desc, diff.changes, if (live) R.string.preset_live_impact else null)
        }
        return PresetPref("notificationPreset", R.string.preset_notifications, store,
            levels = { buildList {
                add(level("quiet", R.string.preset_quiet, R.string.preset_quiet_desc, live = false, full = false))
                if (supportsLive) add(level("live", R.string.preset_live, R.string.preset_live_desc, live = true, full = false))
                add(level("full", R.string.preset_full, R.string.preset_full_desc, live = false, full = true))
            } },
            onApplied = { if (it.id == "live") requestPromotion() },
        )
    }

    fun ai(store: PrefStore): PresetPref {
        fun level(id: String, label: Int, desc: Int, enabled: Boolean, assist: Boolean, full: Boolean): PresetLevel {
            val diff = Diff(store).apply {
                flag("featureAiAvailable", R.string.setting_ai_feature_available, enabled)
                if (enabled) {
                    flag("aiBillRecognition", R.string.setting_ai_bill_recognition, full)
                    flag("aiVisionRecognition", R.string.setting_ai_vision_recognition, full)
                    flag("aiCategoryRecognition", R.string.setting_ai_category_recognition, assist)
                    flag("aiAssetMapping", R.string.setting_ai_asset_mapping, assist)
                    flag("aiMonthlySummary", R.string.setting_ai_monthly_summary, full)
                }
                if (store.bool("yimuMcpEnabled")) flag("yimuRefundAiEnabled", R.string.yimu_refund_ai, assist)
            }
            val description = if (assist && !full && !store.bool("yimuMcpEnabled"))
                R.string.preset_assist_basic else desc
            return PresetLevel(id, label, description, diff.changes, if (assist) R.string.preset_ai_impact else null)
        }
        return PresetPref("aiPreset", R.string.preset_ai, store, levels = { listOf(
            level("manual", R.string.preset_manual, R.string.preset_manual_desc, enabled = true, assist = false, full = false),
            level("assist", R.string.preset_assist, R.string.preset_assist_desc, enabled = true, assist = true, full = false),
            level("full", R.string.preset_ai_full, R.string.preset_ai_full_desc, enabled = true, assist = true, full = true),
            level("off", R.string.preset_ai_off, R.string.preset_ai_off_desc, enabled = false, assist = false, full = false),
        ) })
    }
}
