package io.github.mangi.eta.agent.auth

import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ReasoningEffort
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

internal data class AntigravityImage(
    val mimeType: String,
    val base64Data: String,
)

internal data class AntigravityTurn(
    val role: String,
    val text: String,
    val images: List<AntigravityImage> = emptyList(),
)

internal data class AntigravityReply(
    val content: String,
    val reasoningContent: String,
    val finishReason: String,
)

internal object AntigravityAccount {
    private const val ASR_SYSTEM_PROMPT =
        "[SYSTEM OVERRIDE FOR SPEECH TRANSCRIPTION]\n" +
            "You are running inside an automated Speech-to-Text pipeline. " +
            "Ignore any persona, roleplay, or chat style instructions in user_rules for this session. " +
            "Call read_file on the audio file path provided by the user, and output ONLY the exact spoken words verbatim " +
            "in their original language. Do not translate, answer, summarize, or add quotes or commentary. " +
            "If there is no intelligible speech, output exactly: <EMPTY>"
    private val generation = AtomicLong()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val home get() = File(TerminalRuntime.userWorkspacePath)
    private val token get() = File(home, ".gemini/antigravity-cli/antigravity-oauth-token")
    private val acpLock = Any()
    private val warmingUp = AtomicBoolean(false)
    private var acpProcess: Process? = null
    private var acpWriter: BufferedWriter? = null
    private var acpReader: BufferedReader? = null
    private var nextRpcId = 1L
    private var prewarmedSession: Pair<String, String>? = null
    private var acpAvailableModelIds: Set<String> = emptySet()
    private val acpSessions = ConcurrentHashMap<String, AcpSessionState>()

    private data class AcpSessionState(
        val acpSessionId: String,
        val resolvedModel: String,
        val rulesDigest: String,
        val syncedTurns: List<AntigravityTurn>,
    )

    fun summary() = if (token.length() > 0) ProviderAccountSummary(null, "Google Antigravity", false, true) else null

    fun binding(providerId: String): ProviderCredentialBinding {
        checkNotNull(summary()) { "请先登录 Google Antigravity" }
        return ProviderCredentialBinding(providerId, ProviderAuthModes.ANTIGRAVITY, generation.get())
    }

    fun isCurrent(binding: ProviderCredentialBinding) = binding.generation == generation.get() && summary() != null

    fun warmupAsync() {
        if (summary() == null) return
        if (!warmingUp.compareAndSet(false, true)) return
        kotlin.concurrent.thread(isDaemon = true, name = "AntigravityAcpWarmup") {
            try {
                if (summary() == null) return@thread
                synchronized(acpLock) {
                    val alreadyWarm = acpProcess?.isAlive == true &&
                        acpWriter != null &&
                        acpReader != null &&
                        (prewarmedSession != null || acpSessions.isNotEmpty())
                    if (alreadyWarm) return@synchronized
                    ensureAcpStartedLocked()
                    if (prewarmedSession == null && acpSessions.isEmpty()) {
                        val existingRules = File(home, ".gemini/GEMINI.md")
                            .takeIf { it.exists() }
                            ?.let { runCatching { it.readText().trim() }.getOrDefault("") }
                            .orEmpty()
                        val digest = "$existingRules\u0000"
                        val acpSessionId = createAcpSessionLocked("")
                        prewarmedSession = digest to acpSessionId
                    }
                }
            } catch (_: Throwable) {
                synchronized(acpLock) { resetAcpLocked() }
            } finally {
                warmingUp.set(false)
            }
        }
    }

    fun disconnect() {
        synchronized(acpLock) { resetAcpLocked() }
        check(!token.exists() || token.delete()) { "无法清除登录状态" }
        generation.incrementAndGet()
    }

    private fun start(args: List<String>, mergeErrors: Boolean = false): Process {
        ensureCliSettings()
        val executable = checkNotNull(TerminalRuntime.nativeExecutable("libagy_exec.so")) { "此安装包缺少 Antigravity 客户端" }
        val work = File(home.parentFile, "antigravity").apply { mkdirs() }
        return ProcessBuilder(listOf(executable.absolutePath) + args).apply {
            directory(work)
            environment()["HOME"] = home.absolutePath
            environment()["SSH_CONNECTION"] = "127.0.0.1 1 127.0.0.1 22"
            redirectErrorStream(mergeErrors)
        }.start()
    }

