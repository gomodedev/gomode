// Resolves the active service into gateway endpoints, authorization, MCP tools, and voice context.
//
// Setup resolves webShell.voiceGateway.url against the service URL, discovers a compatible voice
// choice, fetches a token from tokenEndpoint for an external gateway, posts the offer, and opens
// the voice-gateway data channel. It declares the native call and server commands plus the catalog
// tools; direct selected-server MCP and frontend aliases are not advertised. Bounded sourced
// context goes in session.setup.context.text before the first response, and server instructions
// stay scoped to their originating server. Catalog calls carry explicit server, kind, and tool
// identity and use the owning service's credentials; pending calls keep their destination across
// selection.
//
// Cloud voice and device speech with a remote gateway use one conversation owner, independent of
// the selected page. Connecting pins the gateway sponsor, endpoint, voice choice, speaking voice,
// speech stage owners and models, and authorization; WebRTC recovery keeps them. Context from
// every connected server goes to the chosen gateway.
package com.fghbuild.gomode.voice

import android.webkit.CookieManager
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.SpeechStage
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.Settings
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.VoiceTokenClient
import com.fghbuild.gomode.service.resolveServiceURL
import com.fghbuild.gomode.service.serviceOrigin
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import com.fghbuild.voicegateway.sdk.v3.ServiceAuthorization
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient

/** VoiceSetupException reports a configuration or sign-in problem the user can act on, worded by [text]. */
internal class VoiceSetupException(
    val text: UserText,
    /** The speech stage whose gateway model is at fault, if any. */
    val stage: SpeechStage? = null,
) : Exception(text.toString())

// Foreground ownership starts at the user's connect action, before discovery can suspend.
internal fun initialVoiceCaller(settings: SettingsState): VoiceCaller =
    VoiceCaller(
        settings.services.firstOrNull { it.id == settings.activeServiceId }?.label ?: "Go Mode",
        settings.activeServiceURL,
    )

/** VoiceSetup is the resolved service, gateway, and MCP state for one voice session. */
internal data class VoiceSetup(
    val caller: VoiceCaller,
    val serverID: String?,
    val gatewayEndpointURL: String,
    val service: ServiceAuthorization?,
    /** The gateway voice setup; null when an on-device engine runs the language model. */
    val voice: GatewayVoiceSelection? = null,
    /** The service's voice token endpoint for an external gateway; null when the service embeds the gateway. */
    val tokenEndpointURL: String?,
    val gatewayHeaders: Map<String, String>,
    val tools: List<ToolDescriptor>,
    val systemInstruction: String,
    val serviceContextText: String,
)

/**
 * Resolves the active service's gateway for a voice session. The shared ServiceCatalog owns every
 * participant's MCP client, tools, and context streams, so the setup carries none.
 *
 * [loadedServiceSettings] is the manifest that the service page's bootstrap fetched and validated;
 * without it, the setup fetches the manifest. The voice choices and the voice token are fetched
 * concurrently.
 *
 * Throws [VoiceSetupException] when the service cannot support voice, and lets
 * [VoiceMcpAuthChangedException] propagate when credentials change mid-setup.
 */
