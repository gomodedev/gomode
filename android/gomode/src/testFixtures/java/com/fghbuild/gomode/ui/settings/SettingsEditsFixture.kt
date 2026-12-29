// Settings drafts for tests that show SettingsScreen without a ServiceShellOwner, which holds them in the app.
package com.fghbuild.gomode.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState

@Composable
internal fun rememberSettingsEdits(
    repository: SettingsRepository,
    settings: SettingsState,
): SettingsEdits {
    val scope = rememberCoroutineScope()
    val edits = remember(repository) { SettingsEdits(repository, settings, scope) }
    SyncSettingsEdits(edits, settings)
    return edits
}
