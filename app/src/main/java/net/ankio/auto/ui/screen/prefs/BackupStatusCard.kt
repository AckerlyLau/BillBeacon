package net.ankio.auto.ui.screen.prefs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.StatusDot
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BackupStatusTags {
    const val CARD = "backup_status"
    const val LOCAL = "backup_status_local"
    const val NOW = "backup_status_now"
}

/** 备份状态和手动备份入口。每个按钮只对应一个目标。 */
@Composable
fun BackupStatusCard(lastBackup: Long, webdav: Boolean, onLocal: () -> Unit, onWebdav: () -> Unit) {
    val d = AnkioTheme.design
    Column(Modifier.padding(horizontal = d.dimens.pageMargin, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DesignCard(Modifier.fillMaxWidth().testTag(BackupStatusTags.CARD)) {
            Row(Modifier.padding(d.dimens.cardPadding), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(if (lastBackup > 0) d.colors.success else d.colors.warning)
                Spacer(Modifier.width(10.dp))
                Column {
                    val title = if (lastBackup > 0) stringResource(R.string.backup_status_last,
                        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(lastBackup)))
                    else stringResource(R.string.backup_status_never)
                    ThemeText(title, d.type.rowTitle, d.colors.text)
                    val target = if (webdav) R.string.pref_backup_webdav_target else R.string.pref_backup_local_target
                    ThemeText(stringResource(target), d.type.rowSub, d.colors.muted)
                }
            }
        }
        val local = stringResource(R.string.pref_backup_local)
        if (webdav) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeSecondaryButton(onClick = onLocal, modifier = Modifier.weight(1f).testTag(BackupStatusTags.LOCAL)) {
                    ThemeText(local, d.type.body, d.colors.text)
                }
                ThemePrimaryButton(onClick = onWebdav, modifier = Modifier.weight(1.25f).testTag(BackupStatusTags.NOW)) {
                    ThemeText(stringResource(R.string.pref_backup_webdav), d.type.body, AnkioTheme.colorScheme.onPrimary)
                }
            }
        } else {
            ThemePrimaryButton(onClick = onLocal, text = local, modifier = Modifier.fillMaxWidth().testTag(BackupStatusTags.LOCAL))
        }
    }
}
