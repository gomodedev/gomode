// Settings drafts for tests that show SettingsScreen without a ServiceShellOwner, which holds them in the app.
package com.fghbuild.gomode.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.fghbuild.gomode.data.SettingsRepository

@Composable
internal fun rememberSettingsEdits(repository: SettingsRepository): SettingsEdits {
    val scope = rememberCoroutineScope()
    return remember(repository) { SettingsEdits(repository, scope) }
}
