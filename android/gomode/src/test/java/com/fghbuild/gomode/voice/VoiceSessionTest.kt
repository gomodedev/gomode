// Unit tests for Go Mode voice session diagnostics and service URL resolution.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.SpeechStageLocation.DEVICE
import com.fghbuild.gomode.data.SpeechStageLocation.GATEWAY
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.service.QUERY_TOOL
import com.fghbuild.gomode.service.credentialedHTTPClient
import com.fghbuild.gomode.service.serviceCatalogTools
import com.fghbuild.mcp.sdk.v1.ToolAnnotations
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import com.fghbuild.voicegateway.sdk.v3.ApiClient
import com.fghbuild.voicegateway.sdk.v3.ICEServer
import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.PeerDataChannel
import com.fghbuild.voicegateway.sdk.v3.PeerPlan
import com.fghbuild.voicegateway.sdk.v3.PeerRemote
import com.fghbuild.voicegateway.sdk.v3.SessionSetup
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.PeerConnection.BundlePolicy
import org.webrtc.PeerConnection.IceTransportsType

class VoiceSessionTest {
    @Test
    fun `rtcConfiguration applies TURN credentials and the relay-only policy`() {
        val plan =
            PeerPlan(
                kind = MessageKind.PeerPlan,
                id = "p1",
                remote = PeerRemote.Provider,
                iceServers = listOf(ICEServer(listOf("turn:a?transport=udp", "turns:a"), "user", "secret")),
                relayOnly = true,
            )
        val relayed = rtcConfiguration(plan)
        val server = relayed.iceServers.single()
        assertEquals(listOf("turn:a?transport=udp", "turns:a"), server.urls)
        assertEquals("user" to "secret", server.username to server.password)
        assertEquals(IceTransportsType.RELAY, relayed.iceTransportsType)
        assertEquals(BundlePolicy.MAXBUNDLE, relayed.bundlePolicy)

        val host = rtcConfiguration(PeerPlan(MessageKind.PeerPlan, "p2", PeerRemote.Gateway))
        assertEquals(0, host.iceServers.size)
        assertEquals(IceTransportsType.ALL, host.iceTransportsType)
        assertEquals(BundlePolicy.BALANCED, host.bundlePolicy)
    }

    @Test
    fun `dataChannelInit applies the planned negotiation and delivery`() {
        val lossy = dataChannelInit(PeerDataChannel("lossy", negotiatedID = 0, unordered = true, maxRetransmits = 0))
        assertTrue(lossy.negotiated)
        assertEquals(0, lossy.id)
        assertFalse(lossy.ordered)
        assertEquals(0, lossy.maxRetransmits)

        val inBand = dataChannelInit(PeerDataChannel("events"))
        assertFalse(inBand.negotiated)
        assertTrue(inBand.ordered)
        assertEquals(-1, inBand.maxRetransmits)
    }

    @Test
    fun endingAClientTurnFinalizesItsTextAndKeepsOnlyADeviceRecognitionDraftRevisable() {
        val transcript =
            listOf(
                TranscriptEntry(TranscriptSpeaker.USER, "How is it?"),
                TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Ready."),
                TranscriptEntry(TranscriptSpeaker.USER, "Wai"),
            )
        assertEquals(listOf(true, true, false), transcript.withFinalTurnText(keepUserDraft = true).map { it.final })
        assertEquals(listOf(true, true, true), transcript.withFinalTurnText(keepUserDraft = false).map { it.final })
    }

    @Test
    fun gatewayClientDoesNotForwardCookieAcrossRedirects() =
        runBlocking {
            val service = MockWebServer()
            val other = MockWebServer()
            service.start()
            other.start()
            try {
                service.enqueue(
                    MockResponse()
                        .setResponseCode(307)
                        .setHeader("Location", other.url("/stolen")),
                )
                other.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
                val client = ApiClient(service.url("/").toString(), httpClient = credentialedHTTPClient)

                assertTrue(
                    runCatching {
                        client.voiceChoices(headers = mapOf("Cookie" to "session=secret"))
                    }.isFailure,
                )

                assertEquals("session=secret", service.takeRequest().getHeader("Cookie"))
                // The call has failed, so any request it made has reached its server.
                assertEquals(0, other.requestCount)
            } finally {
                service.shutdown()
                other.shutdown()
            }
        }

    @Test
    fun voiceToolDeclarationsPreserveNativeAndServiceCommands() {
        val tools =
            voiceToolDeclarations(
                nativeVoiceTools(SettingsState(), emptyList(), readNotifications = false) +
                    ToolDescriptor(name = "tasks_list", description = "List tasks", inputSchema = null),
            )

        assertEquals(listOf("hang_up", "mute", "tasks_list"), tools.map { it.name })
        assertTrue(tools.first().description.contains("End the current voice conversation"))
        assertTrue(
            tools.all {
                requireNotNull(it.parameters)
                    .jsonObject["type"]
                    ?.jsonPrimitive
                    ?.content == "object"
            },
        )
    }