internal suspend fun prepareVoiceSetup(
    settingsRepository: SettingsRepository,
    settingsClient: ServiceSettingsClient,
    bearerTokenFor: (String) -> String?,
    voiceTokenClient: VoiceTokenClient = VoiceTokenClient(),
    gatewayHTTPClient: OkHttpClient = voiceGatewayHTTPClient,
    pinnedVoice: GatewayVoiceSelection? = null,
    capturedSettings: SettingsState? = null,
    loadedServiceSettings: Settings? = null,
    ensureCurrent: () -> Unit = {},
): VoiceSetup {
    val settings = capturedSettings ?: settingsRepository.settings.value

    fun requireCurrent() {
        if (capturedSettings == null) ensureVoiceSettingsCurrent(settings, settingsRepository.settings.value)
        ensureCurrent()
    }
    requireCurrent()
    requireLoadedVoiceSettings(settings)
    if (settings.activeServiceURL.isBlank()) {
        throw VoiceSetupException(userText(R.string.voice_setup_no_service))
    }
    val serviceSettings = loadedServiceSettings ?: settingsClient.fetch(settings.activeServiceURL)
    val voiceGatewayURL = serviceSettings.webShell.voiceGateway.url
    if (voiceGatewayURL.isNullOrBlank()) {
        throw VoiceSetupException(userText(R.string.error_no_voice))
    }
    val gatewayEndpointURL = resolveServiceURL(settings.activeServiceURL, voiceGatewayURL)
    val externalGateway = serviceOrigin(gatewayEndpointURL) != serviceOrigin(settings.activeServiceURL)
    val tokenEndpoint = serviceSettings.webShell.voiceGateway.tokenEndpoint
    if (externalGateway && tokenEndpoint.isNullOrBlank()) {
        throw VoiceSetupException(userText(R.string.voice_setup_no_token_endpoint))
    }
    val tokenEndpointURL =
        if (externalGateway) {
            resolveServiceURL(settings.activeServiceURL, requireNotNull(tokenEndpoint))
        } else {
            null
        }
    if (tokenEndpointURL != null &&
        serviceOrigin(tokenEndpointURL) != serviceOrigin(settings.activeServiceURL)
    ) {
        throw VoiceSetupException(userText(R.string.voice_setup_foreign_token_endpoint))
    }
    if (!externalGateway &&
        serviceSettings.webShell.voiceGateway.authRequired == true &&
        cookieFor(gatewayEndpointURL).isNullOrBlank() &&
        bearerTokenFor(gatewayEndpointURL).isNullOrBlank()
    ) {
        throw VoiceSetupException(userText(R.string.voice_setup_sign_in))
    }

    val gatewayHeaders = serviceAuthHeaders(gatewayEndpointURL, bearerTokenFor)
    val (choices, service) =
        coroutineScope {
            val choices =
                async {
                    if (usesGatewayVoice(settings)) {
                        discoverVoiceChoices(
                            settings.activeServiceURL,
                            serviceSettings,
                            gatewayHTTPClient,
                            bearerTokenFor,
                        )
                    } else {
                        null
                    }
                }
            val service =
                async { tokenEndpointURL?.let { voiceTokenClient.fetch(it, cookieFor(it), bearerTokenFor(it)) } }
            choices.await() to service.await()
        }
    val selection = choices?.resolve(settings, pinnedVoice)
    requireCurrent()
    if (gatewayHeaders != serviceAuthHeaders(gatewayEndpointURL, bearerTokenFor)) {
        throw VoiceSetupException(userText(R.string.voice_setup_auth_changed))
    }
    return VoiceSetup(
        caller = VoiceCaller(serviceSettings.service, settings.activeServiceURL),
        serverID = settings.activeServiceId,
        gatewayEndpointURL = gatewayEndpointURL,
        voice = selection,
        service = service,
        tokenEndpointURL = tokenEndpointURL,
        gatewayHeaders = gatewayHeaders,
        tools = emptyList(),
        systemInstruction = "",
        serviceContextText = "",
    )
}

internal fun cookieFor(url: String): String? = CookieManager.getInstance().getCookie(url)

internal fun serviceAuthHeaders(
    url: String,
    bearerTokenFor: (String) -> String?,
): Map<String, String> =
    buildMap {
        cookieFor(url)?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
        bearerTokenFor(url)?.takeIf { it.isNotBlank() }?.let { put("Authorization", "Bearer $it") }
    }

// Setup owns a snapshot: later settings must not change the provider of an in-flight attempt.
internal fun ensureVoiceSettingsCurrent(
    captured: SettingsState,
    current: SettingsState,
) {
    if (captured.activeServiceId != current.activeServiceId ||
        captured.activeServiceURL != current.activeServiceURL ||
        captured.voiceSetup != current.voiceSetup ||
        captured.gatewayVoiceSetups != current.gatewayVoiceSetups ||
        captured.speakingVoices != current.speakingVoices ||
        captured.synthesisVoices != current.synthesisVoices
    ) {
        throw VoiceSetupException(VOICE_SETTINGS_CHANGED)
    }
}
