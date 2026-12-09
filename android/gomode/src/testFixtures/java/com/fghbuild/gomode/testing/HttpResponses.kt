// Builds the HTTP responses that fake services and gateways answer with.
package com.fghbuild.gomode.testing

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse

internal fun jsonResponse(body: String): MockResponse =
    MockResponse().setHeader("Content-Type", "application/json").setBody(body)

// The handshake a fake gateway socket reports on open; sessions do not read it.
internal fun upgradeResponse(): Response =
    Response
        .Builder()
        .request(Request.Builder().url("https://gateway.invalid").build())
        .protocol(Protocol.HTTP_1_1)
        .code(101)
        .message("Switching Protocols")
        .build()
