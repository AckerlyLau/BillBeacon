/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.screen.assetedit

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.ui.screen.common.PageEvents
import net.ankio.auto.ui.screen.common.AssetIconResolver
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import org.ezbook.server.ai.tools.AssetIconTool
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.Currency
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.tools.runCatchingExceptCancel

interface AssetEditRepository {
    suspend fun get(id: Long): AssetsModel?
    suspend fun save(model: AssetsModel): Long
    suspend fun suggestIcons(name: String, type: AssetsType): List<AssetIconCatalog.Entry>

    object Default : AssetEditRepository {
        override suspend fun get(id: Long) = AssetsAPI.getById(id)
        override suspend fun save(model: AssetsModel) = AssetsAPI.saveChecked(model)
        override suspend fun suggestIcons(name: String, type: AssetsType) = AssetIconTool.suggest(name, type)
    }
}

sealed interface AssetEditEvent {
    data class Toast(val res: Int, val error: Boolean) : AssetEditEvent
    data object Close : AssetEditEvent
}

/** 债务功能关闭时只提供普通/信用 */
fun assetTypes(debt: Boolean) =
    if (debt) AssetsType.entries.toList() else listOf(AssetsType.NORMAL, AssetsType.CREDIT)

class AssetEditViewModel(
    private val assetId: Long,
    private val repo: AssetEditRepository,
    val types: List<AssetsType>,
    onEvent: ((AssetEditEvent) -> Unit)? = null,
) : ViewModel() {
    internal val events = PageEvents(onEvent)
    val isEditing = assetId > 0
    private var initial: AssetsModel? = null
    private var suggestedName: String? = null
    private var request: Job? = null

    var name by mutableStateOf(""); private set
    var type by mutableStateOf(AssetsType.NORMAL); private set
    var currency by mutableStateOf(Currency.CNY); private set
    var query by mutableStateOf(""); private set
    var icon by mutableStateOf(""); private set
    var loaded by mutableStateOf(!isEditing); private set
    var saving by mutableStateOf(false); private set
    var recommending by mutableStateOf(false); private set
    var suggestions by mutableStateOf<List<AssetIconResolver.Icon>>(emptyList()); private set
    var issue by mutableStateOf<AiNotice?>(null); private set
    val visibleIcons get() = AssetIconResolver.icons.filter { it.matches(query) }

    init {
        if (isEditing) viewModelScope.launch {
            val result = runCatchingExceptCancel { repo.get(assetId) }
            val model = result.getOrNull()
            if (model == null) {
                showError(if (result.isFailure) R.string.asset_load_failed else R.string.asset_not_found)
                events.send(AssetEditEvent.Close)
                return@launch
            }
            initial = model
            name = model.name
            type = model.type
            currency = model.currency
            icon = model.icon
            loaded = true
        }
    }

    fun updateName(v: String) {
        if (v == name) return
        invalidatePicks()
        suggestedName = null
        name = v
    }

    fun updateType(t: AssetsType) {
        if (t == type) return
        invalidatePicks()
        type = t
    }

    fun updateQuery(v: String) { query = v }
    fun updateCurrency(c: Currency) { currency = c }

    /** 新建时只补全空名或上次自动建议的名字。用户输入优先，自动匹配保存为空串。 */
    fun selectIcon(choice: AssetIconResolver.Icon?, label: String = "") {
        if (saving || !loaded) return
        cancelRequest()
        issue = null
        if (!isEditing && choice != null && (name.isBlank() || name == suggestedName)) {
            name = label
            suggestedName = label
        }
        icon = choice?.value.orEmpty()
    }

    fun cancelRequest() {
        request?.cancel()
        request = null
        recommending = false
    }

    private fun invalidatePicks() {
        cancelRequest()
        suggestions = emptyList()
        issue = null
    }

    fun recommend() {
        if (!loaded || recommending || saving) return
        val title = name.trim()
        if (title.isEmpty()) return showError(R.string.asset_name_empty)
        invalidatePicks()
        recommending = true
        request = viewModelScope.launch {
            val result = runCatchingExceptCancel { repo.suggestIcons(title, type) }
            ensureActive()
            recommending = false
            result.onFailure { issue = AiNotice.from(it) }.onSuccess { picks ->
                suggestions = picks.mapNotNull { AssetIconResolver.builtin(it.value) }
                val first = suggestions.firstOrNull()
                if (first == null) issue = AiNotice(R.string.category_icon_no_match)
                else icon = first.value
            }
        }
    }

    private fun showError(message: Int) = events.send(AssetEditEvent.Toast(message, true))

    fun save() {
        if (!loaded || saving) return
        val title = name.trim()
        if (title.isEmpty()) return showError(R.string.asset_name_empty)
        cancelRequest()
        val draft = AssetsModel().also {
            it.id = assetId
            it.name = title
            it.icon = icon
            it.type = type
            it.currency = currency
            it.extras = initial?.extras.orEmpty()
            it.sort = initial?.sort ?: 0
        }
        saving = true
        viewModelScope.launch {
            val result = runCatchingExceptCancel { repo.save(draft) }
            if (result.getOrDefault(0L) > 0L) {
                events.send(AssetEditEvent.Toast(R.string.save_asset_success, false))
                events.send(AssetEditEvent.Close)
            } else {
                saving = false
                showError(if (result.exceptionOrNull() is AssetsAPI.DuplicateName) R.string.asset_duplicate_name else R.string.save_failed)
            }
        }
    }
}
