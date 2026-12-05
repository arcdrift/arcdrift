package dev.arcdrift.mcp

import com.sun.net.httpserver.HttpServer
import dev.arcdrift.core.model.ArcGraph
import dev.arcdrift.core.refactoring.InMemoryGraphRefactoringAdapter
import dev.arcdrift.mcp.agent.AgentHttpTransport
import dev.arcdrift.mcp.agent.AgentToolExecutor
import dev.arcdrift.mcp.agent.OpenAiCompatibleAgentClient
import dev.arcdrift.mcp.server.ArcDriftMcpServer
import dev.arcdrift.mcp.transport.StdioMcpTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class McpAuditFixesRegressionTest {

    private fun newServer(name: String): ArcDriftMcpServer {
        val graph = ArcGraph(projectName = name)
        return ArcDriftMcpServer(
            graphProvider = { graph },
            refactoringPort = InMemoryGraphRefactoringAdapter(graph)
        )
    }

    @Test
    fun `AgentHttpTransport rejects embedded userinfo credentials in base URL`() {
        val transport = AgentHttpTransport()
        val ex = assertThrows(IllegalArgumentException::class.java) {
            transport.normalizeV1Base("https://user:secret@example.com/v1")
        }
        assertTrue(ex.message.orEmpty().contains("userinfo", ignoreCase = true))
    }

    @Test
    fun `AgentToolExecutor blocks gradle properties and dot-gradle directories from read_project_file`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val gradleProps = File(root, "gradle.properties").apply { writeText("signing.password=secret") }
        val gradleDirFile = File(root, ".gradle/config.txt").apply {
            parentFile.mkdirs()
            writeText("cache")
        }
        val executor = AgentToolExecutor(newServer("exec-test"), root)
        assertTrue(executor.isProtectedReadTarget(root, gradleProps))
        assertTrue(executor.isProtectedReadTarget(root, gradleDirFile))
    }

    @Test
    fun `StdioMcpTransport rejects oversized line without OutOfMemoryError`() {
        val server = newServer("stdio-test")
        val hugeLine = "x".repeat(8 * 1024 * 1024 + 32) + "\n"
        val input = ByteArrayInputStream(hugeLine.toByteArray(Charsets.UTF_8))
        val output = ByteArrayOutputStream()

        StdioMcpTransport(server, input, output).runLoop()
        val outStr = output.toString(Charsets.UTF_8)
        assertTrue(outStr.contains("-32600"), "Expected JSON-RPC -32600 error, got: $outStr")
    }

    @Test
    fun `OpenAiCompatibleAgentClient history trimming never leaves orphaned tool messages`() {
        val recordedRequestMessages = mutableListOf<JsonArray>()
        val turnCounter = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val bodyStr = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val parsed = Json.parseToJsonElement(bodyStr).jsonObject
            recordedRequestMessages.add(parsed["messages"] as JsonArray)

            val turn = turnCounter.incrementAndGet()
            val respJson = if (turn <= 16) {
                """
                {
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "content": "",
                      "tool_calls": [
                        {"id": "call_${turn}_a", "type": "function", "function": {"name": "get_architecture_slice", "arguments": "{}"}},
                        {"id": "call_${turn}_b", "type": "function", "function": {"name": "get_architecture_slice", "arguments": "{}"}},
                        {"id": "call_${turn}_c", "type": "function", "function": {"name": "get_architecture_slice", "arguments": "{}"}}
                      ]
                    }
                  }]
                }
                """.trimIndent()
            } else {
                """{"choices":[{"message":{"role":"assistant","content":"Done"}}]}"""
            }
            val bytes = respJson.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val mcpServer = newServer("trim-test")
            val agentClient = OpenAiCompatibleAgentClient(
                mcpServer = mcpServer,
                projectRoot = null
            )
            val report = agentClient.runAgentLoop(
                rawUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = "test-model",
                taskPrompt = "inspect",
                maxTurns = 20
            )

            assertTrue(report.success)
            assertTrue(recordedRequestMessages.isNotEmpty())
            for (msgs in recordedRequestMessages) {
                assertTrue(msgs.size <= 42, "Expected bounded message history, got ${msgs.size}")
                if (msgs.size > 2) {
                    val roleAt2 = msgs[2].jsonObject["role"]?.jsonPrimitive?.content
                    assertNotEquals("tool", roleAt2, "Trimming must never leave an orphaned role='tool' message at index 2")
                }
            }
        } finally {
            server.stop(0)
        }
    }
}
