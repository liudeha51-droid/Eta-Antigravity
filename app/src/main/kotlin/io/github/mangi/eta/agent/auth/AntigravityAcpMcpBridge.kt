package io.github.mangi.eta.agent.auth

import android.util.Base64
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 进程内只读/执行统一回环 MCP 服务，将 Eta 当前已启用的本地工具与外部 MCP 工具暴露给 Antigravity ACP。
 */
internal object AntigravityAcpMcpBridge {
    private data class BoundExecutor(
        val executor: AgentModelClient.ToolExecutor,
    )

    private data class SessionRoute(
        val runSessionId: String,
        val tools: JSONArray,
    )

    private val executorsByRunId = ConcurrentHashMap<String, BoundExecutor>()
    private val routesByToken = ConcurrentHashMap<String, SessionRoute>()
    private val workers = Executors.newCachedThreadPool()
    private val serverLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    fun bindExecutor(runSessionId: String, executor: AgentModelClient.ToolExecutor) {
        if (runSessionId.isNotBlank()) {
            executorsByRunId[runSessionId] = BoundExecutor(executor)
        }
    }

    fun unbindExecutor(runSessionId: String) {
        if (runSessionId.isNotBlank()) {
            executorsByRunId.remove(runSessionId)
        }
    }

    fun registerSessionTools(
        acpSessionKey: String,
        runSessionId: String,
        tools: JSONArray,
    ): String? {
        if (tools.length() == 0 || !executorsByRunId.containsKey(runSessionId)) {
            return null
        }
        val port = ensureServerStarted()
        val token = tokenFor(acpSessionKey)
        routesByToken[token] = SessionRoute(runSessionId = runSessionId, tools = tools)
        return "http://127.0.0.1:$port/s/$token/mcp"
    }

