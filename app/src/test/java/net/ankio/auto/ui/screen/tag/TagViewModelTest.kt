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

package net.ankio.auto.ui.screen.tag

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import org.ezbook.server.db.model.TagModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

fun tag(id: Long, name: String, group: String = "") = TagModel().apply { this.id = id; this.name = name; this.group = group }

class FakeTagRepository(vararg t: TagModel) : TagRepository {
    val data = t.toMutableList()
    var defaults = listOf<TagModel>()
    var insertError: String? = null
    override suspend fun all() = data.toList()
    override suspend fun remove(id: Long) { data.removeAll { it.id == id } }
    override suspend fun defaults() = defaults
    override suspend fun batchInsert(tags: List<TagModel>): String? { if (insertError == null) data += tags; return insertError }
}

class TagViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun groupsWithOther() {
        val vm = TagViewModel(FakeTagRepository(tag(1, "a", "g1"), tag(2, "b"), tag(3, "c", "g1")))
        assertEquals(listOf("g1", "其他"), vm.groups.map { it.first })
        assertEquals(listOf("a", "c"), vm.groups[0].second.map { it.name })
    }

    @Test fun deleteNotifies() {
        val msgs = mutableListOf<TagMessage>()
        val vm = TagViewModel(FakeTagRepository(tag(1, "a")), msgs::add)
        vm.requestDelete(vm.groups[0].second[0]); vm.confirmDelete()
        assertEquals(emptyList<Any>(), vm.groups)
        assertEquals(TagMessage.Res(R.string.tag_deleted_successfully), msgs.single())
    }

    @Test fun restoreOutcomes() {
        val repo = FakeTagRepository()
        val msgs = mutableListOf<TagMessage>()
        val vm = TagViewModel(repo, msgs::add)
        vm.restoreDefaults()
        assertEquals(TagMessage.Res(R.string.restore_default_tags_failed), msgs.last())
        repo.defaults = listOf(tag(9, "x")); repo.insertError = "dup"
        vm.restoreDefaults()
        assertEquals(TagMessage.Text("dup"), msgs.last())
        repo.insertError = null
        vm.requestRestore(); vm.restoreDefaults()
        assertEquals(false, vm.confirmRestore)
        assertEquals(TagMessage.Res(R.string.restore_default_tags_success), msgs.last())
        assertEquals(1, vm.groups.size)
    }

    @Test fun staleOrFailedRefreshKeepsNewerGroupsAndWritesNeverOverlap() {
        val old = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        val changes = mutableListOf<Long>()
        var calls = 0
        val repo = object : TagRepository by FakeTagRepository() {
            override suspend fun all() = when (++calls) {
                1 -> withContext(NonCancellable) { old.await(); listOf(tag(1, "old")) }
                2 -> listOf(tag(2, "new"))
                else -> error("offline")
            }
            override suspend fun remove(id: Long) {
                changes += id
                writing.await()
            }
        }
        val vm = TagViewModel(repo)
        vm.refresh()
        old.complete(Unit)
        vm.refresh()
        assertEquals("new", vm.groups.single().second.single().name)
        for (id in 1L..2L) {
            vm.requestDelete(tag(id, "row"))
            vm.confirmDelete()
        }
        assertEquals(listOf(1L), changes)
        writing.complete(Unit)
        assertEquals(listOf(1L, 2L), changes)
    }
}
