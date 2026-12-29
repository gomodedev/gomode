// App text in English, for unit and instrumented tests to compare with what users read.
package com.fghbuild.gomode

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.test.core.app.ApplicationProvider
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.userText

/** The English R.string.voice_activity_listening that the glasses show beside the microphone. */
internal const val VOICE_LISTENING_TEXT = "Listening…"

/** The English R.string.glasses_greeting that the glasses show once they connect. */
internal const val GREETING = "Go Mode connected"

/** The app's resources; Robolectric's default locale and the instrumented tests' device are English. */
internal val englishResources: Resources
    get() = ApplicationProvider.getApplicationContext<Context>().resources

/** This text as an English-locale user reads it, or empty for null. */
internal fun UserText?.english(): String = this?.resolve(englishResources).orEmpty()

/** The app string [id] with [args], for tests that check which message shows rather than its wording. */
internal fun english(
    @StringRes id: Int,
    vararg args: Any,
): String = userText(id, *args).english()

/** The sentence for [action] failing because of [cause]. */
internal fun englishFailure(
    @StringRes action: Int,
    cause: ErrorCause,
): String = UserText.Failure(action, ErrorDescription(cause)).english()