    @Test
    fun voiceToolDeclarationsMarkOnlyReadOnlyToolsReadOnlyAndAsync() {
        val tools =
            voiceToolDeclarations(
                serviceCatalogTools(query = true) +
                    nativeVoiceTools(SettingsState(), emptyList(), readNotifications = true) +
                    listOf(
                        ToolDescriptor(
                            name = "lookup",
                            inputSchema = null,
                            annotations = ToolAnnotations(readOnlyHint = true),
                        ),
                        ToolDescriptor(
                            name = "write",
                            inputSchema = null,
                            annotations = ToolAnnotations(readOnlyHint = false, idempotentHint = true),
                        ),
                        ToolDescriptor(name = "plain", inputSchema = null),
                    ),
            )

        // query_service_tool dispatches only read-only MCP tools; dispatch_service_tool stays sync for all.
        val readOnly = listOf(QUERY_TOOL, "lookup")
        assertEquals(readOnly, tools.filter { it.readOnly == true && it.async == true }.map { it.name })
        assertTrue(tools.filter { it.name !in readOnly }.all { it.readOnly == null && it.async == null })
        // The local model holds its reply for every call, so its sessions have no query_service_tool.
        assertTrue(serviceCatalogTools(query = false).none { it.name == QUERY_TOOL })
    }

    @Test
    fun sessionSetupPreservesServerInstructionsForGatewayPolicy() {
        val setup =
            gatewaySessionSetup(
                tools = emptyList(),
                systemInstruction = "system prompt",
                serviceContextText = "Current service items:\n- Build (running)",
                languageTag = "en-US",
                conversationID = "conversation",
            )
        val instruction = requireNotNull(setup.context.systemInstruction)

        assertEquals("system prompt", instruction)
        assertEquals("en-US", setup.voice.language)
        assertEquals("Current service items:\n- Build (running)", setup.context.text)
    }

    @Test
    fun sessionSetupLeavesCommonPolicyToGatewayWithoutServerInstructions() {
        val setup =
            gatewaySessionSetup(
                tools = emptyList(),
                systemInstruction = "",
                serviceContextText = "",
                languageTag = "en-US",
                conversationID = "conversation",
            )
        assertNull(setup.context.systemInstruction)
        assertNull(setup.context.text)
    }

    @Test
    fun sessionSetupSerializesSelectedVoiceAndOmitsProviderDefault() {
        val selected =
            gatewaySessionSetup(
                emptyList(),
                "",
                "",
                "fr-CA",
                "conversation",
                includeReasoning = true,
                voice = selection(voice = "Kore"),
            )
        val payload = Json.parseToJsonElement(Json.encodeToString(SessionSetup.serializer(), selected)).jsonObject
        assertEquals("true", payload.getValue("includeReasoning").jsonPrimitive.content)
        assertEquals(
            "Kore",
            payload
                .getValue("voice")
                .jsonObject
                .getValue("name")
                .jsonPrimitive.content,
        )
        assertEquals("fr-CA", selected.voice.language)
        val providerDefault = gatewaySessionSetup(emptyList(), "", "", "en-US", "conversation", voice = selection())
        val defaultPayload = Json.parseToJsonElement(Json.encodeToString(SessionSetup.serializer(), providerDefault))
        assertFalse(defaultPayload.jsonObject.containsKey("includeReasoning"))
        assertFalse(
            defaultPayload.jsonObject
                .getValue("voice")
                .jsonObject
                .containsKey("name"),
        )
    }

    // The gateway rejects a model ID for a client-owned stage, so each frame names only gateway models.
    @Test
    fun webRtcSessionSetupNamesStageOwnersAndOnlyGatewayModels() {
        val cases =
            listOf(
                selection(GATEWAY, DEVICE, recognitionModelID = "asr") to
                    """{"input":"gateway","output":"client"}|asr|""",
                selection(DEVICE, GATEWAY, synthesisModelID = "tts") to
                    """{"input":"client","output":"gateway"}||tts""",
                selection(GATEWAY, GATEWAY, "asr", "tts") to """{"input":"gateway","output":"gateway"}|asr|tts""",
                selection(GATEWAY, GATEWAY) to """{"input":"gateway","output":"gateway"}||""",
            )
        for ((voice, expected) in cases) {
            val payload =
                Json
                    .parseToJsonElement(
                        Json.encodeToString(
                            SessionSetup.serializer(),
                            gatewaySessionSetup(emptyList(), "", "", "en-US", "conversation", voice = voice),
                        ),
                    ).jsonObject
            val actual =
                listOf(
                    payload.getValue("speech").toString(),
                    payload["recognitionModelID"]?.jsonPrimitive?.content.orEmpty(),
                    payload["synthesisModelID"]?.jsonPrimitive?.content.orEmpty(),
                ).joinToString("|")
            assertEquals(voice.toString(), expected, actual)
        }
        // Text sessions leave both stages to the client by transport default.
        val text =
            Json.encodeToString(
                SessionSetup.serializer(),
                gatewaySessionSetup(emptyList(), "", "", "en-US", "conversation"),
            )
        val textPayload = Json.parseToJsonElement(text).jsonObject
        assertFalse(listOf("speech", "recognitionModelID", "synthesisModelID").any(textPayload::containsKey))
    }

