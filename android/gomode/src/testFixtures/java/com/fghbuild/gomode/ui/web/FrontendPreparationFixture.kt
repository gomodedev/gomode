// Signs pages in and completes their authenticated frontend preparation, for fixtures without a live frontend document.
package com.fghbuild.gomode.ui.web

import android.net.Uri
import org.json.JSONObject

// Acknowledges the current document's request and publishes it ready, as a prepared frontend would.
internal fun completeFrontendPreparation(entry: ServiceShellSession) {
    entry.invalidateIdentity()
    val state = entry.frontendPreparation
    val request = JSONObject().put("frontendDocument", state.document).put("frontendRequest", "fixture")
    val ack = JSONObject(checkNotNull(state.acknowledge(request)))
    state.update(
        JSONObject().put("document", state.document).put("token", ack.getString("frontendToken")).put("ready", true),
    ) {}
}

// Signs [entry]'s user in, with [bearer] when given and through native access otherwise, then loads and prepares it.
internal fun prepareSignedInPage(
    entry: ServiceShellSession,
    bearer: String? = null,
) {
    entry.bearerStore.onNavigation(entry.key.url)
    val auth = bearer?.let { """{"bearerToken":"$it"}""" } ?: """{"authChanged":true,"nativeAccess":true}"""
    check(entry.bearerStore.receive(Uri.parse(entry.key.url), true, entry.key.url, auth))
    entry.updateLoad(WebShellLoadState.Ready)
    completeFrontendPreparation(entry)
}
