package net.ankio.auto.ui.screen.home.home.cards.recent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.models.OrderGroup
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.BillInfoModel

object RecentBillsTags {
    const val CARD = "home_recent"
    const val HIDDEN = "home_recent_hidden"
    const val EMPTY = "home_recent_empty"
    fun row(id: Long) = "home_recent:$id"
}

/** 按时间倒序取最近 n 条自动记录 */
fun recentBills(groups: List<OrderGroup>, n: Int = 5): List<BillInfoModel> =
    groups.flatMap { it.bills }.sortedByDescending { it.time }.take(n)

/** 设计稿首页「最近自动记录」：一张卡片内的紧凑账单行；null 表示加载中 */
@Composable
fun RecentBillsCard(
    bills: List<BillInfoModel>?,
    prefs: BillRowPrefs? = null,
    hidden: Boolean = false,
    onReveal: () -> Unit = {},
    onOpen: (BillInfoModel) -> Unit,
) {
    val d = AnkioTheme.design
    DesignCard(Modifier.fillMaxWidth().testTag(RecentBillsTags.CARD), onClick = if (hidden) onReveal else null) {
        when {
            hidden -> Row(
                Modifier.fillMaxWidth().testTag(RecentBillsTags.HIDDEN).padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ThemeIcon(R.drawable.ic_visibility_off, null, Modifier.size(18.dp), d.colors.accent)
                ThemeText(stringResource(R.string.tonal_home_reveal), d.type.body, d.colors.accent)
            }
            bills == null -> {}
            bills.isEmpty() -> ThemeText(
                stringResource(R.string.home_recent_empty), d.type.rowSub, d.colors.muted,
                Modifier.padding(16.dp).testTag(RecentBillsTags.EMPTY),
            )
            else -> { val p = prefs ?: BillRowPrefs(); bills.forEachIndexed { i, b ->
                if (i > 0) RowDivider()
                androidx.compose.foundation.layout.Box(Modifier.testTag(RecentBillsTags.row(b.id))) {
                    BillRow(b, onClick = { onOpen(b) }, onLongClick = {}, onMore = null, prefs = p, container = false)
                }
            } }
        }
    }
}
