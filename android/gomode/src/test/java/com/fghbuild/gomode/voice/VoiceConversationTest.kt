// Tests gateway sponsorship, setup/recovery pinning, and synchronous multi-server identity admission.
package com.fghbuild.gomode.voice

import android.net.Uri
import android.webkit.CookieManager
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeakingVoiceOwner
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.notifications.statusBarNotification
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceCatalogTest
import com.fghbuild.gomode.service.ServiceReadiness
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.completeFrontendPreparation
import com.fghbuild.gomode.ui.web.prepareSignedInPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class VoiceConversationTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun activeServerChangesAreAnnouncedOnlyWhenTheModelDidNotRequestThem() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val other = repository.addService("Other", "https://other.test")
            val url = "https://example.test/" + "資料😀\\\"".repeat(3000)
            val id = repository.addService("Server", url)
            repository.settings.first { it.activeServiceId == id }
            val entries =
                repository.settings.value.services.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to ServiceShellSession(key) {}.also { prepareSignedInPage(it, "identity") }
                }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) { entries }
            try {
                owner.begin(false)
                assertNull("setup sends the baseline, not an update", owner.contextUpdate())
                // The lines name bounded labels, not URLs.
                assertEquals("Active server: Server [$id]\nOther servers: Other [$other]", owner.contextText())
                assertNull(owner.contextUpdate())
                val pending = PendingVoiceContext { owner }
                pending.markContextChanged()
                repository.switchService(other)
                repository.settings.first { it.activeServiceId == other }
                pending.markContextChanged()
                assertTrue("a pending switch announces before any alert", pending.announces())
                assertEquals(
                    VoiceContextUpdate(
                        "New notification: active server changed.\n\n" +
                            "Active server: Other [$other]\nOther servers: Server [$id]",
                        generate = true,
                    ),
                    pending.drain(announce = true),
                )
                pending.markContextChanged()
                assertFalse(pending.announces())
                assertNull("the diff at delivery sent each change once", pending.drain(announce = true))
                owner.switchTo(id, null)
                repository.settings.first { it.activeServiceId == id }
                assertFalse(owner.announcesSwitch())
                assertEquals(
                    VoiceContextUpdate("Active server: Server [$id]\nOther servers: Other [$other]", generate = false),
                    owner.contextUpdate(),
                )
                // A renamed server is no switch: the new list arrives without a notification.
                repository.updateService(other, "Renamed", "https://other.test")
                repository.settings.first { s -> s.services.any { it.label == "Renamed" } }
                assertFalse(owner.announcesSwitch())
                assertEquals(
                    VoiceContextUpdate(
                        "Active server: Server [$id]\nOther servers: Renamed [$other]",
                        generate = false,
                    ),
                    owner.contextUpdate(),
                )
                repository.switchService(other)
                repository.settings.first { it.activeServiceId == other }
                assertTrue("a request covers one switch only", checkNotNull(owner.contextUpdate()).generate)
                owner.begin(false)
                assertNull("a new conversation starts without a baseline", owner.contextUpdate())
            } finally {
                owner.finish()
                catalog.close()
                entries.values.forEach { it.close() }
            }
        }

    @Test
    fun otherServersAreBoundedAndTheCutIsMarked() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val long = "x".repeat(63) + "😀tail"
            val others = (0..10).map { repository.addService(if (it == 0) long else "S$it", "https://s$it.test") }
            val id = repository.addService("Active", "https://active.test")
            repository.settings.first { it.activeServiceId == id }
            val entries =
                repository.settings.value.services.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to ServiceShellSession(key) {}.also { prepareSignedInPage(it, "identity") }
                }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) { entries }
            try {
                owner.begin(false)
                // A label keeps at most 64 UTF-16 code units, never half a surrogate pair. The eleventh
                // other server is cut.
                val listed =
                    listOf("x".repeat(63) + " [${others[0]}]") +
                        (1..9).map { "S$it [${others[it]}]" }
                assertEquals(
                    "Active server: Active [$id]\nOther servers: ${listed.joinToString(", ")}, …",
                    owner.contextText(),
                )
            } finally {
                owner.finish()
                catalog.close()
                entries.values.forEach { it.close() }
            }
        }

    @Test
    fun frontendPreparationGatesNewStartsWhileRecoveryKeepsAnExistingConversation() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Server", "https://example.test")
            repository.settings.first { it.activeServiceId == id }
            val entry =
                ServiceShellSession(
                    ServiceShellKey(id, "https://example.test"),
                ) {}.also { prepareSignedInPage(it, "identity") }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) {
                    mapOf(entry.key to entry)
                }
            try {
                entry.invalidateIdentity()
                assertFalse(owner.frontendReadyForConnection())
                val error = org.junit.Assert.assertThrows(VoiceSetupException::class.java) { owner.begin(false) }
                assertEquals(FRONTEND_NOT_READY, error.message)
                completeFrontendPreparation(entry)
                owner.begin(false)
                assertTrue(owner.isCurrent())
                entry.invalidateIdentity()
                owner.begin(true)
                assertTrue(owner.isCurrent())
                assertFalse(owner.frontendReadyForConnection())
                assertTrue(entry.frontendTools.declarations.isEmpty())
            } finally {
                owner.finish()
                catalog.close()
                entry.close()
            }
        }

    @Test
    fun authenticatedNativeLifetimeSurvivesRecoveryAndRetiresOnIdentityReplacement() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Server", "https://example.test")
            repository.settings.first { it.activeServiceId == id }
            val entry = ServiceShellSession(ServiceShellKey(id, "https://example.test")) {}
            prepareSignedInPage(entry, "initial")
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) {
                    mapOf(entry.key to entry)
                }
            val messages = mutableListOf<JSONObject>()

            fun subscribe() {
                val preparation = entry.frontendPreparation
                val ack =
                    JSONObject(
                        checkNotNull(
                            preparation.acknowledge(
                                JSONObject()
                                    .put(
                                        "frontendDocument",
                                        preparation.document,
                                    ).put("frontendRequest", "native"),
                            ),
                        ),
                    )
                preparation.update(
                    JSONObject()
                        .put("document", preparation.document)
                        .put("token", ack.getString("frontendToken"))
                        .put("scope", "workspace")
                        .put("ready", true)
                        .put("voiceSessionVersion", 1),
                ) { messages.add(JSONObject(it)) }
            }
            try {
                subscribe()
                owner.begin(false, "native-first")
                assertEquals("native-first", messages.last().getString("sessionID"))
                owner.begin(true)
                assertEquals("native-first", owner.sessionID)
                subscribe()
                assertEquals("native-first", messages.last().getString("sessionID"))
                owner.finish()
                assertTrue(messages.last().isNull("sessionID"))
                owner.begin(false, "native-second")
                assertEquals("native-second", messages.last().getString("sessionID"))
                prepareSignedInPage(entry, "replacement")
                assertFalse(owner.isCurrent())
                subscribe()
                assertTrue(messages.last().isNull("sessionID"))
            } finally {
                owner.finish()
                catalog.close()
                entry.close()
            }
        }

    @Test
    fun retirementReleasesAnInitialNativePublicationGateBeforeLocalSetup() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Server", "https://example.test")
            repository.selectDeviceStages()
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(languageModel = VoiceLanguageModel.LOCAL_LLM))
            }
            repository.settings.first {
                it.activeServiceId == id &&
                    it.voiceSetup.languageModel == VoiceLanguageModel.LOCAL_LLM
            }
            val entry = ServiceShellSession(ServiceShellKey(id, "https://example.test")) {}
            prepareSignedInPage(entry, "identity")
            val preparation = entry.frontendPreparation
            val request = JSONObject().put("frontendDocument", preparation.document).put("frontendRequest", "gate")
            val ack = JSONObject(checkNotNull(preparation.acknowledge(request)))
            preparation.update(
                JSONObject()
                    .put("document", preparation.document)
                    .put("token", ack.getString("frontendToken"))
                    .put("scope", "workspace")
                    .put("ready", true)
                    .put("voiceSessionVersion", 1),
            ) {}
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) {
                    mapOf(entry.key to entry)
                }
            try {
                val pending = async { runCatching { owner.prepareLocal() } }
                runCurrent()
                assertFalse(pending.isCompleted)
                owner.finish()
                assertTrue(pending.await().exceptionOrNull() is VoiceSetupException)
            } finally {
                owner.finish()
                catalog.close()
                entry.close()
            }
        }

    @Test
    fun newlyAdmittedServiceCannotInvalidateTheInitialPublicationGateIterator() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Server", "https://example.test")
            repository.selectDeviceStages()
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(languageModel = VoiceLanguageModel.LOCAL_LLM))
            }
            repository.settings.first {
                it.activeServiceId == id &&
                    it.voiceSetup.languageModel == VoiceLanguageModel.LOCAL_LLM
            }
            val first = ServiceShellSession(ServiceShellKey(id, "https://example.test")) {}
            val second = ServiceShellSession(ServiceShellKey("second", "https://second.example.test")) {}
            val third = ServiceShellSession(ServiceShellKey("third", "https://third.example.test")) {}
            prepareSignedInPage(first, "first-identity")
            prepareSignedInPage(second, "second-identity")
            val preparation = first.frontendPreparation
            val request = JSONObject().put("frontendDocument", preparation.document).put("frontendRequest", "gate")
            val ack = JSONObject(checkNotNull(preparation.acknowledge(request)))
            preparation.update(
                JSONObject()
                    .put("document", preparation.document)
                    .put("token", ack.getString("frontendToken"))
                    .put("scope", "workspace")
                    .put("ready", true)
                    .put("voiceSessionVersion", 1),
            ) {}
            val entries = mutableMapOf(first.key to first, second.key to second)
            var authorized = true
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                    {
                        authorized
                    },
                ) { entries }
            try {
                val pending = async { runCatching { owner.prepareLocal() } }
                runCurrent()
                assertFalse(pending.isCompleted)
                prepareSignedInPage(third, "third-identity")
                entries[third.key] = third
                owner.contextText()
                authorized = false
                preparation.clearVoiceSession(owner.sessionID)
                val failure = pending.await().exceptionOrNull()
                assertTrue("Expected retired setup, received $failure", failure is VoiceSetupException)
            } finally {
                owner.finish()
                catalog.close()
                listOf(first, second, third).forEach { it.close() }
            }
        }

    @Test
    fun revokedCallAuthorityCannotStartOrRecoverWithAReadyPage() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Server", "https://example.test")
            repository.settings.first { it.activeServiceId == id }
            val key = ServiceShellKey(id, "https://example.test")
            val entry = ServiceShellSession(key) {}.also { prepareSignedInPage(it, "initial") }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            var authorized = true
            val conversation =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                    {
                        authorized
                    },
                ) {
                    mapOf(key to entry)
                }
            try {
                conversation.begin(false)
                assertTrue(conversation.isCurrent())
                authorized = false
                assertFalse(conversation.isCurrent())
                org.junit.Assert.assertThrows(VoiceSetupException::class.java) { conversation.begin(true) }
                org.junit.Assert.assertThrows(VoiceSetupException::class.java) { conversation.begin(false) }
            } finally {
                conversation.finish()
                entry.close()
                catalog.close()
            }
        }

    @Test
    fun sharedRecoveryCasesReusePreparedSetup() =
        runTest {
            val fixtures = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/selection.json")).readText())
            // Native recovery reuses prepared setup; browser recovery rediscovers the catalog.
            for (entry in fixtures.jsonObject.getValue("recovery").jsonArray) {
                val row = entry.jsonObject
                val name = row.getValue("name").jsonPrimitive.content
                val voice = row.getValue("voice").jsonPrimitive.content
                val voices = AtomicReference(row.getValue("initialVoices"))
                MockWebServer().use { server ->
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when (request.requestUrl?.encodedPath) {
                                    "/.well-known/gomode.json" -> {
                                        MockResponse().setBody(
                                            """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,
                            "toolGroups":[],"voiceGateway":{"url":"/","required":false,"authRequired":false}}}""",
                                        )
                                    }

                                    "/api/voicegateway/v3/voice/choices" -> {
                                        MockResponse().setBody(
                                            """{"choices":[{"id":"live","label":"Live","transports":["webrtc"],
                            "voices":${wireVoices(voices.get())}}],"defaults":[{"transport":"webrtc","id":"live"}]}""",
                                        )
                                    }

                                    else -> {
                                        MockResponse().setResponseCode(500)
                                    }
                                }
                        }
                    server.start()
                    val gateway = server.url("/").toString().trimEnd('/')
                    val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
                    val id = repository.addService("Gateway", gateway)
                    repository.settings.first { it.activeServiceId == id }
                    repository.updateSpeakingVoice(gateway, SpeakingVoiceOwner.Choice("live"), voice) { it }
                    repository.settings.first { it.speakingVoices[gateway]?.get("live") == voice }
                    val key = ServiceShellKey(id, gateway)
                    val page = ServiceShellSession(key) {}.also { prepareSignedInPage(it, "initial") }
                    val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
                    val owner =
                        VoiceConversation(
                            repository,
                            ServiceSettingsClient(),
                            catalog,
                            PhoneNotifications(),
                        ) {
                            mapOf(key to page)
                        }
                    try {
                        owner.begin(false)
                        val initial = owner.prepare(pinnedVoice = null)
                        assertEquals(name, voice, initial.voice?.voiceName)
                        voices.set(row.getValue("voices"))
                        owner.begin(true)
                        val recovered = owner.prepare(initial.voice)
                        assertEquals(name, voice, recovered.voice?.voiceName)
                        assertEquals(name, initial.voice?.choiceID, recovered.voice?.choiceID)
                        assertEquals(name, initial.gatewayEndpointURL, recovered.gatewayEndpointURL)
                        assertEquals(name, 2, server.requestCount)
                    } finally {
                        owner.finish()
                        page.close()
                        catalog.close()
                    }
                }
            }
        }

    @Test
    fun setupCarriesTheGatewaysSTUNServers() =
        runTest {
            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.requestUrl?.encodedPath) {
                                "/.well-known/gomode.json" -> {
                                    MockResponse().setBody(
                                        """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,
                        "toolGroups":[],"voiceGateway":{"url":"/","required":false,"authRequired":false}}}""",
                                    )
                                }

                                "/api/voicegateway/v3/voice/choices" -> {
                                    MockResponse().setBody(
                                        """{"choices":[{"id":"live","label":"Live","transports":["webrtc"]}],
                        "defaults":[{"transport":"webrtc","id":"live"}],"stunServers":["stun:stun.example:3478"]}""",
                                    )
                                }

                                else -> {
                                    MockResponse().setResponseCode(500)
                                }
                            }
                    }
                server.start()
                val gateway = server.url("/").toString().trimEnd('/')
                val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
                val id = repository.addService("Gateway", gateway)
                repository.settings.first { it.activeServiceId == id }
                val key = ServiceShellKey(id, gateway)
                val page = ServiceShellSession(key) {}.also { prepareSignedInPage(it, "initial") }
                val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
                val owner =
                    VoiceConversation(
                        repository,
                        ServiceSettingsClient(),
                        catalog,
                        PhoneNotifications(),
                    ) {
                        mapOf(key to page)
                    }
                try {
                    owner.begin(false)
                    assertEquals(listOf("stun:stun.example:3478"), owner.prepare(pinnedVoice = null).stunServers)
                } finally {
                    owner.finish()
                    page.close()
                    catalog.close()
                }
            }
        }

    @Test
    fun selectionDuringSetupAndRecoveryKeepsSponsorAndResolvedVoice() =
        runTest {
            val choicesStarted = CountDownLatch(1)
            val releaseChoices = CountDownLatch(1)
            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.requestUrl?.encodedPath) {
                                "/.well-known/gomode.json" -> {
                                    MockResponse().setBody(
                                        """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,
                        "toolGroups":[],"voiceGateway":{"url":"/","required":false,"authRequired":false}}}""",
                                    )
                                }

                                "/api/voicegateway/v3/voice/choices" -> {
                                    choicesStarted.countDown()
                                    check(releaseChoices.await(10, TimeUnit.SECONDS))
                                    MockResponse().setBody(
                                        """{"choices":[{"id":"live","label":"Live","transports":["webrtc"],
                            "voices":[{"name":"Orus"},{"name":"Kore"}]}],"defaults":[{"transport":"webrtc","id":"live"}]}""",
                                    )
                                }

                                else -> {
                                    MockResponse().setResponseCode(500)
                                }
                            }
                    }
                server.start()
                val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
                val destinationID = repository.addService("Tools only", "https://tools.invalid")
                val sponsorID = repository.addService("Gateway sponsor", server.url("/").toString())
                repository.settings.first { it.activeServiceId == sponsorID }
                repository.updateSpeakingVoice(
                    server.url("/").toString().trimEnd('/'),
                    SpeakingVoiceOwner.Choice("live"),
                    "Orus",
                ) {
                    it
                }
                repository.settings.first {
                    it.speakingVoices[server.url("/").toString().trimEnd('/')]?.get("live") == "Orus"
                }
                val entries =
                    repository.settings.value.services.associate { service ->
                        val key = ServiceShellKey(service.id, service.url)
                        key to ServiceShellSession(key) {}.also { prepareSignedInPage(it, "initial") }
                    }
                val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
                val owner =
                    VoiceConversation(
                        repository,
                        ServiceSettingsClient(),
                        catalog,
                        PhoneNotifications(),
                    ) { entries }
                try {
                    owner.begin(false)
                    val preparing = async(Dispatchers.IO) { owner.prepare(pinnedVoice = null) }
                    assertTrue(choicesStarted.await(5, TimeUnit.SECONDS))
                    repository.switchService(destinationID)
                    repository.settings.first { it.activeServiceId == destinationID }
                    releaseChoices.countDown()
                    val setup = preparing.await()
                    assertEquals(server.url("/").toString().trimEnd('/'), setup.gatewayEndpointURL)
                    assertEquals("live", setup.voice?.choiceID)
                    assertEquals("Orus", setup.voice?.voiceName)
                    assertTrue(setup.tools.any { it.name == "dispatch_service_tool" })
                    assertTrue(setup.tools.none { it.name == "product_alias" })
                    assertTrue(setup.serviceContextText.contains(destinationID))
                    repository.updateSpeakingVoice(
                        setup.gatewayEndpointURL,
                        SpeakingVoiceOwner.Choice("live"),
                        "Kore",
                    ) { it }
                    repository.settings.first { it.speakingVoices[setup.gatewayEndpointURL]?.get("live") == "Kore" }
                    owner.begin(true)
                    val recovery = owner.prepare(pinnedVoice = null)
                    assertEquals("Orus", recovery.voice?.voiceName)
                    assertEquals(setup.gatewayEndpointURL, recovery.gatewayEndpointURL)
                    assertEquals(2, server.requestCount)
                } finally {
                    releaseChoices.countDown()
                    owner.finish()
                    entries.values.forEach { it.close() }
                    catalog.close()
                }
            }
        }

    @Test
    fun unavailablePagesAndParticipantLogoutDoNotReplaceGatewayButNewAccountsAreRejectedWithoutYield() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.addService("Participant", "https://participant.invalid")
            val sponsorID = repository.addService("Sponsor", "https://sponsor.invalid")
            repository.settings.first { it.activeServiceId == sponsorID }
            val entries =
                repository.settings.value.services.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to ServiceShellSession(key) {}.also { prepareSignedInPage(it, service.id) }
                }
            val sponsor = entries.values.single { it.key.serviceID == sponsorID }
            val participant = entries.values.single { it !== sponsor }
            // Native participant identity must be pinned before frontend initial data completes.
            participant.invalidateIdentity()
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) { entries }
            try {
                owner.begin(false)
                sponsor.pageUnavailable("Renderer unavailable")
                assertTrue(owner.isCurrent())
                assertEquals(sponsorID, owner.tokenFor(sponsor.key.url))
                participant.bearerStore.receive(
                    Uri.parse(participant.key.url),
                    true,
                    participant.key.url,
                    """{"bearerToken":null}""",
                )
                assertTrue(owner.isCurrent())
                prepareSignedInPage(participant, "replacement-account")
                assertFalse(owner.isCurrent())
                assertTrue(runCatching { owner.contextText() }.exceptionOrNull() is VoiceSetupException)
                assertTrue(
                    runCatching {
                        owner.execute(
                            "discover_service",
                            JsonObject(emptyMap()),
                            "conversation",
                            "en-US",
                        ) { true }
                    }.exceptionOrNull() is VoiceSetupException,
                )
            } finally {
                owner.finish()
                entries.values.forEach { it.close() }
                catalog.close()
            }
        }

    @Test
    fun returningCookieParticipantMustKeepItsAdmittedIdentityWhileInitialReadinessIsAllowed() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.addService("Participant", "https://cookie-participant.invalid")
            val sponsorID = repository.addService("Sponsor", "https://cookie-sponsor.invalid")
            repository.settings.first { it.activeServiceId == sponsorID }
            val entries =
                repository.settings.value.services.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to ServiceShellSession(key) {}
                }
            val sponsor = entries.values.single { it.key.serviceID == sponsorID }
            val participant = entries.values.single { it !== sponsor }
            prepareSignedInPage(sponsor, "sponsor")
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) { entries }
            val cookies = CookieManager.getInstance()

            fun settleParticipant() {
                participant.bearerStore.onNavigation(participant.key.url)
                check(
                    participant.bearerStore.receive(
                        Uri.parse(participant.key.url),
                        true,
                        participant.key.url,
                        """{"authChanged":true,"nativeAccess":true}""",
                    ),
                )
                participant.updateLoad(WebShellLoadState.Ready)
                completeFrontendPreparation(participant)
            }

            try {
                owner.begin(false)
                cookies.setCookie(participant.key.url, "session=original; path=/")
                settleParticipant()
                assertTrue(owner.isCurrent())
                owner.contextText() // First readiness admits a participant absent when the call began.
                participant.pageUnavailable("Renderer unavailable")
                assertTrue(owner.isCurrent())
                settleParticipant()
                assertTrue(owner.isCurrent()) // Same-account readiness survives page replacement.
                participant.pageUnavailable("Renderer unavailable")
                cookies.setCookie(participant.key.url, "session=replacement; path=/")
                assertTrue(owner.isCurrent()) // An unavailable participant alone does not end the call.
                settleParticipant()
                assertFalse(owner.isCurrent())
                assertTrue(runCatching { owner.contextText() }.exceptionOrNull() is VoiceSetupException)
                assertTrue(
                    runCatching {
                        owner.execute(
                            "discover_service",
                            JsonObject(emptyMap()),
                            "conversation",
                            "en-US",
                        ) { true }
                    }.exceptionOrNull() is VoiceSetupException,
                )
            } finally {
                owner.finish()
                entries.values.forEach { it.close() }
                catalog.close()
                cookies.setCookie(participant.key.url, "session=; Max-Age=0; path=/")
            }
        }

    @Test
    fun explicitSponsorRevocationEndsAuthorityImmediately() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Sponsor", "https://revocation.invalid")
            repository.settings.first { it.activeServiceId == id }
            val key = ServiceShellKey(id, repository.settings.value.activeServiceURL)
            val entry = ServiceShellSession(key) {}
            prepareSignedInPage(entry, "original-account")
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) {
                    mapOf(key to entry)
                }
            try {
                owner.begin(false)
                entry.bearerStore.receive(Uri.parse(key.url), true, key.url, """{"bearerToken":null}""")
                assertFalse(owner.isCurrent())
                assertTrue(runCatching { owner.tokenFor(key.url) }.exceptionOrNull() is VoiceSetupException)
            } finally {
                owner.finish()
                entry.close()
                catalog.close()
            }
        }

    @Test
    fun localConversationRejectsReplacementAccountsBeforeAdmission() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val a = repository.addService("A", "https://local-a.invalid")
            val b = repository.addService("B", "https://local-b.invalid")
            repository.selectDeviceStages()
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(languageModel = VoiceLanguageModel.LOCAL_LLM))
            }
            repository.settings.first {
                it.voiceSetup.languageModel == VoiceLanguageModel.LOCAL_LLM &&
                    it.voiceSetup.deviceSpeech
            }
            val entries =
                repository.settings.value.services.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to ServiceShellSession(key) {}.also { prepareSignedInPage(it, "initial") }
                }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) { entries }
            try {
                val preparation = owner.prepareLocal()
                val setup = preparation.setup
                assertEquals(preparation.lifetime.sessionID, owner.sessionID)
                owner.begin(true)
                assertEquals(preparation.lifetime.sessionID, owner.sessionID)
                assertEquals(b, setup.serverID)
                assertEquals("B", setup.serverName)
                assertTrue(setup.tools.any { it.name == "dispatch_service_tool" })
                repository.switchService(a)
                repository.settings.first { it.activeServiceId == a }
                assertTrue(owner.contextText().contains(a))
                repository.switchService(b)
                repository.settings.first { it.activeServiceId == b }
                assertTrue(owner.contextText().contains(b))
                val participant = entries.values.first { it.key.serviceID == b }
                participant.bearerStore.receive(
                    Uri.parse(participant.key.url),
                    true,
                    participant.key.url,
                    """{"bearerToken":null}""",
                )
                assertTrue(owner.isCurrent())
                prepareSignedInPage(participant, "replacement")
                assertFalse(owner.isCurrent())
                assertTrue(runCatching { owner.contextText() }.exceptionOrNull() is VoiceSetupException)
            } finally {
                owner.finish()
                catalog.close()
                entries.values.forEach { it.close() }
            }
        }

    @Test
    fun aModelSessionDeclaresReadNotificationsOnlyWhileTheStoreCaptures() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.addService("A", "https://local-a.invalid")
            repository.selectDeviceStages()
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(languageModel = VoiceLanguageModel.LOCAL_LLM))
            }
            repository.settings.first {
                it.voiceSetup.languageModel == VoiceLanguageModel.LOCAL_LLM && it.services.isNotEmpty()
            }
            val entries =
                repository.settings.value.services.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to ServiceShellSession(key) {}.also { prepareSignedInPage(it, "identity") }
                }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val store = PhoneNotifications()
            val owner = VoiceConversation(repository, ServiceSettingsClient(), catalog, store) { entries }
            try {
                val setup = owner.prepareLocal().setup
                assertFalse(setup.tools.any { it.name == "read_notifications" })
                // Notification access connects; the next model session declares the tool.
                store.connect(emptySet(), emptyList(), {}) { "Chat" }
                assertTrue(owner.restartLocal(setup).tools.any { it.name == "read_notifications" })
            } finally {
                owner.finish()
                catalog.close()
                entries.values.forEach { it.close() }
            }
        }

    @Test
    fun notificationsPostedDuringTheConversationReachItsContextSilently() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Server", "https://example.test")
            repository.settings.first { it.activeServiceId == id }
            val entries =
                repository.settings.value.services.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to ServiceShellSession(key) {}.also { prepareSignedInPage(it, "identity") }
                }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val store = PhoneNotifications()
            store.connect(emptySet(), listOf(chat(1, "Before", postTime = 0)), {}) { "Chat" }
            val owner = VoiceConversation(repository, ServiceSettingsClient(), catalog, store) { entries }
            try {
                owner.begin(false)
                val active = "Active server: Server [$id]"
                assertEquals("an older notification stays out", active, owner.contextText())
                store.post(chat(2, "During", postTime = System.currentTimeMillis())) { "Chat" }
                assertTrue(
                    "the conversation's state changes, so hosts ask for the update",
                    owner.state.value
                        ?.phoneNotifications
                        .orEmpty()
                        .contains("During"),
                )
                val update = checkNotNull(owner.contextUpdate())
                assertFalse("a notification does not ask the model to respond", update.generate)
                assertTrue(update.text, update.text.startsWith("Phone notifications posted during this conversation"))
                assertTrue(update.text, "\"title\":\"During\"" in update.text)
                assertFalse(update.text, "Before" in update.text)
                assertFalse("the active server did not change", active in update.text)
                assertNull("each change arrives once", owner.contextUpdate())
                assertTrue("a new model session hears it too", "During" in owner.contextText())
                store.remove(chat(2, "During", postTime = 0).key)
                assertEquals(
                    "the last one's removal replaces the list the model holds",
                    VoiceContextUpdate(NO_CONVERSATION_NOTIFICATIONS, generate = false),
                    owner.contextUpdate(),
                )
                assertNull(owner.contextUpdate())
            } finally {
                owner.finish()
                catalog.close()
                entries.values.forEach { it.close() }
            }
        }

    // The conversation shows the active server's widget, follows a switch, and shows none once it ends,
    // when a new conversation replaces it until that one reads its own, or while it is not current.
    @Test
    fun theWidgetIsTheActiveServersWhileTheConversationIsCurrent() =
        runTest {
            ServiceCatalogTest.Fixture("A").use { first ->
                ServiceCatalogTest.Fixture("B").use { second ->
                    first.widgetText = """{"items":[{"icon":"a","text":"1"}]}"""
                    second.widgetText = """{"items":[{"icon":"b","text":"2"}]}"""
                    val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
                    val a = repository.addService("A", first.server.url("/").toString())
                    val b = repository.addService("B", second.server.url("/").toString())
                    repository.settings.first { it.activeServiceId == b }
                    val entries =
                        listOf(first.entry(a), second.entry(b)).associateBy { it.key }.also { entries ->
                            val saved =
                                repository.settings.value.services
                                    .map { ServiceShellKey(it.id, it.url) }
                            check(entries.keys == saved.toSet()) { "Fixture URLs ${entries.keys} differ from $saved" }
                        }
                    val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
                    var authority = true
                    val owner =
                        VoiceConversation(
                            repository,
                            ServiceSettingsClient(),
                            catalog,
                            PhoneNotifications(),
                            authorityCurrent = { authority },
                        ) { entries }

                    suspend fun shows(text: String?) =
                        withContext(Dispatchers.Default) {
                            withTimeout(5_000) { owner.widget.first { it?.items?.singleOrNull()?.text == text } }
                        }
                    try {
                        catalog.reconcile(entries, emptyMap())
                        catalog.state.first { s -> s.values.all { it.readiness == ServiceReadiness.READY } }
                        assertNull("no conversation", owner.widget.value)
                        owner.begin(false)
                        shows("2")
                        repository.switchService(a)
                        shows("1")
                        owner.finish()
                        assertNull("finished", owner.widget.value)
                        owner.begin(false)
                        shows("1")
                        // A new conversation drops the widget of the one it replaces until it reads its own.
                        owner.begin(false)
                        assertNull("replaced", owner.widget.value)
                        shows("1")
                        authority = false
                        repository.switchService(b)
                        shows(null)
                    } finally {
                        owner.finish()
                        catalog.close()
                        entries.values.forEach { it.close() }
                    }
                }
            }
        }

    @Test
    fun finishedLocalPreparationRejectsContextAndToolAdmission() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.selectDeviceStages()
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(languageModel = VoiceLanguageModel.LOCAL_LLM))
            }
            repository.settings.first { it.voiceSetup.languageModel == VoiceLanguageModel.LOCAL_LLM }
            val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
            val owner =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) {
                    emptyMap()
                }
            try {
                val prepared = owner.prepareLocal()
                assertTrue(prepared.lifetime.isCurrent)
                owner.finish()
                assertFalse(prepared.lifetime.isCurrent)
                assertFalse(owner.isCurrent())
                assertTrue(runCatching { owner.contextText() }.exceptionOrNull() is VoiceSetupException)
                assertTrue(
                    runCatching {
                        owner.execute("list_services", JsonObject(emptyMap()), "conversation", "en-US") { true }
                    }.exceptionOrNull() is VoiceSetupException,
                )
            } finally {
                owner.finish()
                catalog.close()
            }
        }

    // The shared recovery rows list voice names; the catalog carries voice objects.
    private fun wireVoices(names: JsonElement): String =
        if (names is JsonArray) {
            JsonArray(names.map { JsonObject(mapOf("name" to it)) }).toString()
        } else {
            names.toString()
        }
}

/** Runs both speech stages on the device with the saved language model. */
private suspend fun SettingsRepository.selectDeviceStages() =
    updateSavedVoiceSetup(null) {
        it.copy(
            preference =
                it.preference.copy(
                    mode = VoiceSetupMode.SEPARATE_STAGES,
                    recognition = SpeechStageLocation.DEVICE,
                    speech = SpeechOutput.DEVICE,
                ),
        )
    }

private fun chat(
    id: Int,
    title: String,
    postTime: Long,
) = statusBarNotification("com.example.chat", id, postTime) {
    setContentTitle(title)
    setContentText("Body")
}
