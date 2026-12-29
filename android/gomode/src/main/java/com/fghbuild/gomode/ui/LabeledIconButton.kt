// An icon button whose name shows in a tooltip, for actions that an icon conveys without words.
package com.fghbuild.gomode.ui

import androidx.annotation.DrawableRes
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource

/** An icon button that [label] names for accessibility and, on a long press, in a tooltip. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LabeledIconButton(
    @DrawableRes iconRes: Int,
    label: String,
    tag: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag(tag)) {
            // Read inside the button, whose content color dims while it is disabled.
            Icon(painterResource(iconRes), contentDescription = label, tint = tint ?: LocalContentColor.current)
        }
    }
}
