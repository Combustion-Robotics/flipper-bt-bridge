package io.github.flipperbtbridge

import java.io.IOException
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeServerTest {
    private val events = LinkedBlockingQueue<String>()
    private var lose: () -> Unit = {}
    private var openError: String? = null

    /** Echoes everything back, like a Flipper that answers at once. */
    private val server = BridgeServer("secret", 0, {}) { onData, onLost ->
        openError?.let { throw IOException(it) }
        events.add("open")
        lose = onLost
        object : Link {
            override fun write(data: ByteArray) = onData(data)
            override fun close() { events.add("close") }
        }
    }.also { it.start() }

    @After fun stop() = server.stop()

    private fun Socket.line(): String {
        val line = StringBuilder()
        while (true) {
            val c = getInputStream().read()
            if (c < 0 || c == '\n'.code) return line.toString()
            line.append(c.toChar())
        }
    }

    private fun login(token: String): Pair<Socket, String> {
        val socket = Socket("127.0.0.1", server.port).apply { soTimeout = 10_000 }
        socket.getOutputStream().write("${hmacHex(token, socket.line())}\n".toByteArray())
        return socket to socket.line()
    }

    private fun event() = events.poll(5, TimeUnit.SECONDS)

    @Test fun `hmac matches the Python side`() =
        assertEquals("042df25f9d1981866dfcab8bce6f4e3721168616b0a02d94a879c29e9f710b58", hmacHex("secret", "nonce"))

    @Test fun `forwards bytes and closes the link with the client`() {
        val (socket, reply) = login("secret")
        assertEquals("OK", reply)
        val data = ByteArray(5000) { it.toByte() }
        socket.getOutputStream().write(data)
        assertArrayEquals(data, socket.getInputStream().readNBytes(data.size))
        assertEquals("open", event())
        socket.close()
        assertEquals("close", event())
    }

    @Test fun `wrong token never reaches the Flipper`() {
        assertEquals("ERR wrong token", login("guess").second)
        assertTrue(events.isEmpty())
    }

    @Test fun `second client is refused, next one works`() {
        val (first, _) = login("secret")
        assertEquals("ERR another client is connected", login("secret").second)
        first.close()
        assertEquals("OK", login("secret").second)
    }

    @Test fun `lost link closes the client`() {
        val (socket, _) = login("secret")
        lose()
        assertEquals(-1, socket.getInputStream().read())
    }

    @Test fun `connect error is reported`() {
        openError = "Bluetooth is off"
        assertEquals("ERR Bluetooth is off", login("secret").second)
    }
}
