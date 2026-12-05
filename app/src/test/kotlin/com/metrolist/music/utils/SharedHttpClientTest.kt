package com.metrolist.music.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class SharedHttpClientTest {
    @Test
    fun `resilient dns caches system result within ttl and refreshes after expiry`() {
        var now = 1_000L
        var systemCalls = 0
        var dohCalls = 0
        val dns =
            SharedHttpClient.ResilientDns(
                systemLookup = {
                    systemCalls++
                    listOf(InetAddress.getByName(if (systemCalls == 1) "34.149.250.49" else "34.149.250.50"))
                },
                dohLookup = {
                    dohCalls++
                    emptyList()
                },
                clockMs = { now },
            )

        assertEquals(listOf(InetAddress.getByName("34.149.250.49")), dns.lookup("amp.shazam.com"))
        now += 30_000L
        assertEquals(listOf(InetAddress.getByName("34.149.250.49")), dns.lookup("amp.shazam.com"))
        assertEquals(1, systemCalls)
        assertEquals(0, dohCalls)

        now += 70_000L
        assertEquals(listOf(InetAddress.getByName("34.149.250.50")), dns.lookup("amp.shazam.com"))
        assertEquals(2, systemCalls)
    }

    @Test
    fun `resilient dns falls back to doh when system dns returns poisoned loopback or fails`() {
        var systemCalls = 0
        var dohCalls = 0
        val cleanIp = InetAddress.getByName("34.149.250.49")
        val dns =
            SharedHttpClient.ResilientDns(
                systemLookup = {
                    systemCalls++
                    if (systemCalls == 1) {
                        listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("0.0.0.0"))
                    } else {
                        throw UnknownHostException("timeout")
                    }
                },
                dohLookup = {
                    dohCalls++
                    listOf(cleanIp)
                },
                clockMs = { 10_000L },
            )

        assertEquals(listOf(cleanIp), dns.lookup("amp.shazam.com"))
        assertEquals(1, systemCalls)
        assertEquals(1, dohCalls)

        dns.clearAll()
        assertEquals(listOf(cleanIp), dns.lookup("other.example.com"))
        assertEquals(2, systemCalls)
        assertEquals(2, dohCalls)
    }

    @Test
    fun `resilient dns preserves fake ip addresses for vpn tun compatibility`() {
        val fakeIp = InetAddress.getByName("198.18.0.42")
        var dohCalls = 0
        val dns =
            SharedHttpClient.ResilientDns(
                systemLookup = { listOf(fakeIp) },
                dohLookup = {
                    dohCalls++
                    emptyList()
                },
                clockMs = { 5_000L },
            )

        assertEquals(listOf(fakeIp), dns.lookup("amp.shazam.com"))
        assertEquals(0, dohCalls)
    }

    @Test
    fun `markHostDegraded invalidates cache and prefers doh on next lookup`() {
        var now = 1_000L
        val badIp = InetAddress.getByName("203.0.113.10")
        val dohIp = InetAddress.getByName("34.149.250.49")
        var systemCalls = 0
        var dohCalls = 0
        val dns =
            SharedHttpClient.ResilientDns(
                systemLookup = {
                    systemCalls++
                    listOf(badIp)
                },
                dohLookup = {
                    dohCalls++
                    listOf(dohIp)
                },
                clockMs = { now },
            )

        assertEquals(listOf(badIp), dns.lookup("amp.shazam.com"))
        dns.markHostDegraded("amp.shazam.com")
        now += 100L
        assertEquals(listOf(dohIp), dns.lookup("amp.shazam.com"))
        assertEquals(1, systemCalls)
        assertEquals(1, dohCalls)
    }

    @Test
    fun `resilient dns falls back to expired cache before failing`() {
        var now = 1_000L
        val cachedIp = InetAddress.getByName("34.149.250.49")
        var failSystem = false
        val dns =
            SharedHttpClient.ResilientDns(
                systemLookup = {
                    if (failSystem) throw UnknownHostException("offline")
                    listOf(cachedIp)
                },
                dohLookup = { emptyList() },
                clockMs = { now },
            )

        assertEquals(listOf(cachedIp), dns.lookup("amp.shazam.com"))
        now += 120_000L
        failSystem = true
        assertEquals(listOf(cachedIp), dns.lookup("amp.shazam.com"))

        dns.clearAll()
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("amp.shazam.com")
        }
    }

    @Test
    fun `parseDohAnswerIps extracts type 1 public ipv4 and filters cnames and blackholes`() {
        val sampleJson =
            """
            {
              "Status": 0,
              "Answer": [
                {"name": "amp.shazam.com.", "TTL": 120, "type": 5, "data": "amp-prod.shazamcloud.com."},
                {"name": "amp-prod.shazamcloud.com.", "TTL": 120, "type": 1, "data": "127.0.0.1"},
                {"name": "amp-prod.shazamcloud.com.", "TTL": 120, "type": 1, "data": "0.0.0.0"},
                {"name": "amp-prod.shazamcloud.com.", "TTL": 120, "type": 1, "data": "34.149.250.49"}
              ]
            }
            """.trimIndent()

        val parsed = SharedHttpClient.parseDohAnswerIps(sampleJson)
        assertTrue(parsed == listOf(InetAddress.getByName("34.149.250.49")))
    }
}
