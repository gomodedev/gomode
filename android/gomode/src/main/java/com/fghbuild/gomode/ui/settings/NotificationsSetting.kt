// Shows notification access, opens Android's grant page, and picks the apps whose notifications Go Mode skips.
//
// With access, Go Mode captures every app's notifications except the ones the user blocks; none are blocked
// by default. The picker lists the launchable apps the manifest's launcher <queries> make visible, the
// blocked ones, and any other app whose notifications the store holds, such as a system app, so each app
// that can reach the store can be blocked and every blocked app can be unblocked.
//
// Access is read on each resume, since the grant changes only in Android settings. Android 13 and later
// block the grant for apps installed outside an app store until the user allows restricted settings
// from App info; Android does not report whether that applies, so the hint shows while access is off.
package com.fghbuild.gomode.ui.settings

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.notifications.NotificationCaptureService
import com.fghbuild.gomode.notifications.appLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun NotificationsSetting(
    settings: SettingsState,
    onBlock: (packageName: String, blocked: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val component = remember(context) { ComponentName(context, NotificationCaptureService::class.java) }
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) }
    var granted by remember { mutableStateOf(manager.isNotificationListenerAccessGranted(component)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted = manager.isNotificationListenerAccessGranted(component) }
    var choosing by rememberSaveable { mutableStateOf(false) }

    Text(
        stringResource(R.string.settings_notifications),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.semantics { heading() },
    )
    Text(
        stringResource(if (granted) R.string.settings_notifications_logged else R.string.settings_notifications_off),
        modifier = Modifier.testTag("gomode-notifications-status"),
    )
    if (granted) {
        TextButton(
            onClick = { openAccessSettings(context, component) },
            modifier = Modifier.testTag("gomode-notifications-access"),
        ) { Text(stringResource(R.string.settings_notifications_change_access)) }
    } else {
        Button(
            onClick = { openAccessSettings(context, component) },
            modifier = Modifier.testTag("gomode-notifications-access"),
        ) { Text(stringResource(R.string.settings_notifications_allow_access)) }
        Text(
            stringResource(R.string.settings_notifications_restricted),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(
            onClick = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            },
            modifier = Modifier.testTag("gomode-notifications-app-info"),
        ) { Text(stringResource(R.string.settings_notifications_open_app_info)) }
    }
    val blockedLabels =
        remember(context, settings.notificationBlockedApps) {
            settings.notificationBlockedApps
                .map { context.packageManager.appLabel(it) }
                .sortedWith(String.CASE_INSENSITIVE_ORDER)
        }
    ListItem(
        supportingContent = {
            Text(
                if (blockedLabels.isEmpty()) {
                    stringResource(R.string.settings_notifications_all_apps)
                } else {
                    stringResource(R.string.settings_notifications_all_except, blockedLabels.joinToString())
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("gomode-notification-apps-summary"),
            )
        },
        trailingContent = {
            IconButton(
                onClick = { choosing = true },
                enabled = settings.loadState == SettingsLoadState.Ready,
                modifier = Modifier.testTag("gomode-notification-apps"),
            ) {
                Icon(
                    painterResource(R.drawable.ic_settings),
                    contentDescription = stringResource(R.string.settings_notifications_choose_apps),
                )
            }
        },
    ) {
        Text(stringResource(R.string.settings_notifications_apps))
    }
    Text(
        stringResource(R.string.settings_notifications_trust),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("gomode-notification-apps-trust"),
    )
    if (choosing) {
        NotificationAppsDialog(settings.notificationBlockedApps, onBlock, onDismiss = { choosing = false })
    }
}

private data class AppChoice(
    val packageName: String,
    val label: String,
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun NotificationAppsDialog(
    blocked: Set<String>,
    onBlock: (packageName: String, blocked: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // Rows keep the order they opened with, blocked apps first, so a toggled app stays under the finger.
    val openedWith = remember { blocked }
    val notifying =
        remember {
            (context.applicationContext as GoModeApplication)
                .phoneNotifications.notifications.value
                .map { it.packageName }
        }
    val apps by
        produceState<List<AppChoice>?>(null, context) {
            value =
                withContext(Dispatchers.IO) {
                    val pm = context.packageManager
                    val launchable =
                        pm
                            .queryIntentActivities(
                                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                                PackageManager.ResolveInfoFlags.of(0),
                            ).map { it.activityInfo.packageName }
                    (launchable + openedWith + notifying)
                        .distinct()
                        .filter { it != context.packageName }
                        .map { AppChoice(it, pm.appLabel(it)) }
                        .sortedWith(
                            compareBy<AppChoice> { it.packageName !in openedWith }
                                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label },
                        )
                }
        }
    var filter by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        // Dialogs open their own window, which does not inherit the screen's flag.
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        title = { Text(stringResource(R.string.settings_notifications_apps_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    placeholder = { Text(stringResource(R.string.settings_notifications_search_apps)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("gomode-notification-apps-search"),
                )
                val loaded = apps
                if (loaded == null) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
                } else {
                    val shown = loaded.filter { it.label.contains(filter.trim(), ignoreCase = true) }
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp).testTag("gomode-notification-apps-list")) {
                        items(shown, key = { it.packageName }) { app ->
                            val isBlocked = app.packageName in blocked
                            // On reads the app's notifications, as Android's own per-app switches do.
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .testTag("gomode-notification-app-${app.packageName}")
                                        .toggleable(
                                            value = !isBlocked,
                                            role = Role.Switch,
                                            onValueChange = { reads -> onBlock(app.packageName, !reads) },
                                        ),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (isBlocked) {
                                        Text(
                                            stringResource(R.string.settings_notifications_blocked),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Switch(checked = !isBlocked, onCheckedChange = null)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("gomode-notification-apps-done")) {
                Text(stringResource(R.string.settings_done))
            }
        },
    )
}

// The per-app page needs Android 11; fall back to the list should a vendor build lack it.
private fun openAccessSettings(
    context: Context,
    component: ComponentName,
) {
    val detail =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
    try {
        context.startActivity(detail)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
}
