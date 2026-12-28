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
package net.ankio.auto.ui.screen.categoryselect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.CategoryUrlIcon
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.Segmented
import net.ankio.auto.ui.screen.common.Chevron
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeLinearProgressIndicator
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.CategoryModel

object CategorySelectorTags {
    const val TITLE = "catsel_title"
    const val SEARCH = "catsel_search"
    const val CLEAR = "catsel_clear"
    const val DIRECT = "catsel_direct"
    const val PARENTS = "catsel_parents"
    const val CHILDREN = "catsel_children"
    const val RESULTS = "catsel_results"
    fun type(name: String) = "catsel_type:$name"
    fun parent(id: Long) = "catsel_p:$id"
    fun child(id: Long) = "catsel_c:$id"
    fun result(id: Long) = "catsel_result:$id"
}

val CategoryTypes = listOf(BillType.Expend, BillType.Income)

fun changedType(initial: BillType, current: BillType): BillType? = current.takeIf { it != initial && it in CategoryTypes }

internal data class CategoryChoice(val parent: CategoryModel, val child: CategoryModel? = null) {
    val item get() = child ?: parent
    val path = if (child == null) parent.name.orEmpty() else "${parent.name} - ${child.name}"
}

class CategorySelectorState(
    private val currentCategory: String? = null,
    private val load: suspend () -> List<CategoryModel>,
) {
    var loading by mutableStateOf(true)
        private set
    var query by mutableStateOf("")
    private var groups = emptyMap<String, List<CategoryModel>>()
    val parents get() = groups["-1"].orEmpty()
    var parent by mutableStateOf<CategoryModel?>(null)
        private set
    val children get() = parent?.let { groups[it.remoteId] }.orEmpty()
    internal var selected: CategoryChoice? = null
        private set
    internal var choices = emptyList<CategoryChoice>()
        private set

    suspend fun refresh() {
        loading = true
        groups = load().filterNot { it.isPanel() || it.isAddBtn() || it.name.isNullOrBlank() }
            .groupBy { it.remoteParentId }
        choices = buildList {
            for (root in parents) {
                add(CategoryChoice(root))
                for (child in groups[root.remoteId].orEmpty()) add(CategoryChoice(root, child))
            }
        }
        val current = currentCategory?.trim()
        selected = choices.firstOrNull { it.path == current }
            ?: choices.singleOrNull { it.child != null && "${it.parent.name}-${it.child.name}" == current }
            ?: choices.singleOrNull { it.child != null && it.child.name == current }
        parent = selected?.parent ?: parents.firstOrNull()
        loading = false
    }

    fun selectParent(value: CategoryModel) {
        parent = value
    }
}

@Composable
fun CategorySelector(
    state: CategorySelectorState,
    title: String? = null,
    type: BillType? = null,
    onTypeChange: ((BillType) -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    onConfirm: (CategoryModel?, CategoryModel?) -> Unit,
) {
    val d = AnkioTheme.design
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val switchType = type != null && onTypeChange != null && type in CategoryTypes
        if (title != null || switchType || onDismiss != null) BoxWithConstraints(Modifier.fillMaxWidth()) {
            @Composable fun tabs(modifier: Modifier) {
                if (type == null || onTypeChange == null) return
                Segmented(CategoryTypes, type, onTypeChange,
                    label = { stringResource(if (it == BillType.Income) R.string.float_income else R.string.float_expend) },
                    tag = { CategorySelectorTags.type(it.name) }, modifier = modifier)
            }
            // 短标题与方向切换同排。窄屏、长标题或放大文字时改成上下两行。
            val inline = switchType && title != null && title.length <= 5 &&
                maxWidth >= with(LocalDensity.current) { 286.sp.toDp() }
            Column {
                if (title != null || onDismiss != null) Row(
                    Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                ) {
                    ThemeText(title.orEmpty(), d.type.subPageTitle, d.colors.text,
                        Modifier.weight(1f).testTag(CategorySelectorTags.TITLE))
                    if (inline) tabs(Modifier.width(146.dp))
                    if (onDismiss != null) ThemeIconButton(onDismiss, Modifier.testTag("catsel_close")) {
                        ThemeIcon(Icons.Filled.Close, stringResource(R.string.close), Modifier.size(21.dp), d.colors.muted)
                    }
                }
                if (switchType && !inline) tabs(Modifier.fillMaxWidth())
            }
        }
        ThemeTextField(
            state.query, { state.query = it }, Modifier.fillMaxWidth().testTag(CategorySelectorTags.SEARCH),
            placeholder = stringResource(R.string.selector_search_category),
            leadingIcon = { ThemeIcon(Icons.Filled.Search, null, tint = d.colors.muted) },
            trailingIcon = if (state.query.isEmpty()) null else ({
                ThemeIconButton({ state.query = "" }, modifier = Modifier.testTag(CategorySelectorTags.CLEAR)) {
                    ThemeIcon(Icons.Filled.Close, stringResource(R.string.selector_clear_search), tint = d.colors.muted)
                }
            }),
        )
        Box(Modifier.fillMaxWidth().weight(1f, fill = false).height(400.dp), contentAlignment = Alignment.Center) {
            val query = state.query.trim()
            when {
                state.loading -> ThemeLinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                state.parents.isEmpty() -> EmptyHint(compact = true)
                query.isNotEmpty() -> key(state, query) {
                    val matches = remember { state.choices.filter { it.path.contains(query, ignoreCase = true) } }
                    if (matches.isEmpty()) EmptyHint(title = stringResource(R.string.selector_no_matches), compact = true)
                    else LazyColumn(Modifier.fillMaxSize().testTag(CategorySelectorTags.RESULTS)) {
                        items(matches, key = { it.item.id }) { choice ->
                            CategoryOption(choice, choice.path, CategorySelectorTags.result(choice.item.id),
                                choice == state.selected) { onConfirm(choice.parent, choice.child) }
                        }
                    }
                }
                else -> key(state) { CategoryColumns(state, onConfirm) }
            }
        }
    }
}

