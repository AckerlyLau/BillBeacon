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

package net.ankio.auto.utils

import net.ankio.auto.utils.PrefStoreBackend.key
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting

/** 通知、OCR 触发、悬浮窗与记账面板交互偏好契约。 */
interface InteractionPrefDomain {
    var toastStyle: String
    var toastPosition: String
    var showSuccessPopup: Boolean
    var billResultNotification: Boolean
    var billResultClickAction: String
    var billAttentionNotification: Boolean
    var billLiveUpdate: Boolean
    var showDuplicatedPopup: Boolean
    var ocrBackTapTrigger: Boolean
    var ocrAccessibilityAutoTrigger: Boolean
    var ocrShowAnimation: Boolean
    var ocrAccessibilityKeepAlive: Boolean
    var uiRoundStyle: Boolean
    var isExpenseRed: Boolean
    var isIncomeUp: Boolean
    var floatGravityPosition: String
    var floatTimeoutOff: Int
    var floatTimeoutAction: String
    var floatClick: String
    var floatLongClick: String
    var confirmDeleteBill: Boolean
}

internal object InteractionPrefStore : InteractionPrefDomain {
    private fun validToastStyle(value: String) =
        if (value == "overlay") value else DefaultData.TOAST_STYLE

    private val toastStyleKey = key(Setting.TOAST_STYLE, DefaultData.TOAST_STYLE)
    override var toastStyle: String
        get() = validToastStyle(toastStyleKey.get())
        set(value) = toastStyleKey.set(validToastStyle(value))

    override var toastPosition: String by key(Setting.TOAST_POSITION, DefaultData.TOAST_POSITION)
    override var showSuccessPopup: Boolean by key(Setting.SHOW_SUCCESS_POPUP, DefaultData.SHOW_SUCCESS_POPUP)
    override var billResultNotification: Boolean by key(Setting.BILL_RESULT_NOTIFICATION, DefaultData.BILL_RESULT_NOTIFICATION)

    private val billResultClickActionKey = key(Setting.BILL_RESULT_CLICK_ACTION, BillResultClickAction.BOOK_APP)
    override var billResultClickAction: String
        get() = BillResultClickAction.normalize(billResultClickActionKey.get())
        set(value) = billResultClickActionKey.set(BillResultClickAction.normalize(value))

    override var billAttentionNotification: Boolean by key(Setting.BILL_ATTENTION_NOTIFICATION, DefaultData.BILL_ATTENTION_NOTIFICATION)
    override var billLiveUpdate: Boolean by key(Setting.BILL_LIVE_UPDATE, DefaultData.BILL_LIVE_UPDATE)
    override var showDuplicatedPopup: Boolean by key(Setting.SHOW_DUPLICATED_POPUP, DefaultData.SHOW_DUPLICATED_POPUP)

    override var ocrBackTapTrigger: Boolean by key(Setting.OCR_BACK_TAP_TRIGGER, DefaultData.OCR_BACK_TAP_TRIGGER)
    override var ocrAccessibilityAutoTrigger: Boolean by key(Setting.OCR_ACCESSIBILITY_AUTO_TRIGGER, DefaultData.OCR_ACCESSIBILITY_AUTO_TRIGGER)
    override var ocrShowAnimation: Boolean by key(Setting.OCR_SHOW_ANIMATION, DefaultData.OCR_SHOW_ANIMATION)
    override var ocrAccessibilityKeepAlive: Boolean by key(Setting.OCR_ACCESSIBILITY_KEEP_ALIVE, DefaultData.OCR_ACCESSIBILITY_KEEP_ALIVE)

    override var uiRoundStyle: Boolean by key(Setting.USE_ROUND_STYLE, DefaultData.USE_ROUND_STYLE)
    override var isExpenseRed: Boolean by key(Setting.IS_EXPENSE_RED, DefaultData.IS_EXPENSE_RED)
    override var isIncomeUp: Boolean by key(Setting.IS_INCOME_UP, DefaultData.IS_INCOME_UP)

    override var floatGravityPosition: String by key(Setting.FLOAT_GRAVITY_POSITION, DefaultData.FLOAT_GRAVITY_POSITION)
    override var floatTimeoutOff: Int by key(Setting.FLOAT_TIMEOUT_OFF, DefaultData.FLOAT_TIMEOUT_OFF)
    override var floatTimeoutAction: String by key(Setting.FLOAT_TIMEOUT_ACTION, DefaultData.FLOAT_TIMEOUT_ACTION)
    override var floatClick: String by key(Setting.FLOAT_CLICK, DefaultData.FLOAT_CLICK)
    override var floatLongClick: String by key(Setting.FLOAT_LONG_CLICK, DefaultData.FLOAT_LONG_CLICK)
    override var confirmDeleteBill: Boolean by key(Setting.CONFIRM_DELETE_BILL, DefaultData.CONFIRM_DELETE_BILL)
}
