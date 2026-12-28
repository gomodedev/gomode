// Text for the user that resolves against the current locale where it renders, so state never holds a language.
package com.fghbuild.gomode.errors

import android.content.res.Resources
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources
import com.fghbuild.gomode.R
import java.util.Locale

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
            val cause = error?.causeText(resources)
            return if (cause.isNullOrEmpty()) actionText else "$actionText $cause"
        }
    }
}

/** The technical details that a collapsed Details shows for this text's failure; null without any. */
internal fun UserText.details(resources: Resources): String? = (this as? UserText.Failure)?.error?.details(resources)

/** A string resource [id] with [args] as UserText. */
internal fun userText(
    @StringRes id: Int,
    vararg args: Any,
): UserText = UserText.Resource(id, args.toList())

/** The sentence of this failure's cause; empty for [ErrorCause.REMOTE], whose text is its detail. */
internal fun ErrorDescription.causeText(resources: Resources): String {
    val wait = server?.retryAfterSeconds
    if (cause == ErrorCause.RATE_LIMITED && wait != null) {
        return resources.getString(
            R.string.error_rate_limited_for,
            // The strings' own language, not the device's: a phone in a language Go Mode lacks reads English strings.
            formatWait(wait, Locale.forLanguageTag(resources.getString(R.string.error_locale))),
        )
    }
    return cause.text?.let(resources::getString).orEmpty()
}

/**
 * The technical details of this failure in [resources]' locale: for a server answer, its code and message, or its
 * status without the error model, then its request ID; otherwise [ErrorDescription.detail].
 */
internal fun ErrorDescription.details(resources: Resources): String? {
    val server = server ?: return detail
    val head =
        when {
            server.code == null -> "HTTP ${server.status}"
            server.message == null -> server.code
            else -> "${server.code}: ${server.message}"
        }
    return server.requestId?.let { "$head\n${resources.getString(R.string.error_request_id, it)}" } ?: head
}

/** A wait of [seconds] in the largest whole unit that does not shorten it, in [locale]: "30 seconds", "2 minutes". */
internal fun formatWait(
    seconds: Long,
    locale: Locale,
): String {
    val measure =
        when {
            seconds < 60 -> Measure(seconds, MeasureUnit.SECOND)
            seconds < 3_600 -> Measure((seconds + 59) / 60, MeasureUnit.MINUTE)
            else -> Measure((seconds + 3_599) / 3_600, MeasureUnit.HOUR)
        }
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE).format(measure)
}

/** The technical details of this failure in the composition's locale. */
@Composable
@ReadOnlyComposable
internal fun ErrorDescription.details(): String? = details(LocalResources.current)

/** Resolves this text in the composition's locale, again when the configuration changes. */
@Composable
@ReadOnlyComposable
internal fun UserText.text(): String = resolve(LocalResources.current)
