// Text for the user that resolves against the current locale where it renders, so state never holds a language.
package com.fghbuild.gomode.errors

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources
import com.fghbuild.gomode.R

/** Text for the user, kept as resources and arguments until a surface resolves it in its locale. */
sealed interface UserText {
    fun resolve(resources: Resources): String

    /** A string resource; an argument that is a UserText resolves first. */
    data class Resource(
        @param:StringRes val id: Int,
        val args: List<Any> = emptyList(),
    ) : UserText {
        override fun resolve(resources: Resources): String =
            if (args.isEmpty()) {
                resources.getString(id)
            } else {
                resources.getString(id, *args.map { if (it is UserText) it.resolve(resources) else it }.toTypedArray())
            }
    }

    /** The sentence naming what failed, then the [error]'s cause sentence, when there is an error. */
    data class Failure(
        @param:StringRes val action: Int,
        val error: ErrorDescription?,
    ) : UserText {
        override fun resolve(resources: Resources): String {
            val actionText = resources.getString(action)
            val cause = error?.causeText(resources) ?: return actionText
            return "$actionText $cause"
        }
    }
}

/** A string resource [id] with [args] as UserText. */
internal fun userText(
    @StringRes id: Int,
    vararg args: Any,
): UserText = UserText.Resource(id, args.toList())

/** The sentence of this failure's cause. */
internal fun ErrorDescription.causeText(resources: Resources): String {
    if (cause == ErrorCause.RATE_LIMITED && retryAfterSeconds != null) {
        val seconds = retryAfterSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return resources.getQuantityString(R.plurals.error_rate_limited_for, seconds, seconds)
    }
    return resources.getString(cause.text)
}

/** Resolves this text in the composition's locale, again when the configuration changes. */
@Composable
@ReadOnlyComposable
internal fun UserText.text(): String = resolve(LocalResources.current)
