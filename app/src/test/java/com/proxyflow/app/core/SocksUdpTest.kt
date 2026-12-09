package com.proxyflow.app.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Real SOCKS5 UDP ASSOCIATE tests against an in-process RFC 1928 server with a working UDP relay
 * (forwarding to a local UDP echo service standing in for a DNS server).
 */
open class SocksUdpTest {
    private val closeables = mutableListOf<AutoCloseable>()
    private val lo = InetAddress.getByName("127.0.0.1")

    @After fun tearDown0() = tearDown()
    fun tearDown() { closeables.forEach { runCatching { it.close() } } }

    internal fun echoServer(): InetSocketAddress {
        val ds = DatagramSocket(0, lo); closeables += ds
        thread(isDaemon = true) {
            val buf = ByteArray(2048)
            while (!ds.isClosed) runCatching {
                val p = DatagramPacket(buf, buf.size); ds.receive(p)
                ds.send(DatagramPacket(buf.copyOf(p.length), p.length, p.socketAddress))
            }
        }
        return InetSocketAddress(lo, ds.localPort)
    }

    /** @param announce BND.ADDR to announce in the UDP ASSOCIATE reply (null = the real relay IP 127.0.0.1). */
    internal fun socksServer(
        announce: String?, udpSupported: Boolean = true, user: String? = null, pass: String? = null,
        ssf: javax.net.ssl.SSLServerSocketFactory? = null,
    ): Int {
        val ss = ssf?.createServerSocket(0, 50, lo) ?: ServerSocket(0, 50, lo); closeables += ss
        thread(isDaemon = true) {
            while (!ss.isClosed) {
                val c = runCatching { ss.accept() }.getOrNull() ?: break
                closeables += c
                thread(isDaemon = true) {
                    runCatching {
                        val i = DataInputStream(c.getInputStream()); val o = c.getOutputStream()
                        i.readByte(); val n = i.readUnsignedByte(); val m = ByteArray(n).also { i.readFully(it) }.map { it.toInt() }
                        if (user != null) {
                            o.write(byteArrayOf(5, 2)); i.readByte()
                            val u = String(ByteArray(i.readUnsignedByte()).also { i.readFully(it) })
                            val p = String(ByteArray(i.readUnsignedByte()).also { i.readFully(it) })
                            o.write(byteArrayOf(1, if (u == user && p == pass) 0 else 1)); if (u != user || p != pass) { c.close(); return@thread }
                        } else { check(0 in m); o.write(byteArrayOf(5, 0)) }
                        i.readByte(); val cmd = i.readUnsignedByte(); i.readByte()
                        when (i.readUnsignedByte()) { 1 -> i.readFully(ByteArray(4)); 4 -> i.readFully(ByteArray(16)); 3 -> i.readFully(ByteArray(i.readUnsignedByte())) }
                        i.readUnsignedShort()
                        if (cmd == 3 && !udpSupported) { o.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0)); c.close(); return@thread }
                        if (cmd == 1) { // CONNECT to the echo-free target: just acknowledge and close (enough for handshake tests)
                            o.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0)); return@thread
                        }
                        val relay = DatagramSocket(0, lo); closeables += relay
                        val bnd = InetAddress.getByName(announce ?: "127.0.0.1").address
                        o.write(byteArrayOf(5, 0, 0, 1) + bnd + byteArrayOf((relay.localPort shr 8).toByte(), relay.localPort.toByte()))
                        // RFC 1928 §7 relay: client -> [hdr|payload] -> target, target reply -> [hdr|payload] -> client
                        val buf = ByteArray(2048)
                        var client: java.net.SocketAddress? = null
                        while (!relay.isClosed) {
                            val p = DatagramPacket(buf, buf.size); relay.receive(p)
                            if (p.port != 0 && client == null || p.socketAddress == client) {
                                client = p.socketAddress
                                val tAddr = InetAddress.getByAddress(buf.copyOfRange(4, 8))
                                val tPort = ((buf[8].toInt() and 0xFF) shl 8) or (buf[9].toInt() and 0xFF)
                                relay.send(DatagramPacket(buf.copyOfRange(10, p.length), p.length - 10, tAddr, tPort))
                            } else {
                                val hdr = byteArrayOf(0, 0, 0, 1) + p.address.address + byteArrayOf((p.port shr 8).toByte(), p.port.toByte())
                                val out = hdr + buf.copyOf(p.length)
                                relay.send(DatagramPacket(out, out.size, client))
                            }
                        }
                    }
                }
            }
        }
        return ss.localPort
    }

    @Test fun udpWorksWithCorrectRelayAddress() {
        val port = socksServer(null)
        val r = Socks5Client.udpTest("127.0.0.1", port, null, null, 3000, echoServer())
        assertTrue(r.error, r.ok); assertFalse(r.needsFix); assertTrue(r.ms >= 0)
        assertTrue(r.encode().startsWith("ok:"))
    }

    @Test fun anyAddressMeansProxyAddress() {
        val port = socksServer("0.0.0.0")
        val r = Socks5Client.udpTest("127.0.0.1", port, null, null, 3000, echoServer())
        assertTrue(r.error, r.ok); assertFalse(r.needsFix)
    }

    @Test fun unreachableNatAddressIsDetectedAndCorrected() {
        val port = socksServer("10.255.255.1") // a "cloud VM internal IP" the phone cannot reach
        val r = Socks5Client.udpTest("127.0.0.1", port, null, null, 4000, echoServer())
        assertTrue(r.error, r.ok); assertTrue(r.needsFix)
        assertEquals("10.255.255.1:${r.announced.substringAfter(':')}", r.announced)
        assertTrue(r.encode().startsWith("fixed:"))
    }

    @Test fun serverWithoutUdpIsReported() {
        val port = socksServer(null, udpSupported = false)
        val r = Socks5Client.udpTest("127.0.0.1", port, null, null, 3000, echoServer())
        assertFalse(r.ok)
        assertTrue(r.error, r.error!!.contains("does not support UDP"))
        assertTrue(r.encode().startsWith("fail:"))
    }

    @Test fun fixerRewritesRelayAddressAndPassesAuth() {
        val port = socksServer("10.255.255.1", user = "alice", pass = "s3cret")
        val fixer = SocksBridge(lo, port, udpRelay = lo).start()
        try {
            // Through the fixer the announced address is the server's real one, so UDP works without fallback.
            val r = Socks5Client.udpTest("127.0.0.1", fixer.port, "alice", "s3cret", 3000, echoServer())
            assertTrue(r.error, r.ok); assertFalse(r.needsFix)
            assertEquals("127.0.0.1", r.announced.substringBefore(':'))
            // TCP CONNECT handshakes pass through unchanged.
            Socks5Client.connect("127.0.0.1", fixer.port, "alice", "s3cret", "example.com", 80, 3000).close()
        } finally { fixer.stop() }
    }

    @Test fun linkRoundTripsUdpFlag() {
        val off = LinkCodec.parse("socks5://u:p@h.example:1080?udp=0#x")
        assertFalse(off.udpEnabled)
        assertTrue(LinkCodec.export(off).contains("udp=0"))
        assertTrue(LinkCodec.parse("socks5://h.example:1080#y").udpEnabled)
        assertFalse(LinkCodec.parse(LinkCodec.export(off)).udpEnabled)
    }
}

