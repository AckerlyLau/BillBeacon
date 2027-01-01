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

import net.ankio.auto.BuildConfig
import net.ankio.auto.service.CurrencySyncWorker
import net.ankio.auto.utils.PrefStoreBackend.key
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting

/** 记账、识别、账单管理、资产与多币种偏好契约。 */
interface RecordingPrefDomain {
    var bookApp: String
    var manualSync: Boolean
    var allowBackgroundUriLaunch: Boolean
    var delayedSyncThreshold: Int
    var autoRecordBill: Boolean
    var landscapeDnd: Boolean
    var autoGroup: Boolean
    var autoGroupTimeThreshold: Int
    var autoTransferRecognition: Boolean
    var autoTransferTimeThreshold: Int
    var aiBillRecognition: Boolean
    var aiVisionRecognition: Boolean
    var showRuleName: Boolean
    var featureFee: Boolean
    var featureTag: Boolean
    var noteFormat: String
    var billFlagNotCount: Boolean
    var billFlagNotBudget: Boolean
    var rememberCategory: Boolean
    var aiCategoryRecognition: Boolean
    var featureAssetManage: Boolean
    var featureMultiCurrency: Boolean
    var baseCurrency: String
    var selectedCurrencies: String
    fun getSelectedCurrencySet(): Set<String>
    var featureReimbursement: Boolean
    var featureDebt: Boolean
    var autoAssetMapping: Boolean
    var aiAssetMapping: Boolean
    var featureMultiBook: Boolean
    var defaultBook: String
}

internal object RecordingPrefStore : RecordingPrefDomain {
    private val bookAppKey = key(Setting.BOOK_APP_ID, DefaultData.BOOK_APP)
    override var bookApp: String
        get() = normalizeBookApp(bookAppKey.get())
        set(value) = bookAppKey.set(normalizeBookApp(value))

    // 历史备份中的本地账本使用旧 applicationId，第三方账本包名原样保留。
    private fun normalizeBookApp(pkg: String) =
        if (pkg == PrefManager.LEGACY_PACKAGE_NAME) BuildConfig.APPLICATION_ID else pkg

    override var manualSync: Boolean by key(Setting.MANUAL_SYNC, DefaultData.MANUAL_SYNC)
    override var allowBackgroundUriLaunch: Boolean by key(Setting.ALLOW_BACKGROUND_URI_LAUNCH, false)
    override var delayedSyncThreshold: Int by key(Setting.DELAYED_SYNC_THRESHOLD, DefaultData.DELAYED_SYNC_THRESHOLD)

    override var autoRecordBill: Boolean by key(Setting.AUTO_RECORD_BILL, DefaultData.AUTO_RECORD_BILL)
    override var landscapeDnd: Boolean by key(Setting.LANDSCAPE_DND, DefaultData.LANDSCAPE_DND)

    override var autoGroup: Boolean by key(Setting.AUTO_GROUP, DefaultData.AUTO_GROUP)
    override var autoGroupTimeThreshold: Int by key(Setting.AUTO_GROUP_TIME_THRESHOLD, DefaultData.AUTO_GROUP_TIME_THRESHOLD)
    override var autoTransferRecognition: Boolean by key(Setting.AUTO_TRANSFER_RECOGNITION, DefaultData.AUTO_TRANSFER_RECOGNITION)
    override var autoTransferTimeThreshold: Int by key(Setting.AUTO_TRANSFER_TIME_THRESHOLD, DefaultData.AUTO_TRANSFER_TIME_THRESHOLD)
    override var aiBillRecognition: Boolean by key(Setting.AI_BILL_RECOGNITION, DefaultData.AI_BILL_RECOGNITION)
    override var aiVisionRecognition: Boolean by key(Setting.AI_VISION_RECOGNITION, DefaultData.AI_VISION_RECOGNITION)

    override var showRuleName: Boolean by key(Setting.SHOW_RULE_NAME, DefaultData.SHOW_RULE_NAME)
    override var featureFee: Boolean by key(Setting.SETTING_FEE, DefaultData.SETTING_FEE)
    override var featureTag: Boolean by key(Setting.SETTING_TAG, DefaultData.SETTING_TAG)
    override var noteFormat: String by key(Setting.NOTE_FORMAT, DefaultData.NOTE_FORMAT)

    override var billFlagNotCount: Boolean by key(Setting.BILL_FLAG_NOT_COUNT, DefaultData.BILL_FLAG_NOT_COUNT)
    override var billFlagNotBudget: Boolean by key(Setting.BILL_FLAG_NOT_BUDGET, DefaultData.BILL_FLAG_NOT_BUDGET)

    override var rememberCategory: Boolean by key(Setting.AUTO_CREATE_CATEGORY, DefaultData.AUTO_CREATE_CATEGORY)
    override var aiCategoryRecognition: Boolean by key(Setting.AI_CATEGORY_RECOGNITION, DefaultData.AI_CATEGORY_RECOGNITION)

    override var featureAssetManage: Boolean by key(Setting.SETTING_ASSET_MANAGER, DefaultData.SETTING_ASSET_MANAGER)

    private val featureMultiCurrencyKey = key(Setting.SETTING_CURRENCY_MANAGER, DefaultData.SETTING_CURRENCY_MANAGER)
    override var featureMultiCurrency: Boolean
        get() = featureMultiCurrencyKey.get()
        set(value) {
            featureMultiCurrencyKey.set(value)
            CurrencySyncWorker.configure()
        }

    override var baseCurrency: String by key(Setting.SETTING_BASE_CURRENCY, DefaultData.SETTING_BASE_CURRENCY)
    override var selectedCurrencies: String by key(Setting.SETTING_SELECTED_CURRENCIES, DefaultData.SETTING_SELECTED_CURRENCIES)
    override fun getSelectedCurrencySet(): Set<String> =
        selectedCurrencies.split(",").filter { it.isNotBlank() }.toSet()

    override var featureReimbursement: Boolean by key(Setting.SETTING_REIMBURSEMENT, DefaultData.SETTING_REIMBURSEMENT)
    override var featureDebt: Boolean by key(Setting.SETTING_DEBT, DefaultData.SETTING_DEBT)
    override var autoAssetMapping: Boolean by key(Setting.AUTO_ASSET_MAPPING, DefaultData.AUTO_ASSET_MAPPING)
    override var aiAssetMapping: Boolean by key(Setting.AI_ASSET_MAPPING, DefaultData.AI_ASSET_MAPPING)
    override var featureMultiBook: Boolean by key(Setting.SETTING_BOOK_MANAGER, DefaultData.SETTING_BOOK_MANAGER)
    override var defaultBook: String by key(Setting.DEFAULT_BOOK_NAME, DefaultData.DEFAULT_BOOK_NAME)
}
