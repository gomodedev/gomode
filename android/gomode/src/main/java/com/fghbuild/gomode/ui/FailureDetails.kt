// Collapsed disclosure of a failure's raw detail, which users running their own service read and copy to fix it.
package com.fghbuild.gomode.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fghbuild.gomode.R
import com.fghbuild.gomode.service.ServiceFailure
import kotlinx.coroutines.launch

// A server's error text has no length bound; Copy keeps all of it.
private const val DETAIL_MAX_LINES = 12

/**
 * A Details control that expands to the [failure]'s detail, selectable, beside a control that copies it, or nothing
 * when the failure has no detail. Each failure surface uses it, so the shell card, a service card, and the Voice
 * section disclose detail alike. Test tags derive from [tag]: the control itself, "$tag-text", and "$tag-copy".
 */
@Composable
internal fun FailureDetails(
    failure: ServiceFailure,
    serviceID: String?,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val detail = failure.detail ?: return
    // Keyed on the cause and the service, never the text: a retry's detail differs (a new source port) and must not
    // collapse it, while another cause or service starts collapsed.
    var expanded by rememberSaveable(failure.cause, serviceID) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // No start padding, so the label aligns with the cause above it; the height keeps the native touch target.
        TextButton(
            onClick = { expanded = !expanded },
            contentPadding = PaddingValues(end = 8.dp),
            modifier =
                Modifier.heightIn(min = 48.dp).testTag(tag).semantics {
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                },
        ) {
            Text("Details")
            Icon(
                painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
                contentDescription = null,
            )
        }
        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f)) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = DETAIL_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("$tag-text"),
                    )
                }
                IconButton(
                    onClick = {
                        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Details", detail))) }
                    },
                    modifier = Modifier.testTag("$tag-copy"),
                ) {
                    Icon(painterResource(R.drawable.ic_content_copy), contentDescription = "Copy details")
                }
            }
        }
    }
}
