package org.cliprelay.tcp

import java.net.InetSocketAddress
import java.net.Socket

object TcpImageSender {
    /**
     * Connects to a TCP server and sends the given data, optionally prefixed with a nonce.
     * When [sourceIp] is provided, binds the socket to that local address before connecting
     * (forces routing over the LAN interface even when a VPN is active).
     */
    fun send(
        host: String,
        port: Int,
        data: ByteArray,
        nonce: ByteArray? = null,
        sourceIp: String? = null,
        connectTimeoutMs: Int = 3000,
    ) {
        var socket: Socket? = null
        try {
            socket = connect(host, port, sourceIp, connectTimeoutMs)
            val out = socket.getOutputStream()
            if (nonce != null) {
                out.write(nonce)
            }
            out.write(data)
            out.flush()
        } catch (e: TcpTransferException) {
            throw e
        } catch (e: Exception) {
            throw TcpTransferException("Failed to send: ${e.message}", e)
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Opens a TCP connection to [host]:[port]. When [sourceIp] is provided, binds to it first
     * so the connection leaves via the LAN interface even when a VPN owns the default route.
     * The caller owns the returned socket.
     */
    fun connect(
        host: String,
        port: Int,
        sourceIp: String? = null,
        connectTimeoutMs: Int = 3000,
    ): Socket {
        val socket = Socket()
        try {
            if (sourceIp != null) {
                try {
                    socket.bind(InetSocketAddress(sourceIp, 0))
                } catch (_: Exception) {
                    // If bind fails, proceed without binding (graceful degradation)
                }
            }
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.tcpNoDelay = true
            return socket
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw TcpTransferException("Failed to connect: ${e.message}", e)
        }
    }
}
