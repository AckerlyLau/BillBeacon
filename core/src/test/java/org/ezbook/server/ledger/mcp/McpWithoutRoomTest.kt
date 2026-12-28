package org.ezbook.server.ledger.mcp

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.args
import org.junit.Assert.*
import org.junit.Test

class McpWithoutRoomTest {
    @Test fun undoRequiresCheckedTransportAndSessionExpiryNeverReplaysIt() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val http = McpHttpClient(server.url("/mcp").toString(), "test-only")
            val raw = runCatching { http.callTool("undo_write", args("id" to 31)) }.exceptionOrNull()
            assertTrue(raw is McpException)
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setHeader("Mcp-Session-Id", "old")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
            server.enqueue(MockResponse().setResponseCode(202))
            server.enqueue(MockResponse().setResponseCode(404))
            // 会话重放若误发，立即失败而不等待超时。
            server.enqueue(MockResponse().setResponseCode(500))
            val error = runCatching { YiMuMcpClient(http).undoWrite("31") }.exceptionOrNull() as McpException
            assertEquals(404, error.httpCode)
            assertEquals(3, server.requestCount)
            repeat(2) { server.takeRequest() }
            val call = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject.getAsJsonObject("params")
            assertEquals("undo_write", call["name"].asString)
            assertTrue(call.getAsJsonObject("arguments")["id"].asJsonPrimitive.isNumber)
        }
    }

    @Test fun serverNotificationsWithNoRequestIdAreSkippedAndAuthErrorsStaySpecific() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val endpoint = server.url("/mcp").toString()
            server.enqueue(MockResponse().setResponseCode(401))
            val error = runCatching { McpHttpClient(endpoint, "test-only").ping() }.exceptionOrNull() as McpException
            assertEquals(McpException.Kind.AUTH, error.kind)
            assertEquals("MCP HTTP 401", error.message)
            assertTrue(error.safeToFallback)
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
            server.enqueue(MockResponse().setResponseCode(202))
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                """data: {"jsonrpc":"2.0","id":null,"method":"notifications/progress"}

data: {"jsonrpc":"2.0","id":2,"result":{}}

"""))
            McpHttpClient(endpoint, "test-only").ping()
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun loggingDoesNotRequireAndroidOrAnInitializedDatabase() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
            server.enqueue(MockResponse().setResponseCode(202))
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{}}"""))
            server.enqueue(MockResponse().setResponseCode(500))
            val client = McpHttpClient(server.url("/mcp").toString(), "test-only")
            client.ping()
            val error = runCatching { client.ping() }.exceptionOrNull()
            assertEquals("http_500", (error as McpException).reason)
            assertEquals(4, server.requestCount)
            val init = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
            assertEquals("BillBeacon", init.getAsJsonObject("params").getAsJsonObject("clientInfo")["name"].asString)
        }
    }
}
