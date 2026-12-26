package io.github.flipperbtbridge

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** An open connection to the Flipper. */
interface Link {
    /** Blocks until the Flipper accepted the bytes. */
    fun write(data: ByteArray)
    fun close()
}

fun randomHex(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.toHex()

fun hmacHex(token: String, nonce: String): String = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(token.toByteArray(), algorithm))
    doFinal(nonce.toByteArray()).toHex()
}

private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

/**
 * TCP server on 127.0.0.1 that forwards raw bytes between one authenticated client and the Flipper.
 * [openLink] gets two callbacks (data from the Flipper, link lost) and returns a ready link.
 */
class BridgeServer(
    private val token: String,
    port: Int,
    private val onStatus: (String) -> Unit,
    private val openLink: (onData: (ByteArray) -> Unit, onLost: () -> Unit) -> Link,
) {
    private val server = ServerSocket().apply {
        reuseAddress = true
        receiveBufferSize = 2048 // small, so a client notices how slow Bluetooth is
        bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port))
    }
    private val slot = Semaphore(1) // one client at a time
    @Volatile private var active: Socket? = null
    @Volatile private var stopped = false

    val port: Int get() = server.localPort

    fun start() {
        onStatus("Waiting for Claude")
        thread {
            while (!stopped) {
                val socket = try { server.accept() } catch (e: IOException) { break }
                thread { socket.use { runCatching { handle(it) } } }
            }
        }
    }

    fun stop() {
        stopped = true
        server.close()
        active?.close()
    }

    private fun handle(socket: Socket) {
        val out = socket.getOutputStream()
        fun send(line: String) = out.write("$line\n".toByteArray())

        socket.tcpNoDelay = true
        socket.soTimeout = 5000
        val nonce = randomHex()
        send(nonce)
        val answer = readLine(socket.getInputStream())
        if (!MessageDigest.isEqual(answer.toByteArray(), hmacHex(token, nonce).toByteArray())) {
            return send("ERR wrong token")
        }
        // The previous client may still be disconnecting, so wait a moment for it.
        if (!slot.tryAcquire(5, TimeUnit.SECONDS)) return send("ERR another client is connected")

        var link: Link? = null
        var end = "Waiting for Claude"
        try {
            active = socket
            if (stopped) return
            socket.soTimeout = 0
            onStatus("Connecting to the Flipper")
            link = try {
                openLink({ data -> runCatching { out.write(data) } }, { socket.close() })
            } catch (e: Exception) {
                end = "Failed: ${e.message}"
                return send("ERR ${e.message}")
            }
            send("OK")
            onStatus("Connected to the Flipper")
            val buffer = ByteArray(1024)
            while (true) {
                val n = socket.getInputStream().read(buffer)
                if (n < 0) break
                link.write(buffer.copyOf(n))
            }
        } finally {
            link?.close()
            active = null
            if (!stopped) onStatus(end)
            slot.release()
        }
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length <= 64) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        return line.toString()
    }
}
