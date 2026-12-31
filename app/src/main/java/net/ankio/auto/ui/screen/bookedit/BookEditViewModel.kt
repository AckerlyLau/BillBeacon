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

package net.ankio.auto.ui.screen.bookedit

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.ui.screen.common.PageEvents
import net.ankio.auto.ui.screen.common.BookIconResolver
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.tools.BookIconTool
import org.ezbook.server.constant.BookIconCatalog
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.tools.runCatchingExceptCancel

interface BookEditRepository {
    suspend fun add(book: BookNameModel)
    suspend fun update(book: BookNameModel)
    suspend fun suggestIcons(name: String): List<BookIconCatalog.Entry>

    object Default : BookEditRepository {
        override suspend fun add(book: BookNameModel) = BookNameAPI.add(book)
        override suspend fun suggestIcons(name: String) = BookIconTool.suggest(name)
        override suspend fun update(book: BookNameModel) {
            // 数据库提交后即使页面退出，也应完成宿主的默认账本名称同步。
            withContext(NonCancellable) {
                val previous = BookNameAPI.update(book)
                if (previous != book.name && previous == PrefManager.defaultBook) {
                    PrefManager.defaultBook = book.name
                }
            }
        }
    }
}

const val MAX_BOOK_NAME_LENGTH = 20

fun validateBookName(name: String): Int? = when {
    name.isBlank() -> R.string.book_name_required
    name.trim().length > MAX_BOOK_NAME_LENGTH -> R.string.book_name_too_long
    else -> null
}

data class BookEditResult(val success: Boolean, val message: Int)

class BookEditViewModel(
    private val initial: BookNameModel?,
    private val repo: BookEditRepository = BookEditRepository.Default,
    onResult: ((BookEditResult) -> Unit)? = null,
) : ViewModel() {
    internal val events = PageEvents(onResult)
    val isEditing = initial != null
    var name by mutableStateOf(initial?.name.orEmpty()); private set
    var icon by mutableStateOf(initial?.icon.orEmpty()); private set
    var nameError by mutableStateOf<Int?>(null); private set
    var saving by mutableStateOf(false); private set
    var query by mutableStateOf(""); private set
    var recommending by mutableStateOf(false); private set
    var suggestions by mutableStateOf<List<BookIconResolver.Icon>>(emptyList()); private set
    var issue by mutableStateOf<AiNotice?>(null); private set
    private var request: Job? = null

    val visibleIcons get() = BookIconResolver.icons.filter { it.matches(query) }

    fun updateName(v: String) {
        if (name == v) return
        cancelRequest()
        suggestions = emptyList()
        issue = null
        name = v
        if (nameError != null) nameError = validateBookName(v)
    }

    fun updateQuery(v: String) { query = v }

    fun updateIcon(value: String) {
        cancelRequest()
        issue = null
        icon = value
    }

    fun cancelRequest() {
        request?.cancel()
        request = null
        recommending = false
    }

    fun recommend() {
        if (recommending || saving) return
        nameError = validateBookName(name)
        nameError?.let {
            events.send(BookEditResult(false, it))
            return
        }
        val current = name.trim()
        recommending = true
        issue = null
        suggestions = emptyList()
        request = viewModelScope.launch {
            val result = runCatchingExceptCancel { repo.suggestIcons(current) }
            ensureActive()
            recommending = false
            result.onFailure { issue = AiNotice.from(it) }.onSuccess { entries ->
                suggestions = entries.mapNotNull { BookIconResolver.builtin(it.value) }
                val first = suggestions.firstOrNull()
                if (first == null) issue = AiNotice(R.string.category_icon_no_match)
                else icon = first.value
            }
        }
    }

    fun save() {
        if (saving) return
        nameError = validateBookName(name)
        if (nameError != null) return
        cancelRequest()
        saving = true
        val book = BookNameModel().also {
            it.id = initial?.id ?: 0
            it.remoteId = initial?.remoteId.orEmpty()
            it.name = name.trim()
            it.icon = icon
        }
        viewModelScope.launch {
            val result = runCatchingExceptCancel { if (isEditing) repo.update(book) else repo.add(book) }
            saving = false
            val message = when {
                result.isSuccess -> if (isEditing) R.string.book_updated_success else R.string.book_created_success
                result.exceptionOrNull() is BookNameAPI.DuplicateName -> R.string.book_duplicate_name.also { nameError = it }
                isEditing -> R.string.book_update_failed
                else -> R.string.book_create_failed
            }
            events.send(BookEditResult(result.isSuccess, message))
        }
    }
}
