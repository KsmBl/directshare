package io.github.ksmbl.directshare.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest

/** Constants and wire format shared with the Linux app (directshare/config.py, engine.py). */
object Protocol {
    const val APP_ID = "directshare"
    const val VERSION = 1
    const val DISCOVERY_GROUP = "ff02::d5"
    const val DISCOVERY_PORT = 47820
    const val CONTROL_PORT = 47821
    const val SSH_PORT = 47822
    const val PORT_SCAN_RANGE = 10
    const val BEACON_INTERVAL_MS = 2000L
    const val PEER_TIMEOUT_MS = 7000L
    const val REQUEST_TIMEOUT_MS = 120_000L

    /** Same as engine.py verification_code(): "123 456". */
    fun verificationCode(pubkey: String, nonce: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$pubkey|$nonce".toByteArray())
        val value = ((digest[0].toLong() and 0xff) shl 24) or ((digest[1].toLong() and 0xff) shl 16) or
            ((digest[2].toLong() and 0xff) shl 8) or (digest[3].toLong() and 0xff)
        val code = "%06d".format(value % 1_000_000)
        return code.substring(0, 3) + " " + code.substring(3)
    }
}

/** Newline-delimited JSON messages over a TCP socket. */
class Channel(val socket: Socket) {
    private val input: InputStream = socket.getInputStream()
    private val sendLock = Any()

    init {
        socket.keepAlive = true
        socket.tcpNoDelay = true
    }

    fun send(msg: JSONObject) {
        val data = (msg.toString() + "\n").toByteArray()
        synchronized(sendLock) {
            socket.getOutputStream().write(data)
            socket.getOutputStream().flush()
        }
    }

    /**
     * Next message, or null when the other side closed the connection.
     * [timeoutMs] 0 waits forever. Throws [SocketTimeoutException] on timeout, [IOException] on errors.
     */
    fun recv(timeoutMs: Long = 0): JSONObject? {
        socket.soTimeout = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            line.write(b)
            if (line.size() > MAX_LINE) throw IOException("message too long")
        }
        return try {
            JSONObject(line.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IOException("malformed message", e)
        }
    }

    /** True if the other side hung up; never blocks for long (used while the user decides). */
    fun peerClosed(): Boolean = try {
        socket.soTimeout = 1
        input.mark(1)
        val b = input.read()
        if (b >= 0) throw IOException("unexpected data")  // peer must stay silent while waiting
        true
    } catch (e: SocketTimeoutException) {
        false
    } catch (e: IOException) {
        true
    }

    fun close() {
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
    }

    companion object {
        const val MAX_LINE = 64 * 1024
    }
}
