/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import com.google.gson.JsonObject
import java.net.URLEncoder
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.ankio.auto.App
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.storage.backup.BackupFileManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.RuleChangeValidator
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.RuleChangeAuditModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AgentSessionsTest : AppServerTestBase() {
    private val folder get() = app.filesDir.resolve("agent_sessions")

    @Test fun allTextFieldsFilterRegisteredAndEscapedCredentialsBeforeAtomicWrite() {
        val key = "mock-Api\"Key\\tail!"
        val token = "mock-two:piece?private"
        PrefManager.agentApiKey = key
        PrefManager.yimuMcpToken = token
        PrefManager.apiKey = "inactive-credential"
        LogPrivacy.protect("chat-test", "registered-example")
        try {
            val text = "账户：日常卡，备注：午餐"
            val secret = listOf(key, token, "Bearer synthetic-check", "api_key=hidden-sample",
                "registered-example", "inactive-credential", "password=synthetic-password")
            val encoded = URLEncoder.encode(URLEncoder.encode(token, "UTF-8"), "UTF-8")
            val escaped = com.google.gson.Gson().toJson(key)
            val saved = drive {
                AgentSessions.access {
                    val info = SessionInfo(title = "计划 $key")
                    save(ChatSession(info, listOf(Exchange(text, secret.joinToString(" "),
                        thinking = "分析 $key / $token", body = "建议 $escaped"), Exchange(escaped, encoded)),
                        summary = "归纳 registered-example", compacted = 1, analysis = token))
                    read(list().single())
                }
            }
            assertEquals(text, saved.messages.first().question)
            val raw = folder.listFiles()!!.joinToString { it.readText() }
            for (value in listOf("mock-Api", "mock-two", "synthetic-check", "hidden-sample",
                "registered-example", "inactive-credential", "synthetic-password", "Bearer")) {
                assertFalse(value in raw)
            }
            assertEquals(2, folder.listFiles()!!.size)
        } finally {
            LogPrivacy.protect("chat-test", "")
        }
    }

    @Test fun credentialsInCardFieldsAreRedactedAndCannotBecomeExecutablePlaceholders() {
        val sensitive = "example-private-mapping"
        val op = JsonObject().apply {
            addProperty("type", "UPSERT_ASSET_MAP")
            addProperty("name", sensitive)
            addProperty("mapName", "日常卡")
        }
        val turn = ChatTurn("请核对账户")
        val plan = drive {
            db.assetsDao().insert(AssetsModel().apply { name = "日常卡" })
            RuleChangeValidator().propose("添加映射", listOf(op))
        }
        turn.ruleCard = RuleCardState(plan, selected = setOf(1))
        turn.finish()
        LogPrivacy.protect("session-card-test", sensitive)
        try {
            val encode = turn.snapshot()
            val saved = drive { AgentSessions.access {
                save(ChatSession(messages = listOf(encode())))
                read(list().single()).messages.single()
            } }
            assertFalse(folder.listFiles()!!.any { sensitive in it.readText() })
            val reopened = ChatTurn(saved.question)
            drive { reopened.restore(saved) }
            assertTrue(reopened.ruleCard!!.expired)
            assertTrue("日常卡" in reopened.ruleCard!!.plan.changes.single().after.orEmpty())
        } finally {
            LogPrivacy.protect("session-card-test", "")
        }
    }

    @Test fun oldJsonWithoutCardsStillLoadsTheRecordedConversation() {
        val row = SessionInfo(title = "早先的会话")
        folder.mkdirs()
        folder.resolve("${row.id}.json").writeText(
            """{"messages":[{"question":"记了什么","answer":"午餐"}],"summary":"汇总","compacted":1}""")
        val restored = drive { AgentSessions.access { read(row) } }
        assertEquals(Exchange("记了什么", "午餐"), restored.messages.single())
        assertEquals(1, restored.compacted)
    }

    @Test fun legacyTranscriptRestoresBothCardsAndKeepsCompletedWritesReadOnly() {
        // 旧版 JSONObject 输出的嵌套对象和缺省字段。固定样本不经过新快照编码器。
        val row = SessionInfo(title = "旧对话", period = "2026-10")
        val audit = RuleChangeAuditModel(summary = "整理映射", operationsJson = "[]", beforeJson = "[]", afterJson = "[]")
        val id = drive { db.ruleChangeAuditDao().insert(audit) }
        folder.mkdirs()
        folder.resolve("index.json").writeText("""[{"id":"${row.id}","title":"旧对话","period":"2026-10"}]""")
        folder.resolve("${row.id}.json").writeText("""
            {
              "messages":[
                {"question":"交通\/餐饮","answer":"先检查\n再操作","thinking":"查看明细","body":"请核对",
                 "plan":{"version":1,"summary":"整理映射","selected":[1],
                   "auditId":$id,"appliedAt":${audit.appliedAt},"appliedSummary":"仅一项","undone":false,
                   "changes":[{"id":1,"type":"UPSERT_ASSET_MAP","after":"钱包 → 现金","destructive":false,
                     "impact":{"hits":3,"changed":2,"samples":[],"categoryChanges":0}}]},
                 "writePlan":{"version":1,"summary":"新增两笔","ledgerName":"本地","target":"local",
                   "items":[{"id":0,"action":"add_bill","detail":"公交 2.50"},{"id":1,"action":"add_bill","detail":"午餐 16"}],
                   "selected":[0,1],"writeStates":[{"id":0,"message":"已保存","done":true,"undone":false,"retryable":false}]}},
                {"question":"还在生成","answer":null}
              ],"summary":"上一次摘要","compacted":1,"analysis":"当月收支","tokens":512
            }
        """.trimIndent())
        val session = drive { AgentSessions.access { read(list().single()) } }
        assertEquals(row, session.info)
        assertEquals(1, session.compacted)
        assertEquals("上一次摘要", session.summary)
        assertEquals("当月收支", session.analysis)
        assertEquals(512, session.tokens)
        assertNull(session.messages.last().answer)
        val turn = ChatTurn(session.messages.first().question)
        drive { turn.restore(session.messages.first()) }
        assertEquals("交通/餐饮", turn.question)
        assertEquals("先检查\n再操作", turn.pair!!.answer)
        assertEquals("请核对", turn.text)
        assertEquals("查看明细", turn.thinking)
        val rule = checkNotNull(turn.ruleCard)
        assertEquals(setOf(1), rule.selected)
        assertEquals(id, rule.applied!!.auditId)
        assertEquals("仅一项", rule.appliedSummary)
        assertFalse(rule.editable)
        assertFalse(rule.undone)
        val writes = checkNotNull(turn.writeCard)
        assertEquals(setOf(1), writes.selected)
        assertTrue(writes.states.getValue(0).done)
        assertFalse(writes.states.getValue(0).canUndo)
        assertFalse(writes.selectable(0))
        assertTrue(writes.selectable(1))

        val snapshot = turn.snapshot()
        val saved = drive {
            db.ruleChangeAuditDao().markUndone(id)
            AgentSessions.access {
                save(session.copy(messages = listOf(snapshot())))
                read(row).messages.single()
            }
        }
        val current = ChatTurn(saved.question)
        drive { current.restore(saved) }
        assertTrue(current.ruleCard!!.undone)
        assertEquals(writes.states, current.writeCard!!.states)
        assertEquals(setOf(1), current.writeCard!!.selected)
        assertEquals(0, license.requestCount)
    }

    @Test fun unreadableRuleOnlyDisablesThatCardAndRetainsTheWriteReceipt() {
        val row = SessionInfo(title = "旧对话")
        folder.mkdirs()
        folder.resolve("${row.id}.json").writeText("""
            {"messages":[{"question":"处理账单","answer":"核对完成","plan":{"version":0},
               "writePlan":{"version":1,"summary":"新增","ledgerName":"本地","target":"local",
                   "items":[{"id":0,"action":"add_bill","detail":"午餐 16"}],"selected":[],
                   "writeStates":[{"id":0,"message":"已撤销","done":true,"undone":true,"retryable":false}]}},
                {"question":"继续","answer":"已核对"}]}
        """.trimIndent())
        val session = drive { AgentSessions.access { read(row) } }
        val turn = ChatTurn(session.messages.first().question)
        drive { turn.restore(session.messages.first()) }
        assertEquals("核对完成", turn.text)
        assertNotNull(turn.error)
        assertNull(turn.ruleCard)
        assertTrue(turn.writeCard!!.states.getValue(0).undone)
        assertFalse(turn.writeCard!!.selectable(0))
        assertEquals("已核对", session.messages.last().answer)
        assertEquals(0, license.requestCount)
    }

    @Test fun unfinishedTurnAndOrphanedAtomicWriteDoNotReplaceLastCompleteReply() {
        val a = SessionInfo(title = "出行")
        val b = SessionInfo(title = "预算")
        drive {
            AgentSessions.access {
                save(ChatSession(a, listOf(Exchange("出行费用", "通勤 12"), Exchange("餐饮", null))))
                save(ChatSession(b))
                select(a)
            }
        }
        // 杀进程时尚未 rename 的临时文件，读取仍以正式文件为准。
        folder.resolve("${a.id}.json.new").writeText("{")
        val actual = drive { AgentSessions.access { read(list().first()) } }
        assertEquals(a, actual.info)
        assertEquals("通勤 12", actual.messages.first().answer)
        assertNull(actual.messages[1].answer)
        assertTrue(drive { AgentSessions.access { delete(a.id) } } == listOf(b))
        assertFalse(folder.resolve("${a.id}.json").exists())
    }

    @Test fun privateTranscriptsDoNotEnterPkBackups() {
        val row = SessionInfo(title = "session-only-title")
        drive { AgentSessions.access { save(ChatSession(row, listOf(Exchange("session-only-question", "预算结余")))) } }
        val archive = app.cacheDir.resolve("session.pk")
        PrefManager.backupEncrypt = false
        drive { BackupFileManager(app).packData(archive.path) }
        ZipFile(archive).use { zip ->
            assertNotNull(zip.getEntry("auto.db"))
            for (entry in zip.entries()) {
                assertFalse("agent_sessions" in entry.name || row.id in entry.name)
                if (!entry.isDirectory) {
                    val content = zip.getInputStream(entry).use { it.readBytes().decodeToString() }
                    assertFalse("session-only-" in content)
                }
            }
        }
    }

    @Test fun queuedAccessWritesToDirectoryCapturedAtCallSite() {
        val original = net.ankio.auto.autoApp
        val otherDir = java.nio.file.Files.createTempDirectory("agent-sessions-other-").toFile()
        val otherApp = object : App() {
            override fun getFilesDir() = otherDir
        }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            drive {
                coroutineScope {
                    val blocker = launch(Dispatchers.IO) {
                        AgentSessions.access {
                            entered.countDown()
                            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        }
                    }
                    assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    val writer = launch(start = CoroutineStart.UNDISPATCHED) {
                        AgentSessions.access { save(ChatSession(SessionInfo(title = "旧目录会话"))) }
                    }
                    net.ankio.auto.autoApp = otherApp
                    release.countDown()
                    blocker.join()
                    writer.join()
                }
            }
            assertTrue(drive { AgentSessions.access { list().isEmpty() } })
            net.ankio.auto.autoApp = original
            assertEquals(listOf("旧目录会话"), drive { AgentSessions.access { list().map { it.title } } })
        } finally {
            net.ankio.auto.autoApp = original
            otherDir.deleteRecursively()
        }
    }

    @Test fun failedTurnPersistsThinkingPartialBodyAndSanitizedErrorCodeWithoutJoiningContext() {
        val failed = ChatTurn("转账能否忽略").apply {
            thinking = "先核对两笔同账户流水\n再确认是否需要忽略规则"
            text = "正在整理建议"
            errorCode = "empty_reasoning"
            error = net.ankio.auto.ui.screen.intro.ai.AiNotice.from("empty_reasoning")
        }
        val unsafeCode = ChatTurn("异常错误码").apply {
            thinking = "内部推理"
            errorCode = "raw provider error with spaces"
            error = net.ankio.auto.ui.screen.intro.ai.AiNotice(net.ankio.auto.R.string.agent_connection_error)
        }
        val encodeFailed = failed.snapshot()
        val encodeUnsafe = unsafeCode.snapshot()
        val saved = drive {
            AgentSessions.access {
                save(ChatSession(SessionInfo(title = "失败回看"), listOf(encodeFailed(), encodeUnsafe())))
                read(list().single())
            }
        }
        assertEquals("empty_reasoning", saved.messages[0].errorCode)
        assertNull(saved.messages[1].errorCode)
        assertFalse("raw provider error" in folder.listFiles()!!.joinToString { it.readText() })

        val reopenedFailed = ChatTurn(saved.messages[0].question)
        val reopenedUnsafe = ChatTurn(saved.messages[1].question)
        drive {
            reopenedFailed.restore(saved.messages[0])
            reopenedUnsafe.restore(saved.messages[1])
        }
        assertNull(reopenedFailed.pair)
        assertEquals("先核对两笔同账户流水\n再确认是否需要忽略规则", reopenedFailed.thinking)
        assertEquals("正在整理建议", reopenedFailed.text)
        assertEquals("empty_reasoning", reopenedFailed.errorCode)
        assertEquals(
            net.ankio.auto.ui.screen.intro.ai.AiNotice(net.ankio.auto.R.string.ai_failure_empty_reasoning),
            reopenedFailed.error,
        )
        assertNull(reopenedUnsafe.pair)
        assertEquals("内部推理", reopenedUnsafe.thinking)
        assertEquals(
            net.ankio.auto.ui.screen.intro.ai.AiNotice(net.ankio.auto.R.string.agent_interrupted),
            reopenedUnsafe.error,
        )
    }
}