    private fun selection(
        recognition: SpeechStageLocation = GATEWAY,
        speech: SpeechStageLocation = GATEWAY,
        recognitionModelID: String? = null,
        synthesisModelID: String? = null,
        voice: String = "",
    ) = GatewayVoiceSelection(
        "https://gateway.example",
        "choice",
        voice,
        recognition,
        speech,
        recognitionModelID,
        synthesisModelID,
    )

    @Test
    fun sessionSetupSendsSelectedLanguage() {
        val setup = gatewaySessionSetup(emptyList(), "", "", "fr-CA", "conversation")
        assertEquals("fr-CA", setup.voice.language)
    }

    @Test
    fun usableICECandidateAcceptsLANAndTailscaleIPv4UDP() {
        assertTrue(isUsableICECandidate("candidate:1 1 udp 2130706431 192.168.1.64 57033 typ host"))
        assertTrue(isUsableICECandidate("candidate:2 1 udp 2121998079 100.99.136.28 57469 typ host"))
    }

    @Test
    fun usableICECandidateRejectsLinkLocalIPv4AndNonUDPCandidates() {
        assertTrue(!isUsableICECandidate("candidate:1 1 udp 2122260223 169.254.58.144 58981 typ host"))
        assertTrue(!isUsableICECandidate("candidate:2 1 tcp 1518149375 192.168.1.64 9 typ host tcptype active"))
    }

    @Test
    fun describeICECandidateReportsProtocolTypeAndFamilyWithoutAddress() {
        assertEquals(
            "udp host ipv4 usable=true",
            describeICECandidate("candidate:1 1 udp 2130706431 192.168.1.64 57033 typ host"),
        )
        assertEquals(
            "udp host mdns usable=false",
            describeICECandidate("candidate:2 1 udp 2130706431 0f1e2d3c.local 57033 typ host"),
        )
        assertEquals(
            "udp host ipv4-link-local usable=false",
            describeICECandidate("candidate:3 1 udp 2122260223 169.254.58.144 58981 typ host"),
        )
        assertEquals(
            "udp srflx ipv6 usable=false",
            describeICECandidate("candidate:4 1 udp 1686052607 2001:db8::1 9 typ srflx raddr :: rport 0"),
        )
    }

    @Test
    fun recoveryDelayGivesDisconnectedIceAGraceAndRecoversFailedIceImmediately() {
        assertEquals(5_000L, recoveryDelayMs(org.webrtc.PeerConnection.IceConnectionState.DISCONNECTED))
        assertEquals(0L, recoveryDelayMs(org.webrtc.PeerConnection.IceConnectionState.FAILED))
    }

    @Test
    fun recoveryContextPreservesFinalTranscriptAndBoundsMessage() {
        val context =
            buildNetworkRecoveryContext(
                listOf(
                    TranscriptEntry(TranscriptSpeaker.USER, "first", final = true),
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "second", final = true),
                    TranscriptEntry(TranscriptSpeaker.USER, "partial", final = false),
                    // The model reads a failed tool call in English whatever the transcript shows.
                    TranscriptEntry(
                        TranscriptSpeaker.ASSISTANT,
                        "[search] timeout",
                        final = true,
                        display = userText(R.string.voiceui_tool_failed_entry, "search", "délai dépassé"),
                    ),
                ),
            )

        assertEquals("user: first\nassistant: second\nassistant: [search] timeout", context)
    }

    @Test
    fun resolveServiceURLUsesConfiguredServiceOriginForRelativePaths() {
        assertEquals(
            "http://10.0.2.2:2242/service/mcp",
            VoiceSession.resolveServiceURL(
                baseURL = "http://10.0.2.2:2242/mobile/screen/123",
                advertisedURL = "/service/mcp",
            ),
        )
    }

    @Test
    fun resolveServiceURLKeepsAbsoluteGatewayURL() {
        assertEquals(
            "https://voice.example.test",
            VoiceSession.resolveServiceURL(
                baseURL = "http://10.0.2.2:2242",
                advertisedURL = "https://voice.example.test/",
            ),
        )
    }
}
