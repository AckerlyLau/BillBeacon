/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.utils

import android.content.Context
import net.ankio.auto.R
import org.ezbook.server.analysis.BillService
import org.ezbook.server.models.ResultModel

/** Only these two local rule outcomes carry a rule name in msg. */
internal fun ResultModel<*>.ruleDiscardMessage(context: Context): String? = when (code) {
    BillService.CODE_RULE_IGNORED -> if (msg.isBlank()) context.getString(R.string.rule_test_ignored)
        else context.getString(R.string.rule_test_ignored_named, msg)
    BillService.CODE_RULE_DISABLED -> if (msg.isBlank()) context.getString(R.string.rule_test_disabled)
        else context.getString(R.string.rule_test_disabled_named, msg)
    else -> null
}