    private fun tokenFor(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(StandardCharsets.UTF_8))
        return digest.take(12).joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
    }

    private fun ensureServerStarted(): Int {
        val current = serverSocket
        if (current != null && !current.isClosed && boundPort > 0) {
            return boundPort
        }
        synchronized(serverLock) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed && boundPort > 0) {
                return boundPort
            }
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            boundPort = ss.localPort
            Thread({
                while (!ss.isClosed) {
                    try {
                        val sock = ss.accept()
                        workers.submit { handleSocket(sock) }
                    } catch (_: Throwable) {
                        if (ss.isClosed) break
                    }
                }
            }, "AntigravityAcpMcpHttp").apply {
                isDaemon = true
                start()
            }
            return boundPort
        }
    }

    private fun handleSocket(sock: Socket) {
        try {
            sock.soTimeout = 60_000
            val input = BufferedInputStream(sock.getInputStream())
            val rawHeaderBytes = readHeaders(input) ?: return
            val headerText = String(rawHeaderBytes, StandardCharsets.US_ASCII)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return
            val parts = lines[0].split(" ")
            if (parts.size < 2) return
            val method = parts[0].trim().uppercase()
            val path = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            var contentLength = 0
            var chunked = false
            for (i in 1 until lines.size) {
                val colon = lines[i].indexOf(':')
                if (colon <= 0) continue
                val k = lines[i].substring(0, colon).trim().lowercase()
                val v = lines[i].substring(colon + 1).trim()
                headers[k] = v
                if (k == "content-length") {
                    contentLength = v.toIntOrNull() ?: 0
                } else if (k == "transfer-encoding" && v.lowercase().contains("chunked")) {
                    chunked = true
                }
            }
            val body = when {
                chunked -> readChunkedBody(input)
                contentLength > 0 -> readExact(input, contentLength.coerceAtMost(8 * 1024 * 1024))
                else -> ByteArray(0)
            }

            val reply = dispatch(method, path, headers, body)
            val out = sock.getOutputStream()
            val sb = StringBuilder()
                .append("HTTP/1.1 ").append(reply.status).append(" OK\r\n")
            reply.headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
            sb.append("Content-Length: ").append(reply.body.size).append("\r\n")
                .append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
            if (reply.body.isNotEmpty()) out.write(reply.body)
            out.flush()
        } catch (_: Throwable) {
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun readHeaders(input: InputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) break else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (baos.size() > 65536) return null
        }
        return baos.toByteArray()
    }

    private fun readExact(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) break
            off += n
        }
        return if (off == len) buf else buf.copyOf(off)
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLineAscii(input) ?: break
            val sizeHex = line.substringBefore(';').trim()
            if (sizeHex.isEmpty()) continue
            val size = sizeHex.toIntOrNull(16) ?: break
            if (size <= 0) {
                readLineAscii(input)
                break
            }
            out.write(readExact(input, size))
            readLineAscii(input)
        }
        return out.toByteArray()
    }

    private fun readLineAscii(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("US-ASCII")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 8192) break
        }
        return baos.toString("US-ASCII")
    }

    private class HttpReply(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun jsonReply(status: Int, bodyObj: Any, sessionId: String): HttpReply {
        val hdrs = linkedMapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Mcp-Session-Id" to sessionId,
        )
        return HttpReply(status, hdrs, bodyObj.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun dispatch(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): HttpReply {
        val match = Regex("^/s/([A-Za-z0-9]+)/mcp$").matchEntire(path)
            ?: return HttpReply(404, mapOf("Content-Type" to "application/json"), "{\"error\":\"not_found\"}".toByteArray())
        val token = match.groupValues[1]
        val route = routesByToken[token]
            ?: return HttpReply(404, mapOf("Content-Type" to "application/json"), "{\"error\":\"unknown_session\"}".toByteArray())
        val sessionId = headers["mcp-session-id"]?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

        if (method == "DELETE") {
            return HttpReply(200, mapOf("Mcp-Session-Id" to sessionId), ByteArray(0))
        }
        if (method == "GET") {
            val accept = headers["accept"].orEmpty().lowercase()
            if ("text/event-stream" in accept) {
                return HttpReply(405, mapOf("Mcp-Session-Id" to sessionId), ByteArray(0))
            }
            return jsonReply(200, JSONObject().put("ok", true).put("server", "eta"), sessionId)
        }
        if (method != "POST") {
            return HttpReply(405, mapOf("Mcp-Session-Id" to sessionId), ByteArray(0))
        }

        val parsed = runCatching { JSONTokener(String(body, StandardCharsets.UTF_8)).nextValue() }.getOrNull()
            ?: return jsonReply(400, JSONObject().put("error", "invalid_json"), sessionId)

        return if (parsed is JSONArray) {
            val replies = JSONArray()
            for (i in 0 until parsed.length()) {
                val item = parsed.optJSONObject(i) ?: continue
                handleRpc(item, route)?.let(replies::put)
            }
            if (replies.length() == 0) {
                HttpReply(202, mapOf("Mcp-Session-Id" to sessionId), ByteArray(0))
            } else {
                jsonReply(200, replies, sessionId)
            }
        } else if (parsed is JSONObject) {
            val reply = handleRpc(parsed, route)
            if (reply == null) {
                HttpReply(202, mapOf("Mcp-Session-Id" to sessionId), ByteArray(0))
            } else {
                jsonReply(200, reply, sessionId)
            }
        } else {
            jsonReply(400, JSONObject().put("error", "invalid_rpc_payload"), sessionId)
        }
    }

    private fun handleRpc(msg: JSONObject, route: SessionRoute): JSONObject? {
        val reqId = if (msg.has("id") && !msg.isNull("id")) msg.get("id") else null
        val method = msg.optString("method")
        val params = msg.optJSONObject("params") ?: JSONObject()

        if (method.startsWith("notifications/") || reqId == null) return null

        return when (method) {
            "initialize" -> {
                val proto = params.optString("protocolVersion").ifBlank { "2025-03-26" }
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", reqId)
                    .put(
                        "result",
                        JSONObject()
                            .put("protocolVersion", proto)
                            .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                            .put("serverInfo", JSONObject().put("name", "eta").put("version", "1.0.0")),
                    )
            }
            "ping" -> JSONObject().put("jsonrpc", "2.0").put("id", reqId).put("result", JSONObject())
            "resources/list" -> JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", reqId)
                .put("result", JSONObject().put("resources", JSONArray()))
            "prompts/list" -> JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", reqId)
                .put("result", JSONObject().put("prompts", JSONArray()))
            "tools/list" -> {
                val mcpTools = JSONArray()
                for (i in 0 until route.tools.length()) {
                    val tool = route.tools.optJSONObject(i) ?: continue
                    val fn = tool.optJSONObject("function") ?: continue
                    val name = fn.optString("name").trim()
                    if (name.isEmpty()) continue
                    val rawSchema = fn.optJSONObject("parameters")
                        ?: JSONObject().put("type", "object").put("properties", JSONObject())
                    mcpTools.put(
                        JSONObject()
                            .put("name", name)
                            .put("description", compactDescription(fn.optString("description"), MAX_TOOL_DESC_CHARS))
                            .put("inputSchema", compactSchema(rawSchema)),
                    )
                }
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", reqId)
                    .put("result", JSONObject().put("tools", mcpTools))
            }
            "tools/call" -> {
                val toolName = params.optString("name")
                val arguments = params.optJSONObject("arguments") ?: JSONObject()
                val bound = executorsByRunId[route.runSessionId]
                if (bound == null) {
                    return JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", reqId)
                        .put(
                            "result",
                            JSONObject()
                                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Eta tool executor is not active")))
                                .put("isError", true),
                        )
                }
                runCatching {
                    val call = AgentModelClient.ToolCall(
                        id = "acp_${UUID.randomUUID()}",
                        name = toolName,
                        argumentsJson = arguments.toString(),
                        round = 1,
                    )
                    val res = bound.executor.execute(call)
                    val content = JSONArray()
                    if (res.content.isNotEmpty()) {
                        content.put(JSONObject().put("type", "text").put("text", res.content))
                    }
                    res.images.forEach { img ->
                        decodeImageItem(img)?.let(content::put)
                    }
                    if (content.length() == 0) {
                        content.put(JSONObject().put("type", "text").put("text", "{}"))
                    }
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", reqId)
                        .put("result", JSONObject().put("content", content).put("isError", false))
                }.getOrElse { err ->
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", reqId)
                        .put(
                            "result",
                            JSONObject()
                                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Error: ${err.message ?: err.javaClass.simpleName}")))
                                .put("isError", true),
                        )
                }
            }
            else -> JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", reqId)
                .put("error", JSONObject().put("code", -32601).put("message", "Method not found: $method"))
        }
    }

    private fun decodeImageItem(img: AgentModelClient.ModelImage): JSONObject? {
        val ref = img.reference.trim()
        if (ref.startsWith("data:") && ";base64," in ref) {
            val mime = ref.substringAfter("data:").substringBefore(";base64,").ifBlank { img.mimeType }
            val b64 = ref.substringAfter(";base64,")
            if (b64.isNotEmpty()) {
                return JSONObject().put("type", "image").put("data", b64).put("mimeType", mime)
            }
        }
        val file = File(ref)
        if (file.isFile) {
            val b64 = runCatching { Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) }.getOrNull()
            if (!b64.isNullOrEmpty()) {
                return JSONObject().put("type", "image").put("data", b64).put("mimeType", img.mimeType.ifBlank { "image/jpeg" })
            }
        }
        return null
    }

    private const val MAX_TOOL_DESC_CHARS = 72
    private const val MAX_PROP_DESC_CHARS = 40

    internal fun compactDescription(raw: String, maxChars: Int): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.length <= maxChars) return clean
        return clean.take(maxChars - 1).trimEnd() + "…"
    }

    internal fun compactSchema(schema: JSONObject): JSONObject {
        val copy = JSONObject(schema.toString())
        compactSchemaNode(copy, isRoot = true)
        return copy
    }

    private fun compactSchemaNode(node: JSONObject, isRoot: Boolean) {
        if (!isRoot && node.has("description")) {
            val desc = compactDescription(node.optString("description"), MAX_PROP_DESC_CHARS)
            if (desc.isEmpty()) node.remove("description") else node.put("description", desc)
        }
        val props = node.optJSONObject("properties")
        if (props != null) {
            val keys = props.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                props.optJSONObject(key)?.let { compactSchemaNode(it, isRoot = false) }
            }
        }
        node.optJSONObject("items")?.let { compactSchemaNode(it, isRoot = false) }
        for (combKey in listOf("anyOf", "oneOf", "allOf")) {
            val arr = node.optJSONArray(combKey) ?: continue
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { compactSchemaNode(it, isRoot = false) }
            }
        }
    }
}
