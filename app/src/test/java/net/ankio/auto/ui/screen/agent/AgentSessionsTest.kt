/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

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
                    save(ChatSession(info, listOf(Exchange(text, secret.joinToString(" ")), Exchange(escaped, encoded)),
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
}
