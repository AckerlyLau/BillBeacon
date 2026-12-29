package net.ankio.auto.ui.screen.prefs

import android.content.Context
import net.ankio.auto.R
import net.ankio.auto.util.LangList
import net.ankio.auto.utils.PrefManager
import java.util.Locale

internal object AppearancePrefs {
    fun store(): PrefStore = TablePrefStore(
        bools = mapOf(
            "roundStyle" to ({ PrefManager.uiRoundStyle } to { v: Boolean -> PrefManager.uiRoundStyle = v }),
            "isExpenseRed" to ({ PrefManager.isExpenseRed } to { v: Boolean -> PrefManager.isExpenseRed = v }),
            "isIncomeUp" to ({ PrefManager.isIncomeUp } to { v: Boolean -> PrefManager.isIncomeUp = v }),
        ),
        strs = mapOf("language" to ({ PrefManager.language } to { v: String -> PrefManager.language = v })),
    )

    fun languageOptions(ctx: Context): List<Pair<String, String>> = LangList.LOCALES.map { tag ->
        if (tag == "SYSTEM") ctx.getString(R.string.lang_follow_system) to tag
        else {
            val l = Locale.forLanguageTag(tag)
            l.getDisplayName(l) to tag
        }
    }

    fun controller(store: PrefStore, applyLocale: (String) -> Unit): PrefsController {
        fun sw(key: String, icon: Int, title: Int, summary: Int) =
            SwitchPref(key, icon, title, summary, { store.bool(key) }, { store.setBool(key, it) })
        return PrefsController(listOf(
            PrefSection(R.string.preset_appearance_group, listOf(
                ChoicePref("language", R.drawable.setting2_icon_language, R.string.settings_language, ::languageOptions,
                    { store.str("language") }, { tag ->
                        if (tag != store.str("language")) {
                            store.setStr("language", tag)
                            applyLocale(tag)
                        }
                    }),
                sw("roundStyle", R.drawable.setting2_icon_round_theme, R.string.setting_round_style, R.string.setting_round_style_summary),
                sw("isExpenseRed", R.drawable.ic_palette, R.string.settings_expense_red_color, R.string.settings_expense_red_color_summary),
                sw("isIncomeUp", R.drawable.ic_trending_up, R.string.settings_income_up_arrow, R.string.settings_income_up_arrow_summary),
            )),
        ))
    }
}