/** Self-signed certificate for "proxy.test", generated with the JDK's keytool for each test run. */
object TestCerts {
    val dir: java.io.File by lazy { kotlin.io.path.createTempDirectory("pf-tls").toFile() }
    private const val PASS = "changeit"
    val keyStore: java.security.KeyStore by lazy {
        val ks = java.io.File(dir, "proxy.p12")
        val keytool = java.io.File(System.getProperty("java.home"), "bin/keytool").absolutePath
        val p = ProcessBuilder(keytool, "-genkeypair", "-alias", "proxy", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=proxy.test", "-ext", "SAN=dns:proxy.test", "-validity", "3",
            "-keystore", ks.absolutePath, "-storetype", "PKCS12", "-storepass", PASS, "-keypass", PASS)
            .redirectErrorStream(true).start()
        check(p.waitFor() == 0) { p.inputStream.bufferedReader().readText() }
        java.security.KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, PASS.toCharArray()) } }
    }
    val sha256: String by lazy { TlsClient.sha256Hex(keyStore.getCertificate("proxy").encoded) }
    val serverFactory: javax.net.ssl.SSLServerSocketFactory by lazy {
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, PASS.toCharArray())
        javax.net.ssl.SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }.serverSocketFactory
    }
    fun pinned() = TlsOptions("proxy.test", TlsClient.parsePins(sha256))
}
