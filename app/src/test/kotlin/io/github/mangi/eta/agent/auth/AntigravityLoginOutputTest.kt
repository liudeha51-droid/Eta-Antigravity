package io.github.mangi.eta.agent.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AntigravityLoginOutputTest {
    @Test
    fun assemblesGoogleAuthorizationUrlAcrossOutputChunks() {
        val output = AntigravityLoginOutput()
        output.append("Open this link:\r\n  \u001b[32mhttps://accounts.google".toByteArray())
        assertNull(output.authorizationUrl.value)
        output.append(".com/o/oauth2/auth?state=fixture%2B123\u001b[0m\r\n".toByteArray())
        assertEquals(
            "https://accounts.google.com/o/oauth2/auth?state=fixture%2B123",
            output.authorizationUrl.value,
        )
        output.reset()
        assertNull(output.authorizationUrl.value)
    }

    @Test
    fun ignoresSetupUrlsAndOtherHosts() {
        val output = AntigravityLoginOutput()
        output.append("https://antigravity.google/cli/install.sh\r\n".toByteArray())
        output.append("https://accounts.google.com.other.example/o/oauth2/auth?state=fixture\r\n".toByteArray())
        assertNull(output.authorizationUrl.value)
    }

    @Test
    fun collapsesThinkingVariantsIntoSingleBaseModelWithReasoningEfforts() {
        val raw = """
            gemini-4-neon-high	Gemini 4 Neon (High)
            gemini-4-neon-xhigh	Gemini 4 Neon (XHigh)
            gemini-4-neon-medium	Gemini 4 Neon (Medium)
            gemini-4-neon-low	Gemini 4 Neon (Low)
            gemini-4-carbon-medium	Gemini 4 Carbon (Medium)
            gemini-4-carbon-high	Gemini 4 Carbon (High)
            gemini-4-carbon-low	Gemini 4 Carbon (Low)
            gemini-pro-orchestrator-neon	Orchestrator (Neon)
            claude-opus-5-5-low	Claude Opus 5.5 (Low)
            claude-opus-5-5-medium	Claude Opus 5.5 (Medium)
            claude-opus-5-5-high	Claude Opus 5.5 (High)
        """.trimIndent()
        val parsed = AntigravityAccount.parseModelCatalog(raw)
        assertEquals(
            listOf("gemini-4-neon", "gemini-4-carbon", "gemini-pro-orchestrator-neon", "claude-opus-5-5"),
            parsed.map { it.modelId },
        )
        assertEquals("Gemini 4 Neon", parsed[0].displayName)
        assertEquals(
            listOf(
                io.github.mangi.eta.data.model.ReasoningEffort.LOW,
                io.github.mangi.eta.data.model.ReasoningEffort.MEDIUM,
                io.github.mangi.eta.data.model.ReasoningEffort.HIGH,
                io.github.mangi.eta.data.model.ReasoningEffort.XHIGH,
            ),
            parsed[0].reasoningCapabilities?.supportedEfforts,
        )
        assertEquals("Orchestrator (Neon)", parsed[2].displayName)
        assertNull(parsed[2].reasoningCapabilities)
    }

    @Test
    fun resolvesBaseModelAndReasoningEffortToConcreteAcpModelId() {
        val available = setOf(
            "gemini-4-neon-low",
            "gemini-4-neon-medium",
            "gemini-4-neon-high",
            "gemini-4-neon-xhigh",
            "gemini-4-carbon-low",
            "gemini-4-carbon-medium",
            "gemini-4-carbon-high",
            "gemini-pro-orchestrator-neon",
        )
        assertEquals(
            "gemini-4-neon-xhigh",
            AntigravityAccount.resolveAcpModelId(
                "gemini-4-neon",
                io.github.mangi.eta.data.model.ReasoningEffort.XHIGH,
                availableModelIds = available,
            ),
        )
        assertEquals(
            "gemini-4-carbon-high",
            AntigravityAccount.resolveAcpModelId(
                "gemini-4-carbon",
                io.github.mangi.eta.data.model.ReasoningEffort.XHIGH,
                availableModelIds = available,
            ),
        )
        assertEquals(
            "gemini-4-neon-medium",
            AntigravityAccount.resolveAcpModelId(
                "gemini-4-neon",
                io.github.mangi.eta.data.model.ReasoningEffort.DEFAULT,
                availableModelIds = available,
            ),
        )
        assertEquals(
            "gemini-pro-orchestrator-neon",
            AntigravityAccount.resolveAcpModelId(
                "gemini-pro-orchestrator-neon",
                io.github.mangi.eta.data.model.ReasoningEffort.HIGH,
                availableModelIds = available,
            ),
        )
    }

    @Test
    fun compactsMcpToolSchemaWhilePreservingStructure() {
        val raw = org.json.JSONObject()
            .put("type", "object")
            .put(
                "properties",
                org.json.JSONObject()
                    .put(
                        "command",
                        org.json.JSONObject()
                            .put("type", "string")
                            .put("description", "A very long explanation repeated for every single shell parameter in Android or Linux environment."),
                    ),
            )
            .put("required", org.json.JSONArray().put("command"))
        val compacted = AntigravityAcpMcpBridge.compactSchema(raw)
        val desc = compacted.getJSONObject("properties").getJSONObject("command").getString("description")
        org.junit.Assert.assertTrue(desc.length <= 40)
        org.junit.Assert.assertTrue(desc.endsWith("…"))
        assertEquals("command", compacted.getJSONArray("required").getString(0))
    }
}
