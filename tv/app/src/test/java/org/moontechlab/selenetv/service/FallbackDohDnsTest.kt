package org.moontechlab.selenetv.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class FallbackDohDnsTest {

    @Test
    fun systemHealthyAndGlobalDohOff_skipsDoh() {
        var dohCalls = 0
        val dns = FallbackDohDns(
            systemLookup = { host ->
                assertEquals("api5-normal-sinfonlineb.fqnovel.com", host)
                listOf(InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)))
            },
            dohLookup = { _, _ ->
                dohCalls++
                listOf(InetAddress.getByAddress(byteArrayOf(9, 9, 9, 9)))
            },
            isGlobalDohEnabled = { false },
            preferredProvider = { DohProvider.ALI },
        )

        val addrs = dns.lookup("api5-normal-sinfonlineb.fqnovel.com")
        assertEquals(listOf("1.2.3.4"), addrs.map { it.hostAddress })
        assertEquals(0, dohCalls)
    }

    @Test
    fun systemBlockedUnknownHost_rescuesViaDohAndCachesResult() {
        var dohCalls = 0
        var clockMs = 1_000L
        val dns = FallbackDohDns(
            systemLookup = { throw UnknownHostException("Unable to resolve host \"log.snssdk.com\"") },
            dohLookup = { _, _ ->
                dohCalls++
                listOf(InetAddress.getByAddress(byteArrayOf(36, 152.toByte(), 44, 96)))
            },
            isGlobalDohEnabled = { false },
            preferredProvider = { DohProvider.ALI },
            nowMs = { clockMs },
        )

        val first = dns.lookup("log.snssdk.com")
        clockMs += 10_000L
        val second = dns.lookup("log.snssdk.com")

        assertEquals(listOf("36.152.44.96"), first.map { it.hostAddress })
        assertEquals(first, second)
        assertEquals(1, dohCalls)
    }

    @Test
    fun systemSinkholeLoopbackOrZero_filtersAndRescuesViaDoh() {
        var dohCalls = 0
        val dns = FallbackDohDns(
            systemLookup = {
                listOf(
                    InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)),
                    InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
                )
            },
            dohLookup = { _, _ ->
                dohCalls++
                listOf(InetAddress.getByAddress(byteArrayOf(110, 242.toByte(), 68, 66)))
            },
            isGlobalDohEnabled = { false },
            preferredProvider = { DohProvider.ALI },
        )

        val addrs = dns.lookup("log.snssdk.com")
        assertEquals(listOf("110.242.68.66"), addrs.map { it.hostAddress })
        assertEquals(1, dohCalls)
    }

    @Test
    fun primaryDohFails_fallsBackToAliAndDnspod() {
        val attempted = mutableListOf<DohProvider>()
        val dns = FallbackDohDns(
            systemLookup = { throw UnknownHostException("blocked") },
            dohLookup = { provider, _ ->
                attempted.add(provider)
                if (provider == DohProvider.DNSPOD) {
                    listOf(InetAddress.getByAddress(byteArrayOf(223.toByte(), 5, 5, 5)))
                } else {
                    emptyList()
                }
            },
            isGlobalDohEnabled = { false },
            preferredProvider = { DohProvider.CLOUDFLARE },
        )

        val addrs = dns.lookup("log.snssdk.com")
        assertEquals(listOf("223.5.5.5"), addrs.map { it.hostAddress })
        assertEquals(listOf(DohProvider.CLOUDFLARE, DohProvider.ALI, DohProvider.DNSPOD), attempted)
    }

    @Test
    fun allDohFail_triggersCooldownAndRethrowsUnknownHost() {
        var dohCalls = 0
        var clockMs = 5_000L
        val dns = FallbackDohDns(
            systemLookup = { throw UnknownHostException("blocked") },
            dohLookup = { _, _ ->
                dohCalls++
                emptyList()
            },
            isGlobalDohEnabled = { false },
            preferredProvider = { DohProvider.ALI },
            nowMs = { clockMs },
        )

        assertThrows(UnknownHostException::class.java) { dns.lookup("log.snssdk.com") }
        val callsAfterFirstFail = dohCalls

        // Within 60s cooldown, no extra DoH lookups are issued
        clockMs += 10_000L
        assertThrows(UnknownHostException::class.java) { dns.lookup("log.snssdk.com") }
        assertEquals(callsAfterFirstFail, dohCalls)
    }
}