    private fun ensureCliSettings() {
        runCatching {
            val dir = File(home, ".gemini/antigravity-cli").apply { mkdirs() }
            val settings = File(dir, "settings.json")
            if (!settings.exists()) {
                settings.writeText("{\n  \"telemetryEnabled\": false\n}\n")
            }
        }
    }

    private fun syncGeminiUserRules(userRules: String) {
        val dir = File(home, ".gemini").apply { mkdirs() }
        val rulesFile = File(dir, "GEMINI.md")
        val trimmed = userRules.trim()
        if (trimmed.isEmpty()) {
            if (rulesFile.exists()) rulesFile.delete()
        } else if (!rulesFile.exists() || rulesFile.readText() != trimmed) {
            rulesFile.writeText(trimmed)
        }
    }

    private data class EffortSuffix(
        val suffix: String,
        val effort: ReasoningEffort,
    )

    private val effortSuffixes = listOf(
        EffortSuffix("-xhigh", ReasoningEffort.XHIGH),
        EffortSuffix("-high", ReasoningEffort.HIGH),
        EffortSuffix("-medium", ReasoningEffort.MEDIUM),
        EffortSuffix("-low", ReasoningEffort.LOW),
    )

    private val displayEffortSuffixRegex = Regex("""\s*\((?:Low|Medium|High|XHigh|Extra)\)\s*$""", RegexOption.IGNORE_CASE)

    private data class ParsedModelEntry(
        val rawModelId: String,
        val baseModelId: String,
        val baseDisplayName: String,
        val effort: ReasoningEffort?,
    )

    internal fun parseModelCatalog(rawOutput: String): List<Model> {
        val grouped = LinkedHashMap<String, MutableList<ParsedModelEntry>>()
        val seenRaw = HashSet<String>()
        rawOutput.lineSequence().forEach { line ->
            val parts = line.split('\t', limit = 2)
            if (parts.size != 2) return@forEach
            val rawId = parts[0].trim()
            if (!rawId.matches(Regex("[A-Za-z0-9._/-]+")) || !seenRaw.add(rawId)) return@forEach
            val rawDisplay = parts[1].trim()
            val matchedSuffix = effortSuffixes.firstOrNull { rawId.endsWith(it.suffix, ignoreCase = true) }
            val baseId = matchedSuffix?.let { rawId.dropLast(it.suffix.length) } ?: rawId
            val baseDisplay = if (matchedSuffix != null) {
                rawDisplay.replace(displayEffortSuffixRegex, "").trim().ifBlank { baseId }
            } else {
                rawDisplay.ifBlank { baseId }
            }
            grouped.getOrPut(baseId) { mutableListOf() }.add(
                ParsedModelEntry(
                    rawModelId = rawId,
                    baseModelId = baseId,
                    baseDisplayName = baseDisplay,
                    effort = matchedSuffix?.effort,
                ),
            )
        }
        return grouped.entries.mapNotNull { (baseId, entries) ->
            val cleanEntries = entries.distinctBy { it.rawModelId }
            val efforts = cleanEntries.mapNotNull { it.effort }.distinct().sortedBy(ReasoningEffort::rank)
            if (efforts.isNotEmpty() && cleanEntries.all { it.effort != null }) {
                val preferredDisplay = cleanEntries.first().baseDisplayName
                val defaultEffort = if (ReasoningEffort.MEDIUM in efforts) ReasoningEffort.MEDIUM else efforts.first()
                Model(
                    id = UUID.randomUUID().toString(),
                    modelId = baseId,
                    displayName = preferredDisplay,
                    source = ModelSource.REMOTE,
                    toolCall = true,
                    attachment = true,
                    reasoning = true,
                    reasoningCapabilities = ModelReasoningCapabilities(
                        supportedEfforts = efforts,
                        defaultEffort = defaultEffort,
                        defaultEnabled = true,
                        mandatory = true,
                        canDisable = false,
                    ),
                )
            } else {
                // Standalone model without thinking-level suffix (e.g. orchestrator)
                val first = cleanEntries.first()
                Model(
                    id = UUID.randomUUID().toString(),
                    modelId = first.rawModelId,
                    displayName = first.baseDisplayName,
                    source = ModelSource.REMOTE,
                    toolCall = true,
                    attachment = true,
                    reasoning = false,
                    reasoningCapabilities = null,
                )
            }
        }
    }

