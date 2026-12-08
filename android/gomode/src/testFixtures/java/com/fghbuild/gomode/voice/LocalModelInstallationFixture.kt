// Supplies explicit model installation states, and a model owner without installed models, for voice fixtures.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.data.LocalLlmModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow

internal fun localModelInstallation(
    state: ModelDownloadState,
): MutableStateFlow<Map<LocalLlmModel, ModelDownloadState>> =
    MutableStateFlow(LocalLlmModel.entries.associateWith { state })

// Preparation stops at the missing installation, before it would create an engine.
internal fun uninstalledLocalModels(ioDispatcher: CoroutineDispatcher = Dispatchers.IO): LocalModelOwner =
    LocalModelOwner(localModelInstallation(ModelDownloadState.Missing(0)), ioDispatcher) { model ->
        error("$model is not installed, so this owner never creates its engine")
    }
