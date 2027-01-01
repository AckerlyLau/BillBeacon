package org.ezbook.server.ledger

import android.app.Application
import kotlinx.coroutines.runBlocking
import android.net.Uri
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ezbook.server.ledger.local.AutoAdapter
import org.ezbook.server.ledger.qianji.QianJiAdapter
import org.ezbook.server.ledger.xiaoxin.XiaoXinAdapter
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.asInput
import org.ezbook.server.ledger.yimu.localRow
import org.ezbook.server.ledger.yimu.toDisplayBill
import org.ezbook.server.ledger.yiyu.YiYuAdapter
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.SimpleDateFormat
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExternalLedgerTest {
    private val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).parse("2026-10-15 14:10:00")!!.time

    private fun bill(t: BillType = BillType.Expend) = BillInfoModel().apply {
        type = t; money = 12.5; cateName = "餐饮-午餐"; remark = "豆浆 油条"; this.time = this@ExternalLedgerTest.time
        accountNameFrom = "微信"; bookName = "家庭"; tags = "a,b,"
    }

    private fun sync(a: ExternalLedger, b: BillInfoModel, options: LedgerSyncOptions = LedgerSyncOptions()): Uri? {
        var result: Uri? = null
        runBlocking { a.syncBill(b, options) { result = it; true } }
        return result
    }

    private fun queryYiMu(rows: String) = FakeYiMuMcpServer().use { fake ->
        fake.respond = { tool, _ ->
            if (tool == "query_bills") """{"book_name":"日常账本","bills":[$rows]}""" else null
        }
        runBlocking { YiMuMcpClient(fake.config()).queryBills(BillQuery(includeExcluded = true)).bills }
    }

    @Test fun yiMuExpenseMapsToEachLedgerAndOfflineRow() {
        val remote = queryYiMu("""
            {"bill_id":101,"time":"2026-06-02 12:00","type":"expense","amount":12.5,"category":"食品餐饮-午餐",
             "account":"钱包","tags":["日常","工作日"],"location":"示例区","currency":"USD",
             "not_into_total":true,"not_into_budget":true}
        """).single()
        assertEquals("示例区", remote.location)
        val row = remote.toDisplayBill()
        assertTrue(row.id < 0)
        assertEquals("食品餐饮 - 午餐", row.cateName)
        assertEquals("USD", row.currency)
        assertEquals(BillInfoModel.FLAG_NOT_COUNT or BillInfoModel.FLAG_NOT_BUDGET, row.flag)
        val original = row.copy()

        // 展示 ID 不能拿去重复新增。地点只在一木镜像中保留，不拼到备注或 URI。
        assertNull(sync(YiMuAdapter(), row))
        val input = row.asInput()
        assertTrue(input.excluded && input.notBudget)
        assertEquals("示例区", remote.asInput().location)
        assertEquals(remote.asInput().copy(location = ""), input)
        assertEquals(input, row.localRow().asInput())
        val params = input.params()
        assertTrue(listOf("is_excluded", "is_reimburse", "not_into_total", "not_into_budget",
            "is_not_budget", "currency", "location").none(params::has))

        val qj = sync(QianJiAdapter(), row, LedgerSyncOptions(
            featureMultiBook = true, bookCount = { 2 }, featureAssetManage = true,
            featureMultiCurrency = true, featureTag = true,
        ))!!
        assertEquals("3", qj.getQueryParameter("flag"))
        assertEquals("食品餐饮/::/午餐", qj.getQueryParameter("catename"))
        assertEquals("日常账本", qj.getQueryParameter("bookname"))
        assertEquals("钱包", qj.getQueryParameter("accountname"))
        assertEquals("日常,工作日", qj.getQueryParameter("tag"))
        assertEquals("USD", qj.getQueryParameter("currency"))
        assertNull(qj.getQueryParameter("id"))

        val xx = sync(XiaoXinAdapter(), row)!!
        assertEquals("食品餐饮", xx.getQueryParameter("parent"))
        assertEquals("午餐", xx.getQueryParameter("child"))
        assertEquals("钱包", xx.getQueryParameter("account"))
        assertEquals("日常 工作日", xx.getQueryParameter("tag"))
        assertEquals("USD", xx.getQueryParameter("currency"))

        val yy = sync(YiYuAdapter(), row)!!
        assertEquals("午餐", yy.getQueryParameter("category"))
        assertEquals("钱包", yy.getQueryParameter("asset1"))
        assertEquals("日常,工作日", yy.getQueryParameter("tags"))
        assertNull(yy.getQueryParameter("currency"))
        for (uri in listOf(xx, yy)) {
            assertEquals("日常账本", uri.getQueryParameter("book"))
            assertNull(uri.getQueryParameter("flag"))
        }
        for (uri in listOf(qj, xx, yy)) assertNull(uri.getQueryParameter("location"))
        val result = runBlocking { AutoAdapter().syncBill(row, LedgerSyncOptions()) { error("unexpected launch") } }
        assertTrue(result.success)
        assertEquals(LedgerChannel.LOCAL, result.channel)
        assertEquals(original, row)
    }

    @Test fun separateYiMuFlagsAndBaseCurrenciesReachQianJiAndLocalRows() {
        val rows = queryYiMu("""
            {"id":102,"time":"2026-06-02 12:10","type":"expense","amount":8,"category":"食品餐饮-午餐",
             "account":"钱包","tags":["日常","工作日"],"currency":"","not_into_total":true},
            {"id":103,"time":"2026-06-02 12:20","type":"expense","amount":9,"currency":"CNY","not_into_budget":true}
        """).map { it.toDisplayBill() }
        val options = LedgerSyncOptions(featureMultiCurrency = true)
        assertEquals(listOf("", "CNY"), rows.map { it.currency })
        val uris = rows.map { qj(it, options) }
        assertEquals(listOf("1", "2"), uris.map { it.getQueryParameter("flag") })
        assertEquals(listOf("CNY", "CNY"), uris.map { it.getQueryParameter("currency") })
        val local = rows.map { it.localRow() }
        assertEquals(listOf("CNY", "CNY"), local.map { it.currency })
        assertEquals(listOf(true, false), local.map { it.isExcluded })
        assertEquals(listOf(false, true), local.map { it.isNotBudget })

        val draft = rows.first().copy(id = 0)
        val yimu = sync(YiMuAdapter(), draft)!!
        assertEquals("日常账本", yimu.getQueryParameter("bookName"))
        assertEquals("食品餐饮", yimu.getQueryParameter("parentCategory"))
        assertEquals("午餐", yimu.getQueryParameter("childCategory"))
        assertEquals("钱包", yimu.getQueryParameter("asset"))
        assertEquals("日常,工作日", yimu.getQueryParameter("tags"))
    }

    @Test fun yiMuTransferFeeAndAccountsMatchDestinationConventions() {
        val transfer = queryYiMu("""
            {"id":104,"time":"2026-06-02 12:30","type":"transfer","amount":30,"fee":1.25,"account":"账户甲","to_account":"账户乙"}
        """).single().toDisplayBill()
        assertEquals(-1.25, transfer.fee, 0.0)
        val qj = sync(QianJiAdapter(), transfer, LedgerSyncOptions(featureAssetManage = true, featureFee = true))!!
        val xx = sync(XiaoXinAdapter(), transfer)!!
        val yy = sync(YiYuAdapter(), transfer)!!
        assertEquals("31.25", qj.getQueryParameter("money"))
        assertEquals("1.25", qj.getQueryParameter("fee"))
        assertEquals("1.25", yy.getQueryParameter("fee"))
        assertNull(xx.getQueryParameter("fee"))
        assertEquals("账户乙", qj.getQueryParameter("accountname2"))
        assertEquals("账户乙", xx.getQueryParameter("account2"))
        assertEquals("账户乙", yy.getQueryParameter("asset2"))
        assertEquals(30.0, transfer.money, 0.0)
    }

    @Test fun capabilitiesAndLaunchFailures() = runBlocking {
        val local = AutoAdapter()
        assertEquals(LedgerCapabilities(supportsSilentWrite = true), local.capabilities)
        assertTrue(local.syncBill(bill(), LedgerSyncOptions()) { error("unexpected launch") }.success)
        val targets = listOf(YiMuAdapter(), YiYuAdapter(), QianJiAdapter(), XiaoXinAdapter())
        for (ledger in targets) {
            assertEquals(LedgerCapabilities(supportsUriFallback = true), ledger.capabilities)
            assertEquals(false, ledger.syncBill(bill(), LedgerSyncOptions()) { false }.success)
            assertEquals(false, ledger.syncCatalog().success)
        }
    }

    @Test fun autoAdapterLaunchesNothing() = assertNull(sync(AutoAdapter(), bill()))

    @Test fun yiMuExpendUri() {
        val u = sync(YiMuAdapter(), bill())!!
        assertEquals("yimu", u.scheme); assertEquals("/addbill", u.path)
        assertEquals("12.5", u.getQueryParameter("money"))
        assertEquals("餐饮", u.getQueryParameter("parentCategory")); assertEquals("午餐", u.getQueryParameter("childCategory"))
        assertEquals("2026-10-15 14:10:00", u.getQueryParameter("time"))
        assertEquals("微信", u.getQueryParameter("asset")); assertEquals("家庭", u.getQueryParameter("bookName"))
        assertEquals("a,b", u.getQueryParameter("tags"))
    }

    /** 收入：一木的父类固定为“收入”，原一级分类作为子类 */
    @Test fun yiMuIncomeUsesIncomeParent() {
        val u = sync(YiMuAdapter(), bill(BillType.Income))!!
        assertEquals("收入", u.getQueryParameter("parentCategory")); assertEquals("餐饮", u.getQueryParameter("childCategory"))
    }

    @Test fun yiMuTransferAndRepaymentIncludeBookAndTags() = runBlocking<Unit> {
        for ((type, expected) in listOf(BillType.Transfer to "transfer", BillType.ExpendRepayment to "repayment")) {
            val bill = bill(type).apply { accountNameTo = "储蓄卡"; bookName = "家庭 & 日常" }
            val uri = YiMuAdapter().buildTransferRepaymentUri(bill) { false }
            assertEquals(expected, uri.getQueryParameter("type"))
            assertEquals("家庭 & 日常", uri.getQueryParameter("bookName"))
            assertEquals("a,b", uri.getQueryParameter("tags"))
            assertEquals("微信", uri.getQueryParameter("fromAsset"))
            assertEquals("储蓄卡", uri.getQueryParameter("toAsset"))
        }
    }

    @Test fun yiMuTransferToCreditCardUsesRepayment() = runBlocking<Unit> {
        val transfer = bill(BillType.Transfer).apply { accountNameTo = "信用卡" }
        val uri = YiMuAdapter().buildTransferRepaymentUri(transfer) { it == "信用卡" }
        assertEquals("repayment", uri.getQueryParameter("type"))
        assertEquals("家庭", uri.getQueryParameter("bookName"))
        assertEquals("a,b", uri.getQueryParameter("tags"))
    }

    @Test fun yiMuBlankBookAndTagsAreOmitted() {
        val uri = sync(YiMuAdapter(), bill(BillType.ExpendRepayment).apply { bookName = " "; tags = ", " })!!
        assertNull(uri.getQueryParameter("bookName"))
        assertNull(uri.getQueryParameter("tags"))
    }

    @Test fun yiMuSkipsUnsupportedTypes() = assertNull(sync(YiMuAdapter(), bill(BillType.ExpendLending)))

    @Test fun yiYuExpendUri() {
        val u = sync(YiYuAdapter(), bill())!!
        assertEquals("yyjz", u.scheme)
        assertEquals("0", u.getQueryParameter("type")); assertEquals("12.5", u.getQueryParameter("money"))
        assertEquals("午餐", u.getQueryParameter("category")); assertEquals("家庭", u.getQueryParameter("book"))
        assertEquals("微信", u.getQueryParameter("asset1")); assertNull(u.getQueryParameter("asset2"))
        assertEquals("2026-10-15 14:10:00", u.getQueryParameter("datetime")); assertEquals("a,b", u.getQueryParameter("tags"))
    }

    @Test fun yiYuTransferCarriesBothAssetsAndAbsFee() {
        val b = bill(BillType.Transfer).apply { accountNameTo = "招商银行"; fee = -1.5 }
        val u = sync(YiYuAdapter(), b)!!
        assertEquals("2", u.getQueryParameter("type"))
        assertEquals("微信", u.getQueryParameter("asset1")); assertEquals("招商银行", u.getQueryParameter("asset2"))
        assertEquals("1.5", u.getQueryParameter("fee"))
        assertNull(u.getQueryParameter("category"))
    }

    @Test fun xiaoXinExpendUri() {
        val u = sync(XiaoXinAdapter(), bill())!!
        assertEquals("xxjz", u.scheme); assertEquals("/create", u.path)
        assertEquals("支出", u.getQueryParameter("type")); assertEquals("12.5", u.getQueryParameter("amount"))
        assertEquals("微信", u.getQueryParameter("account"))
        assertEquals("餐饮", u.getQueryParameter("parent")); assertEquals("午餐", u.getQueryParameter("child"))
        assertEquals("CNY", u.getQueryParameter("currency"))
    }

    // ===== 钱迹（纯逻辑：开关通过 LedgerSyncOptions 注入）=====
    private fun qj(b: BillInfoModel, o: LedgerSyncOptions = LedgerSyncOptions(), type: Int = 0) =
        runBlocking { Uri.parse(QianJiAdapter().buildSyncUri(b, type, o).toString()) }

    @Test fun qianJiMinimalUri() {
        val u = qj(bill())
        assertEquals("0", u.getQueryParameter("type")); assertEquals("12.5", u.getQueryParameter("money"))
        assertEquals("2026-10-15 14:10:00", u.getQueryParameter("time"))
        assertEquals("餐饮/::/午餐", u.getQueryParameter("catename")); assertEquals("0", u.getQueryParameter("catechoose"))
        assertEquals("豆浆 油条", u.getQueryParameter("remark")); assertEquals("CNY", u.getQueryParameter("currency"))
        assertEquals("0", u.getQueryParameter("showresult"))
        // 关闭的功能不应出现
        listOf("bookname", "accountname", "fee", "discount", "tag", "flag").forEach { assertNull(it, u.getQueryParameter(it)) }
    }

    @Test fun qianJiFeatureFlagsAddParams() {
        val b = bill().apply { accountNameTo = "招商银行"; currency = "USD"; id = 7 }
        val u = qj(b, LedgerSyncOptions(featureMultiBook = true, featureAssetManage = true, featureMultiCurrency = true,
            featureTag = true, billFlagNotCount = true, showSuccessPopup = true, bookCount = { 2 }))
        assertEquals("家庭", u.getQueryParameter("bookname"))
        assertEquals("微信", u.getQueryParameter("accountname")); assertEquals("招商银行", u.getQueryParameter("accountname2"))
        assertEquals("USD", u.getQueryParameter("currency")); assertEquals("a,b,", u.getQueryParameter("tag"))
        assertEquals("7", u.getQueryParameter("id")); assertTrue(u.getQueryParameter("flag") != null)
        assertNull(u.getQueryParameter("showresult"))
    }

    /** 单账本或默认账本时不传 bookname */
    @Test fun qianJiOmitsBookForSingleOrDefaultBook() {
        assertNull(qj(bill(), LedgerSyncOptions(featureMultiBook = true, bookCount = { 1 })).getQueryParameter("bookname"))
        val d = bill().apply { bookName = DefaultData.DEFAULT_BOOK_NAME }
        assertNull(qj(d, LedgerSyncOptions(featureMultiBook = true, bookCount = { 3 })).getQueryParameter("bookname"))
    }

    /** 负手续费 -> fee（并计入总额）；正值 -> 优惠 discount */
    @Test fun qianJiFeeAndDiscount() {
        val neg = qj(bill().apply { fee = -2.0 }, LedgerSyncOptions(featureFee = true))
        assertEquals("2.0", neg.getQueryParameter("fee")); assertEquals("14.5", neg.getQueryParameter("money"))
        val pos = qj(bill().apply { fee = 1.0 }, LedgerSyncOptions(featureFee = true))
        assertEquals("1.0", pos.getQueryParameter("discount")); assertEquals("12.5", pos.getQueryParameter("money"))
    }

    @Test fun qianJiTypeMapping() = runBlocking<Unit> {
        val a = QianJiAdapter()
        suspend fun t(bt: BillType, credit: Boolean = false) = a.toQianJiType(bill(bt)) { credit }
        assertEquals(2, t(BillType.Transfer))
        assertEquals(3, t(BillType.Transfer, credit = true))
        assertEquals(5, t(BillType.ExpendReimbursement))
        assertEquals(0, t(BillType.ExpendLending))
        assertEquals(0, t(BillType.ExpendRepayment))
        assertEquals(1, t(BillType.IncomeRefund))
        assertEquals(1, t(BillType.IncomeReimbursement))
        assertEquals(false, a.capabilities.supportsCatalogSync)
        assertEquals(3000L, a.sleepMs)
    }

    @Test fun separateCounterpartyFromIncomeAndUseLoanDirection() {
        val labels = mapOf(BillType.ExpendLending to "借出", BillType.IncomeLending to "借入",
            BillType.ExpendRepayment to "还款", BillType.IncomeRepayment to "收款")
        for ((type, child) in labels) {
            val row = bill(type).apply { accountNameFrom = "对方"; accountNameTo = "银行" }
            assertEquals(child, sync(XiaoXinAdapter(), row)!!.getQueryParameter("child"))
            if (type == BillType.IncomeLending || type == BillType.IncomeRepayment) {
                assertEquals("银行", sync(YiYuAdapter(), row)!!.getQueryParameter("asset1"))
                row.accountNameTo = ""
                assertEquals("对方", sync(YiYuAdapter(), row)!!.getQueryParameter("asset1"))
            }
        }
        val primary = sync(XiaoXinAdapter(), bill().apply { cateName = "餐饮" })!!
        assertEquals("餐饮", primary.getQueryParameter("parent"))
        assertNull(primary.getQueryParameter("child"))
        val empty = sync(XiaoXinAdapter(), bill().apply { cateName = "" })!!
        assertEquals("其他支出", empty.getQueryParameter("child"))
    }

    @Test fun qianJiSerializesOnlyCodeAndDoesNotChargeFeeTwice() {
        val row = bill(BillType.Transfer).apply {
            money = 0.1
            fee = -0.2
            currency = org.ezbook.server.db.model.CurrencyModel("USD", "CNY", 7.2).toJson()
        }
        repeat(2) {
            val uri = qj(row, LedgerSyncOptions(featureFee = true, featureMultiCurrency = true), 2)
            assertEquals("USD", uri.getQueryParameter("currency"))
            assertEquals("0.3", uri.getQueryParameter("money"))
            assertEquals(0.1, row.money, 0.0)
        }
    }
}
