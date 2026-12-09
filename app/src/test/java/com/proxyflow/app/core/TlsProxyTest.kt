package com.proxyflow.app.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** HTTPS proxies and SOCKS5 over TLS against real in-process TLS servers (self-signed "proxy.test"). */
class TlsProxyTest {
    private val lo = InetAddress.getByName("127.0.0.1")
    private val socks = SocksUdpTest()
    private val closeables = mutableListOf<AutoCloseable>()
    @After fun tearDown() { socks.tearDown(); closeables.forEach { runCatching { it.close() } } }

    private fun target204(): Int {
        val ss = ServerSocket(0, 50, lo); closeables += ss
        thread(isDaemon = true) {
            while (!ss.isClosed) {
                val c = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { c.use {
                    val i = it.getInputStream(); var last = 0
                    while (true) { val b = i.read(); if (b < 0) break; last = (last shl 8) or b; if (last == 0x0D0A0D0A) break }
                    it.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                } }
            }
        }
        return ss.localPort
    }

    /** HTTPS proxy: TLS listener that accepts CONNECT (with Basic auth) and pipes to the target. */
    private fun httpsProxy(user: String, pass: String): Int {
        val ss = TestCerts.serverFactory.createServerSocket(0, 50, lo); closeables += ss
        thread(isDaemon = true) {
            while (!ss.isClosed) {
                val c = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching {
                    val inp = c.getInputStream(); val sb = StringBuilder(); var last = 0
                    while (true) { val b = inp.read(); if (b < 0) break; sb.append(b.toChar()); last = (last shl 8) or b; if (last == 0x0D0A0D0A) break }
                    val head = sb.toString()
                    val expected = "Basic " + java.util.Base64.getEncoder().encodeToString("$user:$pass".toByteArray())
                    if (!head.lines().any { it.equals("Proxy-Authorization: $expected", true) }) {
                        c.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray()); c.close(); return@thread
                    }
                    val t = head.lineSequence().first().split(' ')[1]
                    val dest = Socket("127.0.0.1", t.substringAfterLast(':').toInt())
                    c.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                    thread(isDaemon = true) { runCatching { c.getInputStream().copyTo(dest.getOutputStream()) } }
                    runCatching { dest.getInputStream().copyTo(c.getOutputStream()); c.getOutputStream().flush() }
                    c.close()
                } }
            }
        }
        return ss.localPort
    }

    @Test fun httpsProxyWithPinnedCertificate() {
        val t = target204(); val port = httpsProxy("bob", "pw")
        val s = HttpConnectClient.connect("127.0.0.1", port, "bob", "pw", "target.test", t, 4000, TestCerts.pinned())
        assertEquals(204, HttpProbe.get(s, "target.test", "/generate_204", tls = false, port = t).code)
    }

    @Test fun httpsProxyWrongPasswordStill407() {
        val port = httpsProxy("bob", "pw")
        try { HttpConnectClient.connect("127.0.0.1", port, "bob", "nope", "x.test", 80, 4000, TestCerts.pinned()); fail() }
        catch (e: ProxyException) { assertEquals(ProxyException.Kind.AUTH, e.kind) }
    }

    @Test fun wrongPinIsRejected() {
        val port = httpsProxy("bob", "pw")
        try {
            HttpConnectClient.connect("127.0.0.1", port, "bob", "pw", "x.test", 80, 4000, TlsOptions("proxy.test", TlsClient.parsePins("00".repeat(32))))
            fail()
        } catch (e: ProxyException) { assertTrue(e.message, e.message!!.contains("pinned SHA-256")) }
    }

    @Test fun selfSignedWithoutPinIsRejected() {
        val port = httpsProxy("bob", "pw")
        try { HttpConnectClient.connect("127.0.0.1", port, "bob", "pw", "x.test", 80, 4000, TlsOptions("proxy.test")); fail() }
        catch (e: ProxyException) { assertTrue(e.message, e.message!!.contains("TLS handshake failed")) }
    }

    @Test fun socks5OverTlsWithUdp() {
        val port = socks.socksServer(null, user = "alice", pass = "s3cret", ssf = TestCerts.serverFactory)
        val r = Socks5Client.udpTest("127.0.0.1", port, "alice", "s3cret", 4000, socks.echoServer(), tls = TestCerts.pinned())
        assertTrue(r.error, r.ok)
        Socks5Client.connect("127.0.0.1", port, "alice", "s3cret", "example.com", 80, 4000, TestCerts.pinned()).close()
    }

    @Test fun bridgeSpeaksTlsUpstreamAndPlainLocally() {
        // Server behind NAT (announces an unreachable relay) *and* over TLS — the bridge handles both.
        val port = socks.socksServer("10.255.255.1", user = "alice", pass = "s3cret", ssf = TestCerts.serverFactory)
        val bridge = SocksBridge(lo, port, TestCerts.pinned(), udpRelay = lo).start()
        try {
            val r = Socks5Client.udpTest("127.0.0.1", bridge.port, "alice", "s3cret", 4000, socks.echoServer())
            assertTrue(r.error, r.ok); assertFalse(r.needsFix)
            Socks5Client.connect("127.0.0.1", bridge.port, "alice", "s3cret", "example.com", 80, 4000).close()
        } finally { bridge.stop() }
    }

    @Test fun pinsAcceptOpenSslFormat() {
        val colon = TestCerts.sha256.chunked(2).joinToString(":") { it.uppercase() }
        assertTrue(TlsClient.parsePins(colon).single().contentEquals(TlsClient.parsePins(TestCerts.sha256).single()))
        assertTrue(runCatching { TlsClient.parsePins("abc") }.isFailure)
    }

    @Test fun tlsLinks() {
        val h = LinkCodec.parse("https://u:p@proxy.example.com:443#H")
        assertEquals(com.proxyflow.app.data.Security.TLS, h.security)
        assertEquals("proxy.example.com", h.sni)
        assertTrue(LinkCodec.export(h).startsWith("https://u:p@proxy.example.com:443"))
        assertEquals(h, LinkCodec.parse(LinkCodec.export(h)))
        val s = LinkCodec.parse("socks5+tls://1.2.3.4:1443?sni=proxy.test&pcs=${TestCerts.sha256}#S")
        assertEquals(com.proxyflow.app.data.Security.TLS, s.security)
        assertEquals("proxy.test", s.sni)
        val again = LinkCodec.parse(LinkCodec.export(s))
        assertEquals(s, again)
        assertTrue(LinkCodec.export(s).contains("security=tls"))
        assertTrue(ProfileValidator.validate(s).isEmpty())
        assertFalse(ProfileValidator.validate(s.copy(pinnedCertSha256 = "xyz")).isEmpty())
    }
}
