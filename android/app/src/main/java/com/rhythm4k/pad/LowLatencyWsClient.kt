package com.rhythm4k.pad

import android.os.Process
import android.util.Base64
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * Ultra-low-latency RFC 6455 binary WebSocket client built directly on java.net.Socket.
 *
 * Key optimizations:
 * - Forces TCP_NODELAY = true and IP_TOS = 0x10 (IPTOS_LOWDELAY)
 * - No permessage-deflate compression, no OkHttp dispatcher overhead
 * - Dedicated sender thread at Process.THREAD_PRIORITY_URGENT_DISPLAY
 * - Zero-allocation hot path (pre-allocated ring buffer & send/recv byte arrays)
 */
class LowLatencyWsClient(
    val host: String,
    val port: Int,
    private val connectTimeoutMs: Int,
    private val onOneWayLatencyMs: (Float) -> Unit,
    private val onDisconnected: (LowLatencyWsClient) -> Unit
) {
    private val closed = AtomicBoolean(false)
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    // Pre-allocated ring buffer for packed commands: ((op shl 8) or arg)
    private val queueLock = Any()
    private val queue = IntArray(QUEUE_SIZE)
    private var qHead = 0
    private var qTail = 0

    // Pre-allocated Pong reply slot (10 bytes after opcode: seq(u16) + ts_us(u64))
    private val pongLock = Any()
    private val pongPayload = ByteArray(10)
    @Volatile
    private var hasPendingPong = false

    // Pre-allocated WS protocol pong (for RFC 0x9 control ping if ever sent)
    @Volatile
    private var hasPendingWsPong = false

    // Pre-allocated I/O buffers (used exclusively by their respective threads)
    private val sendBuf = ByteArray(18)
    private val recvBuf = ByteArray(512)
    private var maskSeed: Int = (System.nanoTime().toInt() xor 0x5A3C96F1).let { if (it == 0) 1 else it }

    @Volatile
    private var senderThread: Thread? = null
    @Volatile
    private var readerThread: Thread? = null

    val isOpen: Boolean
        get() = !closed.get() && socket?.isConnected == true

    /**
     * Synchronously opens TCP socket and completes RFC 6455 WebSocket handshake.
     * Throws IOException on timeout or handshake failure.
     */
    @Throws(IOException::class)
    fun connectBlocking() {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            try {
                sock.trafficClass = 0x10 // IPTOS_LOWDELAY
            } catch (_: Exception) {
                // Some kernels ignore IP_TOS on loopback; safe to continue
            }
            sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
            sock.tcpNoDelay = true
            sock.soTimeout = 0 // Blocking read on dedicated reader thread

            val inStream = sock.getInputStream()
            val outStream = sock.getOutputStream()

            // Temporarily set handshake read timeout
            sock.soTimeout = connectTimeoutMs.coerceAtLeast(800)
            performHandshake(inStream, outStream)
            sock.soTimeout = 0

            socket = sock
            input = inStream
            output = outStream
        } catch (e: Exception) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
            closed.set(true)
            if (e is IOException) throw e
            throw IOException("WebSocket connect failed", e)
        }

        startThreads()
    }

    private fun performHandshake(inStream: InputStream, outStream: OutputStream) {
        val keyBytes = ByteArray(16)
        SecureRandom().nextBytes(keyBytes)
        val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)

        val req = buildString(256) {
            append("GET /ws HTTP/1.1\r\n")
            append("Host: ").append(host).append(':').append(port).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("\r\n")
        }
        outStream.write(req.toByteArray(Charsets.US_ASCII))
        outStream.flush()

        // Read HTTP response headers up to \r\n\r\n
        val headerBuf = StringBuilder(256)
        var state = 0
        var count = 0
        while (count < 4096) {
            val b = inStream.read()
            if (b == -1) throw EOFException("EOF during WebSocket handshake")
            val ch = b.toChar()
            headerBuf.append(ch)
            count++
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) throw IOException("Malformed HTTP handshake response")

        val firstLineEnd = headerBuf.indexOf("\r\n")
        val statusLine = if (firstLineEnd > 0) headerBuf.substring(0, firstLineEnd) else headerBuf.toString()
        if (!statusLine.contains(" 101 ")) {
            throw IOException("WebSocket upgrade rejected: $statusLine")
        }
    }

    private fun startThreads() {
        val sender = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {
            }
            senderLoop()
        }, "r4k-ws-sender")
        sender.isDaemon = true
        senderThread = sender

        val reader = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            } catch (_: Throwable) {
            }
            readerLoop()
        }, "r4k-ws-reader")
        reader.isDaemon = true
        readerThread = reader

        sender.start()
        reader.start()
    }

    // -------------------------------------------------------------------------
    // Zero-Allocation Hot-Path Enqueue API (called from UI / Keepalive threads)
    // -------------------------------------------------------------------------

    fun enqueueKey(keyIndex: Int, isDown: Boolean) {
        if (closed.get()) return
        val op = if (isDown) Protocol.OP_KEY_DOWN else Protocol.OP_KEY_UP
        enqueueCommand((op shl 8) or (keyIndex and 0xFF))
    }

    fun enqueueReleaseAll() {
        if (closed.get()) return
        enqueueCommand(Protocol.OP_RELEASE_ALL shl 8)
    }

    fun enqueueKeepalive() {
        if (closed.get()) return
        // Only send keepalive if queue is empty so it never adds queuing delay to key events
        synchronized(queueLock) {
            if (qHead != qTail) return
            queue[qTail] = Protocol.OP_KEEPALIVE shl 8
            qTail = (qTail + 1) and QUEUE_MASK
        }
        LockSupport.unpark(senderThread)
    }

    private fun enqueueCommand(cmd: Int) {
        synchronized(queueLock) {
            val nextTail = (qTail + 1) and QUEUE_MASK
            if (nextTail == qHead) {
                // Queue full (should never happen in practice): drop oldest
                qHead = (qHead + 1) and QUEUE_MASK
            }
            queue[qTail] = cmd
            qTail = nextTail
        }
        LockSupport.unpark(senderThread)
    }

    // -------------------------------------------------------------------------
    // High-Priority Sender Thread
    // -------------------------------------------------------------------------

    private fun nextMask(): Int {
        var x = maskSeed
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        maskSeed = x
        return x
    }

    private fun senderLoop() {
        val out = output ?: return
        try {
            while (!closed.get()) {
                var worked = false

                // 1. Drain key / release / keepalive commands with highest priority
                while (!closed.get()) {
                    var cmd = -1
                    synchronized(queueLock) {
                        if (qHead != qTail) {
                            cmd = queue[qHead]
                            qHead = (qHead + 1) and QUEUE_MASK
                        }
                    }
                    if (cmd == -1) break
                    worked = true

                    val op = (cmd ushr 8) and 0xFF
                    if (op == Protocol.OP_KEY_DOWN || op == Protocol.OP_KEY_UP) {
                        writeMaskedFrame2(out, op, cmd and 0xFF)
                    } else {
                        writeMaskedFrame1(out, op)
                    }
                }

                // 2. Send pending Pong (11B) for latency measurement
                if (hasPendingPong && !closed.get()) {
                    worked = true
                    writePendingPong(out)
                }

                // 3. Send pending RFC 6455 control Pong if server sent WS Ping
                if (hasPendingWsPong && !closed.get()) {
                    worked = true
                    hasPendingWsPong = false
                    writeEmptyControlPong(out)
                }

                if (!worked && !closed.get()) {
                    LockSupport.parkNanos(50_000_000L) // 50ms fallback wake
                }
            }
        } catch (_: IOException) {
            closeInternal(notify = true)
        }
    }

    @Throws(IOException::class)
    private fun writeMaskedFrame2(out: OutputStream, b0: Int, b1: Int) {
        val m = nextMask()
        val m0 = (m ushr 24) and 0xFF
        val m1 = (m ushr 16) and 0xFF
        val m2 = (m ushr 8) and 0xFF
        val m3 = m and 0xFF

        sendBuf[0] = 0x82.toByte() // FIN=1, opcode=BINARY(2)
        sendBuf[1] = 0x82.toByte() // MASK=1, len=2
        sendBuf[2] = m0.toByte()
        sendBuf[3] = m1.toByte()
        sendBuf[4] = m2.toByte()
        sendBuf[5] = m3.toByte()
        sendBuf[6] = (b0 xor m0).toByte()
        sendBuf[7] = (b1 xor m1).toByte()
        out.write(sendBuf, 0, 8)
        out.flush()
    }

    @Throws(IOException::class)
    private fun writeMaskedFrame1(out: OutputStream, b0: Int) {
        val m = nextMask()
        val m0 = (m ushr 24) and 0xFF
        val m1 = (m ushr 16) and 0xFF
        val m2 = (m ushr 8) and 0xFF
        val m3 = m and 0xFF

        sendBuf[0] = 0x82.toByte() // FIN=1, opcode=BINARY(2)
        sendBuf[1] = 0x81.toByte() // MASK=1, len=1
        sendBuf[2] = m0.toByte()
        sendBuf[3] = m1.toByte()
        sendBuf[4] = m2.toByte()
        sendBuf[5] = m3.toByte()
        sendBuf[6] = (b0 xor m0).toByte()
        out.write(sendBuf, 0, 7)
        out.flush()
    }

    @Throws(IOException::class)
    private fun writePendingPong(out: OutputStream) {
        val m = nextMask()
        val m0 = (m ushr 24) and 0xFF
        val m1 = (m ushr 16) and 0xFF
        val m2 = (m ushr 8) and 0xFF
        val m3 = m and 0xFF

        sendBuf[0] = 0x82.toByte()            // FIN=1, opcode=BINARY(2)
        sendBuf[1] = (0x80 or 11).toByte()    // MASK=1, len=11
        sendBuf[2] = m0.toByte()
        sendBuf[3] = m1.toByte()
        sendBuf[4] = m2.toByte()
        sendBuf[5] = m3.toByte()
        sendBuf[6] = (Protocol.OP_PONG xor m0).toByte()

        synchronized(pongLock) {
            hasPendingPong = false
            for (i in 0 until 10) {
                val maskByte = when ((i + 1) and 3) {
                    0 -> m0
                    1 -> m1
                    2 -> m2
                    else -> m3
                }
                sendBuf[7 + i] = ((pongPayload[i].toInt() and 0xFF) xor maskByte).toByte()
            }
        }
        out.write(sendBuf, 0, 17)
        out.flush()
    }

    @Throws(IOException::class)
    private fun writeEmptyControlPong(out: OutputStream) {
        val m = nextMask()
        sendBuf[0] = 0x8A.toByte() // FIN=1, opcode=PONG(0xA)
        sendBuf[1] = 0x80.toByte() // MASK=1, len=0
        sendBuf[2] = (m ushr 24).toByte()
        sendBuf[3] = (m ushr 16).toByte()
        sendBuf[4] = (m ushr 8).toByte()
        sendBuf[5] = m.toByte()
        out.write(sendBuf, 0, 6)
        out.flush()
    }

    // -------------------------------------------------------------------------
    // Reader Thread
    // -------------------------------------------------------------------------

    private fun readerLoop() {
        val inp = input ?: return
        try {
            while (!closed.get()) {
                val b0 = inp.read()
                if (b0 == -1) break
                val b1 = inp.read()
                if (b1 == -1) break

                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()

                if (len == 126L) {
                    val h = inp.read()
                    val l = inp.read()
                    if (h == -1 || l == -1) break
                    len = ((h shl 8) or l).toLong()
                } else if (len == 127L) {
                    len = 0L
                    for (i in 0 until 8) {
                        val v = inp.read()
                        if (v == -1) throw EOFException()
                        len = (len shl 8) or v.toLong()
                    }
                }

                var mask0 = 0
                var mask1 = 0
                var mask2 = 0
                var mask3 = 0
                if (masked) {
                    mask0 = inp.read()
                    mask1 = inp.read()
                    mask2 = inp.read()
                    mask3 = inp.read()
                    if (mask3 == -1) break
                }

                if (len > recvBuf.size) {
                    skipFully(inp, len)
                    continue
                }
                val intLen = len.toInt()
                readFully(inp, recvBuf, intLen)
                if (masked) {
                    for (i in 0 until intLen) {
                        val m = when (i and 3) {
                            0 -> mask0
                            1 -> mask1
                            2 -> mask2
                            else -> mask3
                        }
                        recvBuf[i] = ((recvBuf[i].toInt() and 0xFF) xor m).toByte()
                    }
                }

                when (opcode) {
                    0x2 -> handleBinaryPayload(intLen) // Binary frame
                    0x8 -> break                       // Close frame
                    0x9 -> {                           // WS Ping -> Pong
                        hasPendingWsPong = true
                        LockSupport.unpark(senderThread)
                    }
                }
            }
        } catch (_: IOException) {
            // Connection dropped
        } finally {
            closeInternal(notify = true)
        }
    }

    private fun handleBinaryPayload(len: Int) {
        if (len <= 0) return
        val op = recvBuf[0].toInt() and 0xFF

        if (op == Protocol.OP_PING && len >= 11) {
            synchronized(pongLock) {
                System.arraycopy(recvBuf, 1, pongPayload, 0, 10)
                hasPendingPong = true
            }
            LockSupport.unpark(senderThread)
            return
        }

        if (op == Protocol.OP_LIVE_STATS && len >= 21) {
            val rttUs = ((recvBuf[1].toLong() and 0xFF) shl 24) or
                ((recvBuf[2].toLong() and 0xFF) shl 16) or
                ((recvBuf[3].toLong() and 0xFF) shl 8) or
                (recvBuf[4].toLong() and 0xFF)
            val oneWayMs = (rttUs / 1000f) * 0.5f
            onOneWayLatencyMs(oneWayMs)
        }
    }

    @Throws(IOException::class)
    private fun readFully(inp: InputStream, buf: ByteArray, len: Int) {
        var offset = 0
        while (offset < len) {
            val n = inp.read(buf, offset, len - offset)
            if (n == -1) throw EOFException()
            offset += n
        }
    }

    @Throws(IOException::class)
    private fun skipFully(inp: InputStream, len: Long) {
        var remaining = len
        while (remaining > 0) {
            val skipped = inp.skip(remaining)
            if (skipped <= 0) {
                if (inp.read() == -1) throw EOFException()
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }

    fun closeSilently() {
        closeInternal(notify = false)
    }

    private fun closeInternal(notify: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        LockSupport.unpark(senderThread)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        if (notify) {
            onDisconnected(this)
        }
    }

    companion object {
        private const val QUEUE_SIZE = 256
        private const val QUEUE_MASK = QUEUE_SIZE - 1
    }
}
