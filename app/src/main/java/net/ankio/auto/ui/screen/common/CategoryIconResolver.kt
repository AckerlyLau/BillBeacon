package net.ankio.auto.ui.screen.common

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import net.ankio.auto.R
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.CategoryIconCatalog

/** 图标键长期保存在分类表中，不能使用构建时生成的资源编号。 */
object CategoryIconResolver {
    const val BUILTIN_PREFIX = "builtin:"

    class Icon internal constructor(
        val key: String,
        @DrawableRes val drawable: Int,
        @StringRes val label: Int,
    ) {
        private val entry = requireNotNull(CategoryIconCatalog.byKey(key))
        val value = entry.value
        internal val terms = (entry.keywords.split(' ') + listOf(key, entry.zhName, entry.enName))
            .map { it.lowercase() }.flatMap { listOf(it, it.replace('-', ' ')) }.distinct()
        fun matches(query: String) = terms.any { it.contains(query, ignoreCase = true) }
    }

    val icons = listOf(
        Icon("dining", R.drawable.cate_icon_dining, R.string.cate_label_dining),
        Icon("meal", R.drawable.cate_icon_meal, R.string.cate_label_meal),
        Icon("breakfast", R.drawable.cate_icon_breakfast, R.string.cate_label_breakfast),
        Icon("takeout", R.drawable.cate_icon_takeout, R.string.cate_label_takeout),
        Icon("coffee", R.drawable.cate_icon_coffee, R.string.cate_label_coffee),
        Icon("milktea", R.drawable.cate_icon_milktea, R.string.cate_label_milktea),
        Icon("snack", R.drawable.cate_icon_snack, R.string.cate_label_snack),
        Icon("bakery", R.drawable.cate_icon_bakery, R.string.cate_label_bakery),
        Icon("fruit", R.drawable.cate_icon_fruit, R.string.cate_label_fruit),
        Icon("grocery", R.drawable.cate_icon_grocery, R.string.cate_label_grocery),
        Icon("fresh", R.drawable.cate_icon_fresh, R.string.cate_label_fresh),
        Icon("feast", R.drawable.cate_icon_feast, R.string.cate_label_feast),
        Icon("alcohol", R.drawable.cate_icon_alcohol, R.string.cate_label_alcohol),
        Icon("transport", R.drawable.cate_icon_transport, R.string.cate_label_transport),
        Icon("subway", R.drawable.cate_icon_subway, R.string.cate_label_subway),
        Icon("taxi", R.drawable.cate_icon_taxi, R.string.cate_label_taxi),
        Icon("bike", R.drawable.cate_icon_bike, R.string.cate_label_bike),
        Icon("fuel", R.drawable.cate_icon_fuel, R.string.cate_label_fuel),
        Icon("parking", R.drawable.cate_icon_parking, R.string.cate_label_parking),
        Icon("car_service", R.drawable.cate_icon_car_service, R.string.cate_label_car_service),
        Icon("car_rental", R.drawable.cate_icon_car_rental, R.string.cate_label_car_rental),
        Icon("train", R.drawable.cate_icon_train, R.string.cate_label_train),
        Icon("flight", R.drawable.cate_icon_flight, R.string.cate_label_flight),
        Icon("ship", R.drawable.cate_icon_ship, R.string.cate_label_ship),
        Icon("travel", R.drawable.cate_icon_travel, R.string.cate_label_travel),
        Icon("hotel", R.drawable.cate_icon_hotel, R.string.cate_label_hotel),
        Icon("shopping", R.drawable.cate_icon_shopping, R.string.cate_label_shopping),
        Icon("daily", R.drawable.cate_icon_daily, R.string.cate_label_daily),
        Icon("clothing", R.drawable.cate_icon_clothing, R.string.cate_label_clothing),
        Icon("beauty", R.drawable.cate_icon_beauty, R.string.cate_label_beauty),
        Icon("haircut", R.drawable.cate_icon_haircut, R.string.cate_label_haircut),
        Icon("nail", R.drawable.cate_icon_nail, R.string.cate_label_nail),
        Icon("glasses", R.drawable.cate_icon_glasses, R.string.cate_label_glasses),
        Icon("laundry", R.drawable.cate_icon_laundry, R.string.cate_label_laundry),
        Icon("express", R.drawable.cate_icon_express, R.string.cate_label_express),
        Icon("moving", R.drawable.cate_icon_moving, R.string.cate_label_moving),
        Icon("digital", R.drawable.cate_icon_digital, R.string.cate_label_digital),
        Icon("software", R.drawable.cate_icon_software, R.string.cate_label_software),
        Icon("cloud", R.drawable.cate_icon_cloud, R.string.cate_label_cloud),
        Icon("appliance", R.drawable.cate_icon_appliance, R.string.cate_label_appliance),
        Icon("housing", R.drawable.cate_icon_housing, R.string.cate_label_housing),
        Icon("property", R.drawable.cate_icon_property, R.string.cate_label_property),
        Icon("furniture", R.drawable.cate_icon_furniture, R.string.cate_label_furniture),
        Icon("utilities", R.drawable.cate_icon_utilities, R.string.cate_label_utilities),
        Icon("telecom", R.drawable.cate_icon_telecom, R.string.cate_label_telecom),
        Icon("repair", R.drawable.cate_icon_repair, R.string.cate_label_repair),
        Icon("housekeeping", R.drawable.cate_icon_housekeeping, R.string.cate_label_housekeeping),
        Icon("flower", R.drawable.cate_icon_flower, R.string.cate_label_flower),
        Icon("entertainment", R.drawable.cate_icon_entertainment, R.string.cate_label_entertainment),
        Icon("game", R.drawable.cate_icon_game, R.string.cate_label_game),
        Icon("movie", R.drawable.cate_icon_movie, R.string.cate_label_movie),
        Icon("music", R.drawable.cate_icon_music, R.string.cate_label_music),
        Icon("art", R.drawable.cate_icon_art, R.string.cate_label_art),
        Icon("collectible", R.drawable.cate_icon_collectible, R.string.cate_label_collectible),
        Icon("photography", R.drawable.cate_icon_photography, R.string.cate_label_photography),
        Icon("sports", R.drawable.cate_icon_sports, R.string.cate_label_sports),
        Icon("camping", R.drawable.cate_icon_camping, R.string.cate_label_camping),
        Icon("subscription", R.drawable.cate_icon_subscription, R.string.cate_label_subscription),
        Icon("medical", R.drawable.cate_icon_medical, R.string.cate_label_medical),
        Icon("dental", R.drawable.cate_icon_dental, R.string.cate_label_dental),
        Icon("medicine", R.drawable.cate_icon_medicine, R.string.cate_label_medicine),
        Icon("checkup", R.drawable.cate_icon_checkup, R.string.cate_label_checkup),
        Icon("insurance", R.drawable.cate_icon_insurance, R.string.cate_label_insurance),
        Icon("study", R.drawable.cate_icon_study, R.string.cate_label_study),
        Icon("reading", R.drawable.cate_icon_reading, R.string.cate_label_reading),
        Icon("tutoring", R.drawable.cate_icon_tutoring, R.string.cate_label_tutoring),
        Icon("stationery", R.drawable.cate_icon_stationery, R.string.cate_label_stationery),
        Icon("office", R.drawable.cate_icon_office, R.string.cate_label_office),
        Icon("gift", R.drawable.cate_icon_gift, R.string.cate_label_gift),
        Icon("redpacket", R.drawable.cate_icon_redpacket, R.string.cate_label_redpacket),
        Icon("wedding", R.drawable.cate_icon_wedding, R.string.cate_label_wedding),
        Icon("charity", R.drawable.cate_icon_charity, R.string.cate_label_charity),
        Icon("social", R.drawable.cate_icon_social, R.string.cate_label_social),
        Icon("pet", R.drawable.cate_icon_pet, R.string.cate_label_pet),
        Icon("baby", R.drawable.cate_icon_baby, R.string.cate_label_baby),
        Icon("child_edu", R.drawable.cate_icon_child_edu, R.string.cate_label_child_edu),
        Icon("family", R.drawable.cate_icon_family, R.string.cate_label_family),
        Icon("elder", R.drawable.cate_icon_elder, R.string.cate_label_elder),
        Icon("tax", R.drawable.cate_icon_tax, R.string.cate_label_tax),
        Icon("fee", R.drawable.cate_icon_fee, R.string.cate_label_fee),
        Icon("salary", R.drawable.cate_icon_salary, R.string.cate_label_salary),
        Icon("bonus", R.drawable.cate_icon_bonus, R.string.cate_label_bonus),
        Icon("invest", R.drawable.cate_icon_invest, R.string.cate_label_invest),
        Icon("gold", R.drawable.cate_icon_gold, R.string.cate_label_gold),
        Icon("forex", R.drawable.cate_icon_forex, R.string.cate_label_forex),
        Icon("crypto", R.drawable.cate_icon_crypto, R.string.cate_label_crypto),
        Icon("sidejob", R.drawable.cate_icon_sidejob, R.string.cate_label_sidejob),
        Icon("secondhand", R.drawable.cate_icon_secondhand, R.string.cate_label_secondhand),
        Icon("scholarship", R.drawable.cate_icon_scholarship, R.string.cate_label_scholarship),
        Icon("rent_income", R.drawable.cate_icon_rent_income, R.string.cate_label_rent_income),
        Icon("claim", R.drawable.cate_icon_claim, R.string.cate_label_claim),
        Icon("tax_refund", R.drawable.cate_icon_tax_refund, R.string.cate_label_tax_refund),
        Icon("refund", R.drawable.cate_icon_refund, R.string.cate_label_refund),
        Icon("reimburse", R.drawable.cate_icon_reimburse, R.string.cate_label_reimburse),
        Icon("debt", R.drawable.cate_icon_debt, R.string.cate_label_debt),
        Icon("transfer", R.drawable.cate_icon_transfer, R.string.cate_label_transfer),
        Icon("other", R.drawable.cate_icon_other, R.string.cate_label_other),
    )