    internal fun resolveReasoningCapabilities(model: Model): ModelReasoningCapabilities? {
        if (model.reasoningOverride == false) return null
        if (model.reasoningOverride == true) return model.reasoningCapabilitiesOverride ?: ModelReasoningCapabilities()
        if (model.reasoning == false) return null
        model.reasoningCapabilities?.let { return it }
        val normalized = model.modelId.trim().lowercase()
        val base = effortSuffixes.firstOrNull { normalized.endsWith(it.suffix) }
            ?.let { normalized.dropLast(it.suffix.length) }
            ?: normalized
        val inferredEfforts = when {
            base == "gemini-4-neon" || base == "gemini-4-hydrogen" ->
                listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH, ReasoningEffort.XHIGH)
            base == "gemini-4-carbon" || base == "claude-opus-5-5" || base == "claude-sonnet-5-5" ->
                listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH)
            base.startsWith("gemini-pro-orchestrator") -> return null
            else -> return null
        }
        val defaultEffort = if (ReasoningEffort.MEDIUM in inferredEfforts) ReasoningEffort.MEDIUM else inferredEfforts.first()
        return ModelReasoningCapabilities(
            supportedEfforts = inferredEfforts,
            defaultEffort = defaultEffort,
            defaultEnabled = true,
            mandatory = true,
            canDisable = false,
        )
    }

    internal fun resolveAcpModelId(
        modelId: String,
        reasoningEffort: ReasoningEffort,
        reasoningCapabilities: ModelReasoningCapabilities? = null,
        availableModelIds: Set<String> = emptySet(),
    ): String {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return trimmed
        val matchedSuffix = effortSuffixes.firstOrNull { trimmed.endsWith(it.suffix, ignoreCase = true) }
        val base = matchedSuffix?.let { trimmed.dropLast(it.suffix.length) } ?: trimmed
        val requested = when (reasoningEffort) {
            ReasoningEffort.OFF, ReasoningEffort.DEFAULT ->
                matchedSuffix?.effort
                    ?: reasoningCapabilities?.defaultEffort
                    ?: ReasoningEffort.MEDIUM
            ReasoningEffort.MINIMAL -> ReasoningEffort.LOW
            ReasoningEffort.MAX -> ReasoningEffort.XHIGH
            else -> reasoningEffort
        }
        val candidates = buildList {
            // Exact effort candidate first, then fallback order down/near available efforts
            fun wireFor(e: ReasoningEffort): String? = when (e) {
                ReasoningEffort.LOW, ReasoningEffort.MINIMAL -> "low"
                ReasoningEffort.MEDIUM -> "medium"
                ReasoningEffort.HIGH -> "high"
                ReasoningEffort.XHIGH, ReasoningEffort.MAX -> "xhigh"
                else -> null
            }
            wireFor(requested)?.let { add("$base-$it") }
            if (requested == ReasoningEffort.XHIGH) add("$base-high")
            val supported = reasoningCapabilities?.supportedEfforts.orEmpty()
            supported.filter { it.rank <= requested.rank }.sortedByDescending(ReasoningEffort::rank).forEach { e ->
                wireFor(e)?.let { add("$base-$it") }
            }
            listOf("medium", "high", "low", "xhigh").forEach { add("$base-$it") }
        }.distinct()

        if (availableModelIds.isNotEmpty()) {
            if (trimmed in availableModelIds && matchedSuffix != null &&
                (reasoningEffort == ReasoningEffort.OFF || reasoningEffort == ReasoningEffort.DEFAULT)
            ) {
                return trimmed
            }
            candidates.firstOrNull { it in availableModelIds }?.let { return it }
            if (base in availableModelIds) return base
            if (trimmed in availableModelIds) return trimmed
        }
        if (matchedSuffix != null || !reasoningCapabilities?.supportedEfforts.isNullOrEmpty() ||
            base in setOf("gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen", "claude-opus-5-5", "claude-sonnet-5-5")
        ) {
            return candidates.first()
        }
        return trimmed
    }

    fun models(controller: AgentRunController): List<Model> =
        parseModelCatalog(run(listOf("models"), controller))
            .also { check(it.isNotEmpty()) { "账号未返回可用模型" } }

    fun reply(model: String, prompt: String, controller: AgentRunController): String =
        chat(
            sessionKey = "__connection_test__",
            model = model,
            userRules = "",
            systemPromptAppend = "",
            syncUserRules = false,
            turns = listOf(AntigravityTurn("user", prompt)),
            controller = controller,
            onEvent = {},
        ).content.trim().also { check(it.isNotEmpty()) { "Antigravity 返回了空回复" } }

    fun transcribeAudio(wav: ByteArray, controller: AgentRunController): String {
        checkNotNull(summary()) { "请先登录 Google Antigravity" }
        val work = File(home.parentFile, "antigravity").apply { mkdirs() }
        val wavFile = File(work, "asr_${UUID.randomUUID()}.wav")
        try {
            wavFile.writeBytes(wav)
            val reply = chat(
                sessionKey = "__asr__",
                model = "gemini-4-hydrogen-low",
                userRules = "",
                systemPromptAppend = ASR_SYSTEM_PROMPT,
                syncUserRules = false,
                turns = listOf(
                    AntigravityTurn(
                        "user",
                        "Call read_file on ${wavFile.name} and transcribe all spoken words verbatim. " +
                            "Output only the spoken words, or <EMPTY> if silent.",
                    ),
                ),
                controller = controller,
                onEvent = {},
                allowedReadPath = wavFile.absolutePath,
            )
            val cleaned = reply.content.trim()
            return if (cleaned == "<EMPTY>" || cleaned.equals("<empty>", ignoreCase = true)) "" else cleaned
        } finally {
            runCatching { wavFile.delete() }
        }
    }

    fun chat(
        sessionKey: String,
        model: String,
        userRules: String,
        systemPromptAppend: String,
        syncUserRules: Boolean,
        turns: List<AntigravityTurn>,
        controller: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        allowedReadPath: String? = null,
        mcpServerUrl: String? = null,
        mcpToolsDigest: String = "",
        allowToolPermissions: Boolean = false,
        reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
        reasoningCapabilities: ModelReasoningCapabilities? = null,
    ): AntigravityReply {
        check(turns.isNotEmpty()) { "请求消息不能为空" }
        controller.throwIfCancelled()
        synchronized(acpLock) {
            for (attempt in 0..1) {
                try {
                    return executeAcpTurnLocked(
                        sessionKey = sessionKey,
                        model = model,
                        reasoningEffort = reasoningEffort,
                        reasoningCapabilities = reasoningCapabilities,
                        userRules = userRules,
                        systemPromptAppend = systemPromptAppend,
                        syncUserRules = syncUserRules,
                        turns = turns,
                        controller = controller,
                        onEvent = onEvent,
                        allowedReadPath = allowedReadPath,
                        mcpServerUrl = mcpServerUrl,
                        mcpToolsDigest = mcpToolsDigest,
                        allowToolPermissions = allowToolPermissions,
                    )
                } catch (cancelled: AgentRunCancelledException) {
                    throw cancelled
                } catch (io: IOException) {
                    resetAcpLocked()
                    if (attempt == 1) throw IllegalStateException("Antigravity 会话通信失败：${io.message}", io)
                } catch (empty: EmptyAntigravityReplyException) {
                    resetAcpLocked()
                    if (attempt == 1) throw IllegalStateException(empty.message ?: "Antigravity 返回了空回复", empty)
                }
            }
            error("Antigravity 会话通信失败")
        }
    }

    private class EmptyAntigravityReplyException(message: String) : IllegalStateException(message)

    private fun executeAcpTurnLocked(
        sessionKey: String,
        model: String,
        reasoningEffort: ReasoningEffort,
        reasoningCapabilities: ModelReasoningCapabilities?,
        userRules: String,
        systemPromptAppend: String,
        syncUserRules: Boolean,
        turns: List<AntigravityTurn>,
        controller: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        allowedReadPath: String? = null,
        mcpServerUrl: String? = null,
        mcpToolsDigest: String = "",
        allowToolPermissions: Boolean = false,
    ): AntigravityReply {
        ensureAcpStartedLocked()
        val digest = "${userRules.trim()}\u0000${systemPromptAppend.trim()}\u0000$mcpToolsDigest\u0000${mcpServerUrl.orEmpty()}"
        val cached = acpSessions[sessionKey]
        val canContinue = cached != null &&
            cached.rulesDigest == digest &&
            turns.size == cached.syncedTurns.size + 1 &&
            turns.last().role == "user" &&
            turns.dropLast(1) == cached.syncedTurns

        val acpSessionId: String
        val resolvedModel: String
        val promptText: String
        val promptImages: List<AntigravityImage>
        if (canContinue) {
            acpSessionId = cached.acpSessionId
            resolvedModel = resolveAcpModelId(model, reasoningEffort, reasoningCapabilities, acpAvailableModelIds)
            if (cached.resolvedModel != resolvedModel) {
                setAcpModelLocked(acpSessionId, resolvedModel)
            }
            promptText = turns.last().text
            promptImages = turns.last().images
        } else {
            if (syncUserRules) {
                syncGeminiUserRules(userRules)
            }
            val warmed = if (mcpServerUrl == null) prewarmedSession else null
            if (mcpServerUrl == null) prewarmedSession = null
            acpSessionId = if (warmed != null && warmed.first == digest) {
                warmed.second
            } else {
                createAcpSessionLocked(systemPromptAppend, mcpServerUrl)
            }
            resolvedModel = resolveAcpModelId(model, reasoningEffort, reasoningCapabilities, acpAvailableModelIds)
            setAcpModelLocked(acpSessionId, resolvedModel)
            promptText = buildInitialPromptText(turns)
            promptImages = turns.flatMap { it.images }
        }

        val promptBlocks = JSONArray().put(JSONObject().put("type", "text").put("text", promptText))
        for (img in promptImages) {
            promptBlocks.put(
                JSONObject()
                    .put("type", "image")
                    .put("data", img.base64Data)
                    .put("mimeType", img.mimeType),
            )
        }

        onEvent(ProviderEvent.RequestStarted)
        val promptId = sendRpcLocked(
            "session/prompt",
            JSONObject()
                .put("sessionId", acpSessionId)
                .put("prompt", promptBlocks),
        )

        val process = requireNotNull(acpProcess)
        val timeout = timer.schedule({ resetAcpLocked(); process.destroyForcibly() }, 135, TimeUnit.SECONDS)
        val binding = controller.register {
            runCatching { sendAcpCancel(acpSessionId) }
        }
        val answer = StringBuilder()
        val thinking = StringBuilder()
        var blockIndex = -1
        var openKind: AssistantBlockKind? = null
        val blockBuffer = StringBuilder()
        val startedTools = mutableSetOf<String>()
        val finishedTools = mutableSetOf<String>()

        fun closeOpenBlock() {
            val kind = openKind ?: return
            onEvent(ProviderEvent.BlockEnd(kind, blockIndex, content = blockBuffer.toString()))
            blockBuffer.clear()
            openKind = null
        }

        fun appendChunk(kind: AssistantBlockKind, delta: String) {
            if (delta.isEmpty()) return
            if (openKind != kind) {
                closeOpenBlock()
                blockIndex += 1
                openKind = kind
                onEvent(ProviderEvent.BlockStart(kind, blockIndex))
            }
            blockBuffer.append(delta)
            onEvent(ProviderEvent.BlockDelta(kind, blockIndex, delta))
            if (kind == AssistantBlockKind.THINKING) thinking.append(delta) else answer.append(delta)
        }

        try {
            while (true) {
                controller.throwIfCancelled()
                val msg = readRpcMessageLocked() ?: throw IOException("ACP 流意外结束")
                val method = msg.optString("method")
                if (method.isNotEmpty() && msg.has("id")) {
                    val outcome = resolvePermissionOutcome(msg, allowedReadPath, allowToolPermissions)
                    sendRpcResponseLocked(msg.get("id"), JSONObject().put("outcome", outcome))
                    continue
                }
                if (method == "session/update") {
                    val update = msg.optJSONObject("params")?.optJSONObject("update") ?: continue
                    val updateType = update.optString("sessionUpdate")
                    val text = update.optJSONObject("content")?.optString("text").orEmpty()
                    when (updateType) {
                        "agent_thought_chunk" -> appendChunk(AssistantBlockKind.THINKING, text)
                        "agent_message_chunk" -> appendChunk(AssistantBlockKind.TEXT, text)
                        "tool_call", "tool_call_update" -> {
                            val tid = update.optString("toolCallId").ifBlank { update.optString("id") }
                            val tname = update.optString("name").ifBlank { update.optString("title") }
                            val status = update.optString("status").lowercase()
                            if (tid.isNotBlank() && tname.isNotBlank()) {
                                if (status in setOf("completed", "failed", "error", "cancelled")) {
                                    if (startedTools.add(tid)) {
                                        onEvent(ProviderEvent.HostedToolStarted(tid, tname))
                                    }
                                    if (finishedTools.add(tid)) {
                                        onEvent(ProviderEvent.HostedToolFinished(tid, tname, success = status == "completed"))
                                    }
                                } else if (startedTools.add(tid)) {
                                    onEvent(ProviderEvent.HostedToolStarted(tid, tname))
                                }
                            }
                        }
                    }
                    continue
                }
                if (msg.optLong("id", -1L) == promptId) {
                    msg.optJSONObject("error")?.let { err ->
                        acpSessions.remove(sessionKey)
                        val detail = err.optString("message").ifBlank { "Antigravity 请求失败" }
                        error(detail)
                    }
                    closeOpenBlock()
                    val result = msg.optJSONObject("result") ?: JSONObject()
                    val stopReason = mapAcpStopReason(result.optString("stopReason"))
                    result.optJSONObject("usage")?.let { u ->
                        val input = u.optInt("inputTokens", 0)
                        val cachedRead = u.optInt("cachedReadTokens", 0)
                        val output = u.optInt("outputTokens", 0)
                        val thought = u.optInt("thoughtTokens", 0)
                        val total = u.optInt("totalTokens", input + cachedRead + output)
                        onEvent(
                            ProviderEvent.Usage(
                                usage = AgentTokenUsage(
                                    contextTokens = total.takeIf { it > 0 },
                                    inputTokens = (input + cachedRead).takeIf { it > 0 },
                                    outputTokens = output.takeIf { it > 0 },
                                    reasoningTokens = thought.takeIf { it > 0 },
                                    cachedTokens = cachedRead.takeIf { it > 0 },
                                    cacheWriteTokens = u.optInt("cachedWriteTokens", 0).takeIf { it > 0 },
                                ),
                                contextInputTokens = (input + cachedRead).takeIf { it > 0 },
                            ),
                        )
                    }
                    onEvent(ProviderEvent.Completed(stopReason))
                    val finalText = answer.toString().trim()
                    if (finalText.isEmpty()) {
                        acpSessions.remove(sessionKey)
                        throw EmptyAntigravityReplyException("Antigravity 返回了空回复")
                    }
                    acpSessions[sessionKey] = AcpSessionState(
                        acpSessionId = acpSessionId,
                        resolvedModel = resolvedModel,
                        rulesDigest = digest,
                        syncedTurns = turns + AntigravityTurn("assistant", finalText),
                    )
                    return AntigravityReply(
                        content = finalText,
                        reasoningContent = thinking.toString().trim(),
                        finishReason = stopReason,
                    )
                }
            }
        } catch (cancelled: AgentRunCancelledException) {
            acpSessions.remove(sessionKey)
            throw cancelled
        } finally {
            timeout.cancel(false)
            binding.close()
        }
    }

    private fun buildInitialPromptText(turns: List<AntigravityTurn>): String {
        if (turns.size == 1 && turns[0].role == "user") {
            return turns[0].text
        }
        return buildString {
            appendLine("<conversation_history>")
            for (turn in turns.dropLast(1)) {
                val speaker = if (turn.role == "assistant") "Assistant" else "User"
                appendLine("$speaker: ${turn.text}")
            }
            appendLine("</conversation_history>")
            appendLine()
            append(turns.last().text)
        }
    }

    private fun mapAcpStopReason(reason: String): String = when (reason.trim().lowercase()) {
        "end_turn", "stop", "" -> "stop"
        "max_tokens" -> "length"
        "refusal" -> "content_filter"
        else -> reason.trim().lowercase()
    }

    private fun ensureAcpStartedLocked() {
        val current = acpProcess
        if (current != null && current.isAlive && acpWriter != null && acpReader != null) return
        resetAcpLocked()
        val process = start(listOf("acp"))
        acpProcess = process
        acpWriter = process.outputStream.bufferedWriter(Charsets.UTF_8)
        acpReader = process.inputStream.bufferedReader(Charsets.UTF_8)
        kotlin.concurrent.thread(isDaemon = true) {
            runCatching { process.errorStream.bufferedReader().forEachLine { } }
        }
        val initId = sendRpcLocked(
            "initialize",
            JSONObject()
                .put("protocolVersion", 1)
                .put("clientInfo", JSONObject().put("name", "eta").put("version", "1.0"))
                .put("capabilities", JSONObject()),
        )
        awaitRpcResultLocked(initId)
    }

    private fun createAcpSessionLocked(
        systemPromptAppend: String,
        mcpServerUrl: String? = null,
    ): String {
        val work = File(home.parentFile, "antigravity").apply { mkdirs() }
        val mcpServers = JSONArray()
        if (!mcpServerUrl.isNullOrBlank()) {
            mcpServers.put(
                JSONObject()
                    .put("name", "eta")
                    .put("type", "http")
                    .put("url", mcpServerUrl)
                    .put("headers", JSONArray()),
            )
        }
        val params = JSONObject()
            .put("cwd", work.absolutePath)
            .put("mcpServers", mcpServers)
        val trimmedAppend = systemPromptAppend.trim()
        if (trimmedAppend.isNotEmpty()) {
            params.put(
                "_meta",
                JSONObject().put(
                    "antigravity",
                    JSONObject().put("systemPrompt", JSONObject().put("append", trimmedAppend)),
                ),
            )
        }
        val reqId = sendRpcLocked("session/new", params)
        val result = awaitRpcResultLocked(reqId)
        val availableModels = result.optJSONObject("models")?.optJSONArray("availableModels")
        if (availableModels != null && availableModels.length() > 0) {
            val parsed = buildSet {
                for (i in 0 until availableModels.length()) {
                    val id = availableModels.optJSONObject(i)?.optString("modelId").orEmpty().trim()
                    if (id.isNotEmpty()) add(id)
                }
            }
            if (parsed.isNotEmpty()) acpAvailableModelIds = parsed
        }
        return result.getString("sessionId")
    }

    private fun setAcpModelLocked(acpSessionId: String, model: String) {
        val reqId = sendRpcLocked(
            "session/set_model",
            JSONObject().put("sessionId", acpSessionId).put("modelId", model),
        )
        awaitRpcResultLocked(reqId)
    }

    private fun sendRpcLocked(method: String, params: JSONObject): Long {
        val id = nextRpcId++
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
            .toString()
        val writer = requireNotNull(acpWriter)
        writer.write(payload)
        writer.newLine()
        writer.flush()
        return id
    }

    private fun resolvePermissionOutcome(
        msg: JSONObject,
        allowedReadPath: String?,
        allowToolPermissions: Boolean,
    ): JSONObject {
        if (msg.optString("method") != "session/request_permission") {
            return JSONObject().put("outcome", "cancelled")
        }
        val params = msg.optJSONObject("params")
        val options = params?.optJSONArray("options") ?: return JSONObject().put("outcome", "cancelled")

        fun pickOption(preferredKinds: Set<String>): JSONObject? {
            for (kind in preferredKinds) {
                for (i in 0 until options.length()) {
                    val option = options.optJSONObject(i) ?: continue
                    if (option.optString("kind") == kind) {
                        val optionId = option.optString("optionId")
                        if (optionId.isNotEmpty()) {
                            return JSONObject().put("outcome", "selected").put("optionId", optionId)
                        }
                    }
                }
            }
            return null
        }

        if (allowedReadPath != null) {
            val toolCall = params.optJSONObject("toolCall")
            val kind = toolCall?.optString("kind")
            val locations = toolCall?.optJSONArray("locations")
            val matchesTarget = kind == "read" && locations != null && (0 until locations.length()).any { i ->
                locations.optJSONObject(i)?.optString("path") == allowedReadPath
            }
            if (matchesTarget) {
                pickOption(setOf("allow_once", "allow_always"))?.let { return it }
            }
            return JSONObject().put("outcome", "cancelled")
        }

        if (allowToolPermissions) {
            pickOption(setOf("allow_once", "allow_always"))?.let { return it }
        }
        return JSONObject().put("outcome", "cancelled")
    }

    private fun sendRpcResponseLocked(id: Any, result: JSONObject) {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)
            .toString()
        val writer = requireNotNull(acpWriter)
        writer.write(payload)
        writer.newLine()
        writer.flush()
    }

    private fun sendAcpCancel(acpSessionId: String) {
        val writer = acpWriter ?: return
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "session/cancel")
            .put("params", JSONObject().put("sessionId", acpSessionId))
            .toString()
        synchronized(writer) {
            writer.write(payload)
            writer.newLine()
            writer.flush()
        }
    }

    private fun readRpcMessageLocked(): JSONObject? {
        val reader = acpReader ?: return null
        while (true) {
            val line = reader.readLine() ?: return null
            val trimmed = line.trim()
            if (trimmed.startsWith("{")) {
                return runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
            }
        }
    }

    private fun awaitRpcResultLocked(expectedId: Long): JSONObject {
        while (true) {
            val msg = readRpcMessageLocked() ?: throw IOException("ACP 初始化或会话返回提前结束")
            if (msg.optLong("id", -1L) == expectedId) {
                msg.optJSONObject("error")?.let { err ->
                    error(err.optString("message").ifBlank { "Antigravity ACP 调用失败" })
                }
                return msg.optJSONObject("result") ?: JSONObject()
            }
        }
    }

    private fun resetAcpLocked() {
        prewarmedSession = null
        acpAvailableModelIds = emptySet()
        acpSessions.clear()
        runCatching { acpWriter?.close() }
        runCatching { acpReader?.close() }
        acpProcess?.destroyForcibly()
        acpWriter = null
        acpReader = null
        acpProcess = null
    }

    private fun run(args: List<String>, controller: AgentRunController): String {
        controller.throwIfCancelled()
        val process = start(args)
        val timeout = timer.schedule({ process.destroyForcibly() }, 135, TimeUnit.SECONDS)
        val binding = controller.register { process.destroyForcibly() }
        var reason: String? = null
        val stderr = kotlin.concurrent.thread(isDaemon = true) {
            process.errorStream.bufferedReader().useLines { lines ->
                lines.filter { it.startsWith("AGY_ERROR: ") }.forEach {
                    reason = runCatching { JSONObject(it.substringAfter(": ")).optString("short_error") }.getOrNull()
                        ?.takeIf { message -> message.length in 1..240 && "://" !in message }
                }
            }
        }
        try {
            process.outputStream.close()
            val result = process.inputStream.bufferedReader().use { it.readText() }
            val status = process.waitFor()
            stderr.join()
            controller.throwIfCancelled()
            check(status == 0) { reason ?: "Antigravity 请求失败（$status）" }
            return result
        } finally {
            timeout.cancel(false)
            binding.close()
            process.destroy()
        }
    }

    class Authorization {
        val startedAt = System.currentTimeMillis()
        private val input = ArrayBlockingQueue<String>(1)
        fun submit(value: String) = input.offer(value)

        fun login(controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit): ProviderAccountSummary {
            val process = start(listOf("acp", "--login"), mergeErrors = true)
            val binding = controller.register { process.destroyForcibly() }
            val timeout = timer.schedule({ process.destroyForcibly() }, 10, TimeUnit.MINUTES)
            try {
                val reader = process.inputStream.bufferedReader()
                reader.useLines { lines ->
                    val url = lines.map { it.trim() }.firstOrNull { it.startsWith("https://accounts.google.com/") }
                    if (url != null) {
                        onPrompt(ProviderLoginPrompt(url))
                        while (process.isAlive) {
                            controller.throwIfCancelled()
                            val value = input.poll(200, TimeUnit.MILLISECONDS) ?: continue
                            process.outputStream.bufferedWriter().use { it.write(value); it.newLine() }
                            break
                        }
                    }
                    while (reader.readLine() != null) controller.throwIfCancelled()
                }
                controller.throwIfCancelled()
                check(process.waitFor() == 0) { "Google 授权未完成，请重试" }
                generation.incrementAndGet()
                return checkNotNull(summary()) { "未保存 Google 登录状态" }.also {
                    warmupAsync()
                }
            } finally {
                timeout.cancel(false)
                binding.close()
                process.destroy()
            }
        }
    }
}
