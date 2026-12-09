package com.proxyflow.app.core

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Local SOCKS5 bridge between Xray-core and the real server. It is used for two things:
 *
 * 1. SOCKS5 over TLS: the bridge speaks TLS to the server ([tls]) while Xray talks plain SOCKS5 to the bridge.
 *    Xray cannot do this itself for UDP — it would wrap the (always plain) UDP relay packets in TLS too.
 * 2. Correcting the UDP relay address of servers behind NAT:
 *
 * Many SOCKS5 servers (e.g. on cloud VMs with 1:1 NAT) answer UDP ASSOCIATE with their *internal* IP,
 * which a phone cannot reach, so UDP silently fails. Xray-core only replaces 0.0.0.0, not private
 * addresses. When ProxyFlow's UDP test shows that the server's public IP works instead, Xray is pointed
 * at this relay (127.0.0.1); it forwards the SOCKS5 conversation byte-for-byte to the real server and
 * rewrites only BND.ADDR in successful UDP ASSOCIATE replies to [upstream]'s address (port unchanged).
 * After the handshake, data is piped untouched. Credentials pass through, they are never inspected or stored.
 */
class SocksBridge(
    private val upstream: InetAddress,
    private val upstreamPort: Int,
    private val tls: TlsOptions? = null,
    /** Where UDP really has to go (verified by the pre-flight UDP test); null = upstream when BND is 0.0.0.0. */
    private val udpRelay: InetAddress? = null,
    private val log: (String) -> Unit = {},
) {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val open = Collections.synchronizedSet(mutableSetOf<Socket>())
    @Volatile private var running = true
    val port: Int get() = server.localPort

    fun start(): SocksBridge {
        thread(name = "socks-udp-fixer", isDaemon = true) {
            while (running) {
                val c = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handle(c) }
            }
        }
        return this
    }

    fun stop() {
        running = false
        runCatching { server.close() }
        synchronized(open) { open.forEach { runCatching { it.close() } }; open.clear() }
    }

    private fun handle(client: Socket) {
        open += client
        var up = Socket()
        try {
            up.tcpNoDelay = true
            up.connect(InetSocketAddress(upstream, upstreamPort), 15_000)
            if (tls != null) up = TlsClient.wrap(up, upstreamPort, tls, 15_000).also { it.soTimeout = 0 }
            open += up
            val ci = DataInputStream(client.getInputStream()); val co = client.getOutputStream()
            val ui = DataInputStream(up.getInputStream()); val uo = up.getOutputStream()

            // greeting: VER NMETHODS METHODS…
            val ver = ci.readUnsignedByte(); val n = ci.readUnsignedByte()
            uo.write(byteArrayOf(ver.toByte(), n.toByte()) + ByteArray(n).also { ci.readFully(it) }); uo.flush()
            // method selection
            val sel = ByteArray(2).also { ui.readFully(it) }
            co.write(sel); co.flush()
            if ((sel[1].toInt() and 0xFF) == 0x02) { // RFC 1929 sub-negotiation
                val v = ci.readUnsignedByte()
                val user = ByteArray(ci.readUnsignedByte()).also { ci.readFully(it) }
                val pass = ByteArray(ci.readUnsignedByte()).also { ci.readFully(it) }
                uo.write(byteArrayOf(v.toByte(), user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass); uo.flush()
                val st = ByteArray(2).also { ui.readFully(it) }
                co.write(st); co.flush()
                if (st[1].toInt() != 0) return
            } else if ((sel[1].toInt() and 0xFF) != 0x00) return
            // request: VER CMD RSV ATYP DST.ADDR DST.PORT
            val reqHead = ByteArray(4).also { ci.readFully(it) }
            val cmd = reqHead[1].toInt()
            uo.write(reqHead + readAddress(ci, reqHead[3].toInt())); uo.flush()
            // reply: VER REP RSV ATYP BND.ADDR BND.PORT
            val repHead = ByteArray(4).also { ui.readFully(it) }
            val addr = readAddress(ui, repHead[3].toInt())
            val bndAny = repHead[3].toInt() == 1 && addr.copyOfRange(0, 4).all { it.toInt() == 0 } ||
                repHead[3].toInt() == 4 && addr.copyOfRange(0, 16).all { it.toInt() == 0 }
            val relay = udpRelay ?: if (bndAny) upstream else null
            if (cmd == Socks5Client.CMD_UDP_ASSOCIATE && repHead[1].toInt() == 0 && relay != null) {
                val ip = relay.address
                val port = addr.copyOfRange(addr.size - 2, addr.size)
                co.write(byteArrayOf(repHead[0], 0, 0, if (ip.size == 4) 1 else 4) + ip + port)
                log("UDP relay address set to ${relay.hostAddress}:${((port[0].toInt() and 0xFF) shl 8) or (port[1].toInt() and 0xFF)}")
            } else {
                co.write(repHead + addr)
            }
            co.flush()
            pipe(ci, uo, client, up)
            pipe(ui, co, client, up)
        } catch (_: Exception) {
            runCatching { client.close() }; runCatching { up.close() }
            open -= client; open -= up
        }
    }

    /** Reads ADDR+PORT for the given address type and returns the raw bytes (incl. domain length byte). */
    private fun readAddress(inp: DataInputStream, atyp: Int): ByteArray = when (atyp) {
        1 -> ByteArray(6).also { inp.readFully(it) }
        4 -> ByteArray(18).also { inp.readFully(it) }
        3 -> { val len = inp.readUnsignedByte(); byteArrayOf(len.toByte()) + ByteArray(len + 2).also { inp.readFully(it) } }
        else -> throw java.io.IOException("bad address type $atyp")
    }

    private fun pipe(i: InputStream, o: OutputStream, a: Socket, b: Socket) = thread(isDaemon = true) {
        runCatching {
            val buf = ByteArray(16 * 1024)
            while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); o.flush() }
        }
        runCatching { a.close() }; runCatching { b.close() }
        open -= a; open -= b
    }
}
