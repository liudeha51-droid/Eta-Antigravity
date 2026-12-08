package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.auth.AntigravityAccount
import io.github.mangi.eta.agent.auth.AntigravityAcpMcpBridge
import io.github.mangi.eta.agent.auth.AntigravityImage
import io.github.mangi.eta.agent.auth.AntigravityTurn
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject

internal object AntigravityProvider : AgentProviderClient {
    override val id = "antigravity"
    override val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.ANTIGRAVITY,
        streamingText = true,
        streamingToolCalls = false,
        imageInput = true,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = false,
    )

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val systemMessages = mutableListOf<String>()
        val turns = mutableListOf<AntigravityTurn>()
        for (index in 0 until request.messages.length()) {
            val message = request.messages.getJSONObject(index)
            val role = message.optString("role")
            val rawContent = message.opt("content")
            val text = providerMessageText(rawContent)
            val images = extractTurnImages(rawContent)
            if (role == "system") {
                if (text.isNotBlank()) systemMessages += text
            } else {
                turns += AntigravityTurn(role, text, images)
            }
        }

        if (request.purpose == ProviderRequestPurpose.TITLE_GENERATION) {
            return JSONObject()
                .put("role", "assistant")
                .put("content", synthesizeLocalTitle(turns))
                .put("finish_reason", "end_turn")
                .let(::ProviderResponse)
        }

        val configuredRules = request.config.systemPrompt.trim()
        val isChat = request.purpose == ProviderRequestPurpose.CHAT
        val userRules: String
        val remainingSystems: List<String>
        if (isChat && configuredRules.isNotEmpty() && systemMessages.firstOrNull()?.trim() == configuredRules) {
            userRules = configuredRules
            remainingSystems = systemMessages.drop(1)
        } else {
            userRules = if (isChat) configuredRules else ""
            remainingSystems = systemMessages
        }

        val effectiveTools = request.effectiveTools
        val acpSessionKey = "${request.sessionId}:${request.purpose.name}"
        val mcpServerUrl = if (isChat && effectiveTools.length() > 0) {
            AntigravityAcpMcpBridge.registerSessionTools(
                acpSessionKey = acpSessionKey,
                runSessionId = request.sessionId,
                tools = effectiveTools,
            )
        } else {
            null
        }
        val toolsDisabled = mcpServerUrl == null
        val toolDigest = if (mcpServerUrl == null) {
            ""
        } else {
            buildToolNamesDigest(effectiveTools)
        }

        val baseSystemAppend = filterSystemPromptAppend(
            messages = remainingSystems,
            toolsDisabled = toolsDisabled,
        )
        val systemPromptAppend = if (mcpServerUrl != null) {
            buildString {
                if (baseSystemAppend.isNotBlank()) {
                    append(baseSystemAppend).append("\n\n")
                }
                append(
                    "【Android 设备与系统助手工具说明】\n" +
                        "Eta 的全部系统助手工具已通过名为 `eta` 的 MCP 服务器挂载到你的工具声明中。" +
                        "注意：Antigravity 客户端会自动在工具名前加上 MCP 服务器前缀（通常形如 `mcp_eta_<hash>_<工具名>`，请以你当前工具列表里的实际声明名称为准）。\n" +
                        "当前会话实际已挂载的 Eta 工具名：" +
                        toolDigest.trimEnd(',').replace(",", "、") + "。\n" +
                        "- 需要查看当前屏幕、截图或获取 UI 节点时，直接调用对应的 `*_observe_screen` 工具（需要看画面时传 `include_screenshot=true`，再对返回的图片路径调用 `read_file`），不要绕道终端手写 `screencap`。\n" +
                        "- 需要执行 Android/Linux Shell 命令时，调用对应的 `*_terminal`（不要用内置 `run_command`）；操作屏幕、应用、联系人、相册、通知、位置、文件或系统状态时，直接调用对应的 Eta MCP 工具。",
                )
            }
        } else {
            baseSystemAppend
        }

        val reply = AntigravityAccount.chat(
            sessionKey = acpSessionKey,
            model = request.config.model,
            reasoningEffort = request.config.effectiveReasoningEffort,
            reasoningCapabilities = request.config.reasoningCapabilities,
            userRules = userRules,
            systemPromptAppend = systemPromptAppend,
            syncUserRules = isChat,
            turns = turns,
            controller = runController,
            onEvent = onEvent,
            mcpServerUrl = mcpServerUrl,
            mcpToolsDigest = toolDigest,
            allowToolPermissions = isChat,
        )
        return JSONObject()
            .put("role", "assistant")
            .put("content", reply.content)
            .apply {
                if (reply.reasoningContent.isNotEmpty()) {
                    put("reasoning_content", reply.reasoningContent)
                }
            }
            .put("finish_reason", reply.finishReason)
            .let(::ProviderResponse)
    }

    private fun buildToolNamesDigest(tools: JSONArray): String = buildString {
        for (i in 0 until tools.length()) {
            val name = tools.optJSONObject(i)?.optJSONObject("function")?.optString("name").orEmpty()
            if (name.isNotBlank()) append(name).append(',')
        }
    }

    private fun extractTurnImages(content: Any?): List<AntigravityImage> {
        val arr = content as? JSONArray ?: return emptyList()
        val list = mutableListOf<AntigravityImage>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("type") != "image_url") continue
            val url = item.optJSONObject("image_url")?.optString("url").orEmpty()
            if (url.startsWith("data:") && ";base64," in url) {
                val mime = url.substringAfter("data:").substringBefore(";base64,").ifBlank { "image/jpeg" }
                val b64 = url.substringAfter(";base64,")
                if (b64.isNotEmpty()) {
                    list += AntigravityImage(mimeType = mime, base64Data = b64)
                }
            }
        }
        return list
    }

    private fun filterSystemPromptAppend(
        messages: List<String>,
        toolsDisabled: Boolean,
    ): String {
        if (!toolsDisabled) return messages.joinToString("\n\n")
        return messages.mapNotNull { raw ->
            val trimmed = raw.trim()
            when {
                trimmed.isEmpty() -> null
                trimmed.contains("你可以回答日常问题，也可以操作当前 Android 手机。") &&
                    trimmed.contains("当前配置的模型：") -> null
                trimmed.startsWith("需要补充读取托管搜索的来源页面时使用 fetch_url。") ||
                    trimmed.startsWith("查找公开网页使用本地 web_search，") -> null
                trimmed.startsWith("当任务包含互不依赖的多源取证、") -> null
                trimmed.startsWith("已启用 Skills 索引（仅元信息，正文按需加载）：") -> null
                trimmed.startsWith("持久记忆已启用。") -> extractMemoryCore(trimmed)
                else -> trimmed
            }
        }.joinToString("\n\n")
    }

    private fun extractMemoryCore(memoryPrompt: String): String? {
        val startTag = "<memory_core>"
        val endTag = "</memory_core>"
        val start = memoryPrompt.indexOf(startTag)
        val end = memoryPrompt.indexOf(endTag)
        if (start < 0 || end <= start) return null
        val content = memoryPrompt.substring(start + startTag.length, end).trim()
        if (content.isEmpty()) return null
        return "$startTag\n$content\n$endTag"
    }

    private fun synthesizeLocalTitle(turns: List<AntigravityTurn>): String {
        val raw = turns.lastOrNull { it.role == "user" }?.text.orEmpty()
        val lines = raw.lineSequence().map { it.trim() }.toList()
        val userText = lines.firstOrNull { it.startsWith("User:") }
            ?.removePrefix("User:")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "[Sent image attachment]" }
        val assistantText = lines.firstOrNull { it.startsWith("Assistant:") }
            ?.removePrefix("Assistant:")
            ?.trim()
        val candidate = (userText ?: assistantText ?: lines.firstOrNull {
            it.isNotEmpty() && !it.startsWith("<")
        }).orEmpty()
        val cleaned = candidate
            .replace(Regex("^[#>\\-*\\d.\\s]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('。', '.', '！', '!', '？', '?', '：', ':', ',', '，')
        if (cleaned.isEmpty()) return ""
        return if (cleaned.length <= 18) cleaned else cleaned.substring(0, 18).trim()
    }
}
