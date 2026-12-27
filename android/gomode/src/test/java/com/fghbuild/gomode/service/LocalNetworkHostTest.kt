// Tests which service hosts the local network hint may name: address literals and .local names, which need no
// lookup.
package com.fghbuild.gomode.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalNetworkHostTest {
    @Test
    fun onlyLocalNetworkAddressesQualify() =
        runBlocking {
            val hosts =
                listOf(
                    "10.0.2.2" to true,
                    "172.16.0.1" to true,
                    "192.168.1.20" to true,
                    "169.254.1.1" to true,
                    "[fe80::1]" to true,
                    "[fd12:3456::1]" to true,
                    "printer.local" to true,
                    "127.0.0.1" to false,
                    "[::1]" to false,
                    // Tailscale's shared address space.
                    "100.101.102.103" to false,
                    "203.0.113.1" to false,
                    "[2001:db8::1]" to false,
                )
            for ((host, expected) in hosts) {
                assertEquals(host, expected, mayBeLocalNetworkHost(host))
            }
        }
}
