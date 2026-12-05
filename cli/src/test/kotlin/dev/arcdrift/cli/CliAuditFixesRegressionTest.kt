package dev.arcdrift.cli

import dev.arcdrift.cli.reporter.MarkdownPrReporter
import dev.arcdrift.cli.ui.LocalBrowserUiServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.Socket
import java.net.URI
import java.nio.file.Path

class CliAuditFixesRegressionTest {

    @Test
    fun `MarkdownPrReporter escapes square brackets to prevent link and image injection`() {
        val escaped = MarkdownPrReporter.escapeMarkdownText("![tracker](https://evil.test) [click](https://evil.test)")
        assertEquals("!\\[tracker\\](https://evil.test) \\[click\\](https://evil.test)", escaped)
    }

    @Test
    fun `LocalBrowserUiServer rejects HTTP requests missing a Host header`(@TempDir tempDir: Path) {
        val server = LocalBrowserUiServer(rootDir = tempDir.toFile(), requestedPort = 0)
        val url = server.start()
        val port = URI.create(url).port
        try {
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.write("GET /api/graph HTTP/1.0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                val response = sock.getInputStream().bufferedReader().readText()
                assertTrue(response.contains("403"), "Expected 403 Forbidden for missing Host header, got:\n$response")
            }
        } finally {
            server.stop()
        }
    }
}
