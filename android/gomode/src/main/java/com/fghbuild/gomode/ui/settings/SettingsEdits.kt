// Owns native settings drafts, validation, and serialized autosave before navigation.
package com.fghbuild.gomode.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeStorageError
import com.fghbuild.gomode.service.isServiceURL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** SyncSettingsEdits keeps the saved values that [edits] compares its drafts with at those of [settings]. */
@Composable
internal fun SyncSettingsEdits(
    edits: SettingsEdits,
    settings: SettingsState,
) {
    LaunchedEffect(edits, settings.voiceLanguageTag, settings.loadState, settings.services) { edits.sync(settings) }
}

internal data class ServiceEdit(
    val id: String?,
    val label: String,
    val url: String,
) {
    val normalizedURL: String?
        get() {
            val normalized = SettingsRepository.normalizeURL(url)
            return normalized.takeIf(::isServiceURL)
        }
}

internal class SettingsEdits(
    private val repository: SettingsRepository,
    initial: SettingsState,
    private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private var savedLanguage = initial.voiceLanguageTag

    var language by mutableStateOf(initial.voiceLanguageTag)
    var service by mutableStateOf<ServiceEdit?>(null)
    var error by mutableStateOf<UserText?>(null)
        private set
    var services by mutableStateOf(initial.services)
        private set

    /** aliasTaken reports whether the draft's alias belongs to another saved service. */
    val aliasTaken: Boolean
        get() = service?.let { SettingsRepository.aliasTaken(services, it.id, it.label) } ?: false

    /** urlTaken reports whether the draft's valid URL belongs to another saved service. */
    val urlTaken: Boolean
        get() =
            service?.let { draft ->
                draft.normalizedURL?.let { SettingsRepository.urlTaken(services, draft.id, it) }
            } ?: false

    val normalizedLanguage: String?
        get() = runCatching { SettingsRepository.normalizeVoiceLanguageTag(language) }.getOrNull()

    init {
        sync(initial)
    }

    /** sync follows the saved [settings]. Without a server, Settings has none to edit and offers a new one. */
    fun sync(settings: SettingsState) {
        if (language == savedLanguage) language = settings.voiceLanguageTag
        savedLanguage = settings.voiceLanguageTag
        services = settings.services
        val newService = service?.let { it.id == null } == true
        if (settings.loadState == SettingsLoadState.Ready && services.isEmpty() && !newService) {
            service = ServiceEdit(null, "", "")
        }
    }

    fun editService(service: ServiceInstance?) {
        this.service = ServiceEdit(service?.id, service?.label.orEmpty(), service?.url.orEmpty())
        error = null
    }

    /** discardDrafts drops what was typed and not saved. */
    fun discardDrafts() {
        service = null
        language = savedLanguage
        error = null
        sync(repository.settings.value)
    }

    fun finish(
        voiceEnabled: Boolean,
        action: suspend () -> Unit,
    ) {
        scope.launch {
            if (save(voiceEnabled, commitURL = true)) action()
        }
    }

    /**
     * save writes the valid drafts, an address only with [commitURL] and the language only with [voiceEnabled].
     * It returns once the repository's settings show them, so a caller can start what depends on them.
     */
    suspend fun save(
        voiceEnabled: Boolean,
        commitURL: Boolean,
    ): Boolean =
        persist {
            val draft = service
            val url = draft?.normalizedURL
            val saved = draft?.id?.let { id -> services.firstOrNull { it.id == id } }
            if (draft != null && saved != null) {
                // A conflicting field stays a draft; the other field still saves independently.
                val label = if (aliasTaken) saved.label else SettingsRepository.serviceLabel(draft.label)
                val targetURL = if (commitURL && url != null && !urlTaken) url else saved.url
                if (saved.label != label || saved.url != targetURL) {
                    repository.updateService(saved.id, label, targetURL)
                    // updateService normalizes both, and an older release may have saved either as typed.
                    val storedLabel = SettingsRepository.serviceLabel(label)
                    val storedURL = SettingsRepository.normalizeURL(targetURL)
                    awaitSaved { state ->
                        state.services.any { it.id == saved.id && it.label == storedLabel && it.url == storedURL }
                    }
                }
            }
            val tag = normalizedLanguage
            if (voiceEnabled && tag != null && tag != repository.settings.value.voiceLanguageTag) {
                repository.updateVoiceLanguageTag(tag)
                awaitSaved { it.voiceLanguageTag == tag }
            }
            true
        }

    suspend fun addService(): Boolean =
        persist {
            val draft = service
            val url = draft?.normalizedURL
            if (draft != null && draft.id == null && url != null && !aliasTaken && !urlTaken) {
                val id = repository.addService(draft.label, url)
                awaitSaved { state -> state.services.any { it.id == id } }
                service = service?.copy(id = id)
                true
            } else {
                false
            }
        }

    /** removeService deletes the saved service, with its draft. */
    suspend fun removeService(id: String): Boolean =
        persist {
            repository.removeService(id)
            awaitSaved { state -> state.services.none { it.id == id } }
            if (service?.id == id) service = null
            sync(repository.settings.value)
            true
        }

    /** switchService makes [id] the active service, whose page Back then opens. */
    suspend fun switchService(id: String): Boolean =
        persist {
            repository.switchService(id)
            true
        }

    suspend fun setShowReasoning(enabled: Boolean): Boolean =
        persist {
            repository.updateShowReasoning(enabled)
            true
        }

    suspend fun setServerTools(mode: ServerTools): Boolean =
        persist {
            repository.updateServerTools(mode)
            true
        }

    suspend fun setShowUsageStats(enabled: Boolean): Boolean =
        persist {
            repository.updateShowUsageStats(enabled)
            true
        }

    suspend fun setShowTranscriptOnGlasses(enabled: Boolean): Boolean =
        persist {
            repository.updateShowTranscriptOnGlasses(enabled)
            true
        }

    suspend fun setShowNotificationsOnGlasses(enabled: Boolean): Boolean =
        persist {
            repository.updateShowNotificationsOnGlasses(enabled)
            true
        }

    suspend fun setShowServiceOnLockScreen(enabled: Boolean): Boolean =
        persist {
            repository.updateShowServiceOnLockScreen(enabled)
            true
        }

    suspend fun setNotificationAppBlocked(
        packageName: String,
        blocked: Boolean,
    ): Boolean =
        persist {
            repository.updateNotificationBlockedApp(packageName, blocked)
            true
        }

    // The settings flow can also end in a read failure, which never shows the saved values.
    private suspend fun awaitSaved(saved: (SettingsState) -> Boolean) {
        repository.settings.first { it.loadState != SettingsLoadState.Ready || saved(it) }
    }

    private suspend fun persist(block: suspend () -> Boolean): Boolean =
        mutex.withLock {
            if (repository.settings.value.loadState != SettingsLoadState.Ready) return@withLock false
            sync(repository.settings.value)
            try {
                val saved = block()
                error = null
                saved
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Native persistence boundary: keep the draft and report failed writes.
                error = UserText.Failure(R.string.settings_failed_save, e.describeStorageError())
                false
            }
        }
}
