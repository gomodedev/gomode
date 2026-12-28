// Renders voice problems as one line or a bulleted list beside one X that clears them all.
package com.fghbuild.gomode.voice

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.details
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.ui.FailureDetails
import com.fghbuild.gomode.ui.LocalNetworkHint

/** The list shows the newest problems up to this count, like the browser's. */
private const val MAX_SHOWN_VOICE_ISSUES = 3

/**
 * Longer problem messages, such as one quoting a long server label, are cut with "…"; TalkBack reads the full text.
 * The cap leaves room for the longest catalog sentence, in German, followed by a cause.
 */
internal const val MAX_VOICE_ISSUE_CHARS = 240

private val DismissTarget = 48.dp

/**
 * One problem renders as a line; several as a bulleted list, oldest first. The X calls [onDismiss],
 * which resolves every problem in [issues], shown or not. The X stays beside the first line while
 * problems wrap below it. A VoiceIssue.localNetworkHint problem shows the local network hint below its text,
 * which opens [onOpenAppSettings] unless it is null, as above keyguard, where the settings cannot open.
 */
@Composable
internal fun VoiceIssueList(
    issues: List<VoiceIssue>,
    onDismiss: () -> Unit,
    onOpenAppSettings: (() -> Unit)?,
    contentInset: Dp,
) {
    val shown = issues.takeLast(MAX_SHOWN_VOICE_ISSUES)
    if (shown.isEmpty()) return
    val style = MaterialTheme.typography.bodyMedium
    // Center the first line on the X.
    val firstLineInset =
        with(LocalDensity.current) { ((DismissTarget - style.lineHeight.toDp()) / 2).coerceAtLeast(0.dp) }
    val bulleted = shown.size > 1
    Row(
        Modifier.fillMaxWidth().padding(horizontal = contentInset).testTag("gomode-voice-issues"),
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            Modifier
                .weight(1f)
                .padding(top = firstLineInset, bottom = 8.dp)
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    if (bulleted) collectionInfo = CollectionInfo(rowCount = shown.size, columnCount = 1)
                },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (issue in shown) {
                key(issue.key) {
                    Row(Modifier.testTag("gomode-voice-issue")) {
                        if (bulleted) {
                            Text(
                                "•",
                                style = style,
                                color = MaterialTheme.colorScheme.error,
                                modifier =
                                    Modifier
                                        .padding(end = 8.dp)
                                        .semantics { hideFromAccessibility() }
                                        .testTag("gomode-voice-issue-bullet"),
                            )
                        }
                        val message = issue.message.text()
                        val cut = cutVoiceIssueMessage(message)
                        // TalkBack reads a cut message in full.
                        val full =
                            if (cut == message) {
                                Modifier
                            } else {
                                Modifier.semantics { contentDescription = message }
                            }
                        Column(Modifier.weight(1f)) {
                            Text(
                                cut,
                                style = style,
                                color = MaterialTheme.colorScheme.error,
                                modifier = full.testTag("gomode-voice-issue-message"),
                            )
                            if (issue.localNetworkHint) {
                                LocalNetworkHint(
                                    onOpenAppSettings,
                                    Modifier.testTag("gomode-voice-issue-local-network"),
                                )
                            }
                            FailureDetails(
                                issue.message.details(LocalResources.current),
                                listOf(issue.key),
                                tag = "gomode-voice-issue-details",
                            )
                        }
                    }
                }
            }
        }
        IconButton(onClick = onDismiss, modifier = Modifier.testTag("gomode-voice-issues-dismiss")) {
            Icon(
                painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.voice_dismiss_errors),
            )
        }
    }
}

private fun cutVoiceIssueMessage(message: String): String =
    if (message.length <= MAX_VOICE_ISSUE_CHARS) message else "${message.take(MAX_VOICE_ISSUE_CHARS - 1).trimEnd()}…"
