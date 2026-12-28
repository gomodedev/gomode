// Tests that a failure's cause and Details word in the resources' language: the Retry-After wait and request ID.
package com.fghbuild.gomode.errors

import android.content.res.Configuration
import android.content.res.Resources
import com.fghbuild.gomode.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class UserTextTest {
    private fun resources(tag: String): Resources {
        val configuration = Configuration(RuntimeEnvironment.getApplication().resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(tag))
        return RuntimeEnvironment.getApplication().createConfigurationContext(configuration).resources
    }

    private fun limited(seconds: Long) =
        ErrorDescription(ErrorCause.RATE_LIMITED, server = ServerFailure(429, retryAfterSeconds = seconds))

    @Test
    fun aRetryAfterWaitReadsInTheLargestWholeUnitOfTheLanguage() {
        val en = resources("en")
        assertEquals("Too many requests. Try again in 30 seconds.", limited(30).causeText(en))
        assertEquals("Too many requests. Try again in 2 minutes.", limited(61).causeText(en))
        assertEquals("Too many requests. Try again in 1 hour.", limited(3_600).causeText(en))
        assertEquals(
            "Zu viele Anfragen. Versuchen Sie es in 10 Minuten erneut.",
            limited(600).causeText(resources("de")),
        )
        assertEquals("Too many requests. Try again later.", ErrorDescription(ErrorCause.RATE_LIMITED).causeText(en))
    }

    // Go Mode has no Italian strings: the sentence and its wait both read in English.
    @Test
    fun aWaitReadsInTheStringsLanguageOnAPhoneInAnotherOne() {
        assertEquals("Too many requests. Try again in 2 minutes.", limited(120).causeText(resources("it")))
    }

    @Test
    fun detailsShowTheCodeAndMessageThenATranslatedRequestId() {
        val failure =
            ErrorDescription(ErrorCause.SERVER, server = ServerFailure(500, "INTERNAL", "database is locked", "req-1"))
        assertEquals("INTERNAL: database is locked\nRequest ID: req-1", failure.details(resources("en")))
        assertEquals("INTERNAL: database is locked\nAnfrage-ID: req-1", failure.details(resources("de")))
        val en = resources("en")
        assertEquals("HTTP 502", ErrorDescription(ErrorCause.UNAVAILABLE, server = ServerFailure(502)).details(en))
        assertEquals(
            "NOT_FOUND",
            ErrorDescription(ErrorCause.NOT_FOUND, server = ServerFailure(404, "NOT_FOUND")).details(en),
        )
        assertEquals(
            "IllegalStateException: x",
            ErrorDescription(ErrorCause.UNEXPECTED, "IllegalStateException: x").details(en),
        )
        assertNull(ErrorDescription(ErrorCause.NETWORK).details(en))
    }

    @Test
    fun aRemoteFailureAddsNoCauseSentenceAndShowsItsTextAsDetails() {
        val en = resources("en")
        val reported =
            UserText.Failure(
                R.string.voice_gateway_reported,
                ErrorDescription(ErrorCause.REMOTE, "llm: oom"),
            )
        assertEquals("The voice gateway reported a problem.", reported.resolve(en))
        assertEquals("llm: oom", reported.details(en))
    }
}
