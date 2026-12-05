package dev.arcdrift.mcp.transport

import dev.arcdrift.mcp.server.ArcDriftMcpServer
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter

/**
 * Standard newline-delimited JSON-RPC 2.0 transport over `stdin` / `stdout`
 * for integrating `arc mcp` with Claude Code, Cursor, Antigravity, and other MCP hosts.
 */
class StdioMcpTransport(
    private val server: ArcDriftMcpServer,
    private val input: InputStream = System.`in`,
    private val output: OutputStream = System.out
) {
    fun runLoop() {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8))

        while (true) {
            val (line, tooLong) = readBoundedLine(reader) ?: break
            val responseJson = if (tooLong) {
                """{"jsonrpc":"2.0","id":null,"error":{"code":-32600,"message":"Request line exceeded maximum allowed length ($MAX_LINE_CHARS chars)."}}"""
            } else {
                server.handleJsonRpcLine(line)
            }
            if (responseJson != null) {
                writer.write(responseJson)
                writer.write("\n")
                writer.flush()
            }
        }
    }

    private fun readBoundedLine(reader: BufferedReader): Pair<String, Boolean>? {
        val sb = StringBuilder()
        var tooLong = false
        while (true) {
            val chInt = reader.read()
            if (chInt < 0) {
                return if (sb.isEmpty() && !tooLong) null else (sb.toString() to tooLong)
            }
            val ch = chInt.toChar()
            if (ch == '\n') {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString() to tooLong
            }
            if (!tooLong) {
                if (sb.length >= MAX_LINE_CHARS) {
                    tooLong = true
                    sb.setLength(0)
                } else {
                    sb.append(ch)
                }
            }
        }
    }

    companion object {
        private const val MAX_LINE_CHARS = 8 * 1024 * 1024
    }
}
