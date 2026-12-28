package net.ankio.auto.storage

import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.runBlocking
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.http.api.LogAPI
import net.ankio.auto.testing.TestApp
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.LogModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LogExportTest : AppServerTestBase() {
    @Test fun snapshotCountsRealRowsExcludedByPagination() = runBlocking<Unit> {
        Logger.flush()
        db.logDao().clear()
        // 直接插入超过导出窗口的记录，主键故意不连续，主键最大值不能代表总数。
        db.logDao().insert((1..20007).map { LogModel(id = it * 2, time = it.toLong(), message = "export-$it") })
        val lines = Logger.packageLogs(app).readLines()
        assertTrue("导出分页上限截断 7 条较早日志" in lines)
        val exported = lines.filter { ": export-" in it }
        assertEquals(20000, exported.size)
        assertTrue(exported.first().endsWith("export-20007"))
        assertTrue(exported.last().endsWith("export-8"))
    }

    @Test fun boundedQueueReportsDropsAndRetainsTheMostRecentMessages() = runBlocking<Unit> {
        // 暂缓清理让接收者停在首批发送，确保有确定的背压。
        LogAPI.withExportSnapshot { repeat(400) { Logger.i("burst-$it") } }
        val lines = Logger.packageLogs(app).readLines()
        assertTrue(lines.any { it.contains("日志队列丢弃") })
        assertTrue(lines.any { it.endsWith("burst-399") })
        assertTrue(lines.count { ": burst-" in it } in 1..399)
    }

    @Test fun exportsEachEntryOnceAndStopsAtFirstShortPage() = runBlocking {
        val offsets = mutableListOf<Int>()
        val logs = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, args ->
                if (sql.contains("FROM LogModel") && sql.contains("OFFSET")) {
                    offsets += (args.last() as Number).toInt()
                }
            }, Executor { it.run() }).build()
        Logger.flush()
        Db.useForTest(logs)
        for (count in listOf(0, 9, 1000, 1001, 2011)) {
            logs.logDao().clear()
            logs.logDao().insert((1..count).map { LogModel(time = it.toLong(), message = "row-$it") })
            offsets.clear()
            val file = Logger.packageLogs(app)
            assertTrue(file.name.startsWith("BillBeacon_"))
            val exported = file.readLines()
            assertTrue("烽火识账日志文件" in exported)
            val lines = exported.filter { ": row-" in it }
            assertEquals((count downTo 1).toList(), lines.map { it.substringAfterLast("row-").toInt() })
            assertEquals((0..count step 1000).toList(), offsets)
        }
    }
}
