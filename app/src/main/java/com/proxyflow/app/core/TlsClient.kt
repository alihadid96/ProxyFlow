package com.proxyflow.app.core

import com.proxyflow.app.data.Protocol
import com.proxyflow.app.data.ProxyProfile
import com.proxyflow.app.data.Security
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** TLS settings for an HTTPS proxy / SOCKS5-over-TLS server. */
data class TlsOptions(
    /** Name sent in SNI and checked against the certificate (unless pinned). */
    val serverName: String,
    /** SHA-256 hashes of accepted certificates (any cert in the chain). Non-empty = pinning. */
    val pins: List<ByteArray> = emptyList(),
    val alpn: List<String> = emptyList(),
)

/**
 * TLS for ProxyFlow's own HTTP/SOCKS5 clients (pre-flight, tests) and the SOCKS5-over-TLS bridge.
 * Certificates are always verified: by the system CA store + host name, or — for self-signed servers —
 * by SHA-256 pinning (same format as Xray-core's pinnedPeerCertSha256). Verification is never disabled.
 */
object TlsClient {

    fun options(p: ProxyProfile): TlsOptions? {
        if (p.security != Security.TLS || (p.protocol != Protocol.HTTP && p.protocol != Protocol.SOCKS5)) return null
        val alpn = if (p.protocol == Protocol.HTTP) listOf("http/1.1") else emptyList()
        return TlsOptions(p.sni.trim().ifEmpty { p.host.trim() }, parsePins(p.pinnedCertSha256), alpn)
    }

    /** "ab12…,cd34…" or OpenSSL "AB:12:…" → list of 32-byte hashes. Invalid entries are rejected. */
    fun parsePins(s: String): List<ByteArray> = s.split(',').map { it.trim().replace(":", "") }.filter { it.isNotEmpty() }.map { hex ->
        require(hex.length == 64 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "Pinned certificate SHA-256 must be 64 hex characters" }
        ByteArray(32) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun sha256Hex(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

    /** Performs the TLS handshake over an already connected socket. */
    fun wrap(plain: Socket, port: Int, o: TlsOptions, timeoutMs: Int): SSLSocket {
        val pinned = o.pins.isNotEmpty()
        val ctx = SSLContext.getInstance("TLS")
        // With pinning, the chain is checked against the pins right after the handshake (below), before any data is sent.
        ctx.init(null, if (pinned) arrayOf(AcceptForPinning) else null, null)
        val ssl = ctx.socketFactory.createSocket(plain, o.serverName, port, true) as SSLSocket
        try {
            val params = ssl.sslParameters
            if (!AddressUtil.isIp(o.serverName)) params.serverNames = listOf(SNIHostName(o.serverName))
            if (o.alpn.isNotEmpty()) params.applicationProtocols = o.alpn.toTypedArray()
            ssl.sslParameters = params
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            val chain = ssl.session.peerCertificates
            if (pinned) {
                val hashes = chain.map { MessageDigest.getInstance("SHA-256").digest(it.encoded) }
                if (hashes.none { h -> o.pins.any { it.contentEquals(h) } }) {
                    throw ProxyException(
                        "TLS certificate does not match the pinned SHA-256 (server presented ${sha256Hex(chain.first().encoded)})",
                        ProxyException.Kind.PROTOCOL,
                    )
                }
            } else if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(o.serverName, ssl.session)) {
                throw ProxyException("TLS certificate is not valid for \"${o.serverName}\" — check the server name (SNI)", ProxyException.Kind.PROTOCOL)
            }
            return ssl
        } catch (e: SSLHandshakeException) {
            runCatching { ssl.close() }
            val cause = generateSequence(e as Throwable) { it.cause }.last().message ?: e.message
            throw ProxyException(
                "TLS handshake failed ($cause). If the server uses a self-signed certificate, enter its SHA-256 under \"Pinned certificate\".",
                ProxyException.Kind.PROTOCOL,
            )
        } catch (e: Exception) {
            runCatching { ssl.close() }
            throw e
        }
    }

    private object AcceptForPinning : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