@Composable
private fun CategoryColumns(state: CategorySelectorState, onConfirm: (CategoryModel, CategoryModel?) -> Unit) {
    val parent = state.parent ?: return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val stacked = maxWidth * .34f < with(LocalDensity.current) { 40.dp + 48.sp.toDp() }
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val first = state.parents.indexOf(parent).coerceAtLeast(0)
            LazyColumn(
                Modifier.fillMaxWidth(.34f).fillMaxHeight().clip(RoundedCornerShape(18.dp))
                    .background(AnkioTheme.design.colors.tonalLow).padding(4.dp).testTag(CategorySelectorTags.PARENTS),
                state = rememberLazyListState(first),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(state.parents, key = { it.id }) { root ->
                    CategoryOption(CategoryChoice(root), root.name.orEmpty(), CategorySelectorTags.parent(root.id),
                        root == parent, rail = true, stacked = stacked) {
                        state.selectParent(root)
                        if (state.children.isEmpty()) onConfirm(root, null)
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                val direct = CategoryChoice(parent)
                CategoryOption(direct, stringResource(R.string.selector_use_parent, direct.path),
                    CategorySelectorTags.DIRECT, direct == state.selected) { onConfirm(parent, null) }
                key(parent.id) {
                    // 选中前几项时同时露出列表起点，避免尾部回填留下半行。
                    val firstChild = state.children.indexOfFirst { it == state.selected?.child }.takeIf { it > 1 } ?: 0
                    LazyColumn(
                        Modifier.fillMaxWidth().testTag(CategorySelectorTags.CHILDREN),
                        state = rememberLazyListState(firstChild),
                    ) {
                        items(state.children, key = { it.id }) { child ->
                            val choice = CategoryChoice(parent, child)
                            CategoryOption(choice, child.name.orEmpty(), CategorySelectorTags.child(child.id),
                                choice == state.selected) { onConfirm(parent, child) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryOption(
    choice: CategoryChoice,
    label: String,
    tag: String,
    active: Boolean,
    rail: Boolean = false,
    stacked: Boolean = false,
    onClick: () -> Unit,
) {
    val d = AnkioTheme.design
    val shape = RoundedCornerShape(14.dp)
    val modifier = Modifier.fillMaxWidth().heightIn(min = if (rail) 52.dp else 50.dp).clip(shape)
        .background(if (active) d.colors.accentSoft else Color.Transparent)
        .testTag(tag).semantics { selected = active }.clickable(onClick = onClick)
    val style = if (rail) d.type.rowSub else d.type.body.copy(lineBreak = LineBreak.Heading)
    val textStyle = if (active) style.copy(fontWeight = FontWeight.SemiBold) else style
    val textColor = if (active) d.colors.accent else d.colors.text
    if (stacked) {
        Column(modifier.padding(horizontal = 2.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            CategoryUrlIcon(choice.item.icon, Modifier.size(22.dp), choice.path, choice.item.type)
            ThemeText(label, textStyle.copy(textAlign = TextAlign.Center), textColor, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        return
    }
    Row(
        modifier.padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val direct = tag == CategorySelectorTags.DIRECT
        if (!direct) CategoryUrlIcon(choice.item.icon, Modifier.size(if (rail) 22.dp else 26.dp), choice.path, choice.item.type)
        ThemeText(label, textStyle, textColor, Modifier.weight(1f),
            maxLines = if (rail) 3 else 4, overflow = TextOverflow.Ellipsis)
        if (active && !rail) ThemeIcon(Icons.Filled.Check, null, Modifier.size(18.dp), d.colors.accent)
        else if (direct) Chevron()
    }
}