    private val byValue = icons.associateBy { it.value }
    private val names = buildMap {
        // other 只用于兜底，不作为映射来源或冲突裁决的具体命中。
        for (icon in icons) if (icon.drawable != R.drawable.cate_icon_other) {
            for (term in icon.terms) put(term, icon.drawable)
        }
    }
    // 同长度下具体用途优先于大类，如“通勤滴滴”选打车。“手机费”则优先于“手机”。
    private val general = setOf(R.drawable.cate_icon_transport, R.drawable.cate_icon_shopping,
        R.drawable.cate_icon_dining, R.drawable.cate_icon_entertainment)
    private val keywords = names.entries.sortedBy { it.value in general }.sortedByDescending { it.key.length }

    private val wordBreak = Regex("[^a-z]+")

    private fun keyword(text: String): Int? {
        // 短英文词仅匹配独立单词，避免 category 被 cat 误分为宠物。
        val words = text.split(wordBreak)
        return keywords.firstOrNull { (term, _) ->
            if (term.length <= 3 && term.first() in 'a'..'z') term in words else term in text
        }?.value
    }

    fun builtin(value: String?): Icon? = byValue[value?.trim()]

    /** 映射源按 API 次序传入。相同图标只算一次，冲突先看目标自身，再取首个有效来源。 */
    @DrawableRes
    fun resolveWithMappings(categoryName: String, mappedSources: Iterable<String>, billType: BillType? = null): Int {
        val target = categoryName.trim()
        if (target.isEmpty()) return resolveByName(target, billType)
        var first: Int? = null
        for (raw in mappedSources) {
            val source = raw.trim()
            if (source.isEmpty() || source == target) continue
            val icon = concrete(source) ?: continue
            if (first == null) first = icon
            else if (first != icon) return concrete(target) ?: first
        }
        return first ?: resolveByName(target, billType)
    }

    @DrawableRes
    private fun concrete(name: String): Int? {
        val full = name.trim().lowercase()
        if (full.isEmpty()) return null
        names[full]?.let { return it }
        val (parent, child) = path(full)
        names[child]?.let { return it }
        names[parent]?.let { return it }
        if (child.isNotEmpty()) keyword(child)?.let { return it }
        return keyword(full)
    }

    @DrawableRes
    fun resolveByName(name: String, billType: BillType? = null): Int =
        concrete(name) ?: when (billType) {
            BillType.Transfer -> R.drawable.cate_icon_transfer
            BillType.IncomeRefund -> R.drawable.cate_icon_refund
            BillType.IncomeReimbursement, BillType.ExpendReimbursement -> R.drawable.cate_icon_reimburse
            BillType.IncomeLending, BillType.IncomeRepayment,
            BillType.ExpendLending, BillType.ExpendRepayment -> R.drawable.cate_icon_debt
            else -> R.drawable.cate_icon_other
        }

    internal fun path(name: String): Pair<String, String> {
        val separator = if (" - " in name) " - " else "-"
        return name.substringBefore(separator).trim() to name.substringAfter(separator, "").trim()
    }
}
