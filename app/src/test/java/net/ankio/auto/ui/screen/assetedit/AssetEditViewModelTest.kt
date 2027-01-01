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

import kotlinx.coroutines.awaitCancellation
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.ui.screen.common.AssetIconResolver
import org.ezbook.server.constant.AssetIconCatalog
import net.ankio.auto.testing.MainDispatcherRule
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.Currency
import org.ezbook.server.db.model.AssetsModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class FakeAssetEditRepository(var existing: AssetsModel? = null) : AssetEditRepository {
    val saved = mutableListOf<AssetsModel>()
    var saveId = 5L
    var duplicate = false
    var suggest: suspend (String, AssetsType) -> List<AssetIconCatalog.Entry> = { _, _ -> emptyList() }
    override suspend fun get(id: Long) = existing
    override suspend fun save(model: AssetsModel): Long {
        if (duplicate) throw AssetsAPI.DuplicateName()
        saved += model
        return saveId
    }
    override suspend fun suggestIcons(name: String, type: AssetsType) = suggest(name, type)
}

class AssetEditViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun typesAndFilter() {
        assertEquals(listOf(AssetsType.NORMAL, AssetsType.CREDIT), assetTypes(false))
        assertEquals(4, assetTypes(true).size)
        val vm = AssetEditViewModel(0, FakeAssetEditRepository(), assetTypes(false))
        assertEquals(26, vm.visibleIcons.size)
        vm.updateQuery(" 银行 ")
        assertEquals("bank_card", vm.visibleIcons.single().key)
        vm.updateQuery("PaYRoLl")
        assertEquals("salary", vm.visibleIcons.single().key)
    }

    @Test fun createFlow() {
        val repo = FakeAssetEditRepository()
        val events = mutableListOf<AssetEditEvent>()
        val vm = AssetEditViewModel(0, repo, assetTypes(true), events::add)
        assertEquals("", vm.name)
        vm.selectIcon(AssetIconResolver.match("微信"), "移动支付")
        assertEquals("移动支付", vm.name)
        vm.selectIcon(AssetIconResolver.match("现金"), "现金")
        assertEquals("现金", vm.name)
        vm.updateName("零钱")
        vm.selectIcon(AssetIconResolver.match("银行卡"), "银行卡")
        assertEquals("零钱", vm.name)
        vm.updateType(AssetsType.CREDIT)
        vm.updateCurrency(Currency.USD)
        vm.save()
        vm.save()
        val m = repo.saved.single()
        assertEquals(listOf("零钱", "builtin:asset_icon_bank_card"), listOf(m.name, m.icon))
        assertEquals(AssetsType.CREDIT, m.type)
        assertEquals(Currency.USD, m.currency)
        assertEquals(listOf(AssetEditEvent.Toast(R.string.save_asset_success, false), AssetEditEvent.Close), events)
    }

    @Test fun pickingARecommendedIconKeepsTheNameUsedForRecommendation() {
        val repo = FakeAssetEditRepository().apply {
            suggest = { name, _ ->
                assertEquals("银行卡", name)
                listOf("bank_card", "salary").map { AssetIconCatalog.byKey(it)!! }
            }
        }
        val vm = AssetEditViewModel(0, repo, assetTypes(false))
        vm.selectIcon(AssetIconResolver.match("银行卡"), "银行卡")
        vm.recommend()
        vm.selectIcon(vm.suggestions.last(), "工资卡")
        vm.save()
        assertEquals("银行卡", repo.saved.single().name)
        assertEquals("builtin:asset_icon_salary", repo.saved.single().icon)
    }

    @Test fun editAndMissing() {
        val repo = FakeAssetEditRepository(AssetsModel().apply {
            id = 2; name = "我的卡"; icon = "content://offline/example"; type = AssetsType.CREDIT
            currency = Currency.HKD; sort = 15; extras = "memo"
        })
        val vm = AssetEditViewModel(2, repo, assetTypes(false))
        assertEquals("content://offline/example", vm.icon)
        vm.selectIcon(AssetIconResolver.match("工资"), "工资卡")
        assertEquals("我的卡", vm.name)
        assertEquals(AssetsType.CREDIT, vm.type)
        assertEquals(Currency.HKD, vm.currency)
        assertEquals("content://offline/example", repo.existing?.icon)
        vm.selectIcon(null)
        vm.save()
        val item = repo.saved.single()
        assertEquals(2L, item.id)
        assertEquals("", item.icon)
        assertEquals(15, item.sort)
        assertEquals("memo", item.extras)
        val events = mutableListOf<AssetEditEvent>()
        AssetEditViewModel(9, FakeAssetEditRepository(null), assetTypes(false), events::add)
        assertEquals(listOf(AssetEditEvent.Toast(R.string.asset_not_found, true), AssetEditEvent.Close), events)
    }

    @Test fun validation() {
        val repo = FakeAssetEditRepository().apply { saveId = 0 }
        val events = mutableListOf<AssetEditEvent>()
        val vm = AssetEditViewModel(0, repo, assetTypes(false), events::add)
        vm.save()
        vm.updateName("备用")
        vm.save()
        assertEquals("", repo.saved.single().icon)
        repo.duplicate = true
        vm.save()
        assertFalse(vm.saving)
        assertEquals(listOf(R.string.asset_name_empty, R.string.save_failed, R.string.asset_duplicate_name),
            events.map { (it as AssetEditEvent.Toast).res })
    }

    @Test fun requestNeedsNamePreservesSelectionOnFailureAndCancelsOnTypeChange() {
        var cancelled = false
        val repo = FakeAssetEditRepository()
        val events = mutableListOf<AssetEditEvent>()
        val vm = AssetEditViewModel(0, repo, assetTypes(true), events::add)
        vm.recommend()
        assertEquals(AssetEditEvent.Toast(R.string.asset_name_empty, true), events.single())
        vm.updateName("单位")
        vm.selectIcon(AssetIconResolver.match("银行卡"), "银行卡")
        vm.recommend()
        assertEquals(R.string.category_icon_no_match, vm.issue?.message)
        repo.suggest = { _, _ -> error("offline") }
        vm.recommend()
        assertNotNull(vm.issue)
        assertEquals("builtin:asset_icon_bank_card", vm.icon)
        repo.suggest = { _, _ -> try { awaitCancellation() } finally { cancelled = true } }
        vm.recommend()
        assertTrue(vm.recommending)
        vm.updateType(AssetsType.BORROWER)
        assertTrue(cancelled)
        assertFalse(vm.recommending)
        assertTrue(repo.saved.isEmpty())
    }
}
