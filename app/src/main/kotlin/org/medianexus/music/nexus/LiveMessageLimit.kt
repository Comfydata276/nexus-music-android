package org.medianexus.music.nexus

import java.net.ProtocolException
import okio.Buffer
import okio.Source
import okio.buffer

internal const val LIVE_MESSAGE_BYTES = 256 * 1024L

/**
 * Check each frame's declared payload against the remaining message budget before forwarding
 * any of that frame to OkHttp. The staging here is one header and Okio's normal read-ahead.
 */
internal class LiveMessageLimit(input: Source) : Source {
    private val wire = input.buffer()
    private val header = Buffer()
    private var frameLeft = 0L
    private var messageBytes = 0L
    private var fragmented = false

    override fun read(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0)
        if (byteCount == 0L) return 0
        if (header.size == 0L && frameLeft == 0L) {
            if (wire.exhausted()) return -1
            readHeader()
        }
        if (header.size > 0) return header.read(sink, byteCount)
        val read = wire.read(sink, minOf(byteCount, frameLeft))
        if (read != -1L) frameLeft -= read
        return read
    }

    private fun readHeader() {
        val flags = wire.readByte().toInt() and 0xff
        val sizeByte = wire.readByte().toInt() and 0xff
        val opcode = flags and 0x0f
        val final = flags and 0x80 != 0
        // The server sends unmasked, uncompressed text and may close. Rejecting Ping here
        // prevents RealWebSocket from queuing its own unpermitted Pong.
        if (flags and 0x70 != 0 || sizeByte and 0x80 != 0) malformed()
        // OkHttp's text callback replaces invalid UTF-8. Use its byte callback for our
        // text frames, then decode strictly. Binary received from the peer is refused below.
        val readerFlags = if (opcode == 1) flags xor 3 else flags
        header.writeByte(readerFlags).writeByte(sizeByte)
        val length = when (sizeByte) {
            126 -> wire.readShort().also { header.writeShort(it.toInt()) }.toLong() and 0xffffL
            127 -> wire.readLong().also { header.writeLong(it) }
            else -> sizeByte.toLong()
        }
        when (opcode) {
            8, 10 -> if (!final || length !in 0L..125L) malformed()
            0, 1 -> {
                if (fragmented != (opcode == 0) || length < 0 || length > LIVE_MESSAGE_BYTES - messageBytes) malformed()
                messageBytes = if (final) 0 else messageBytes + length
                fragmented = !final
            }
            else -> malformed()
        }
        frameLeft = length
    }

    private fun malformed(): Nothing = throw ProtocolException("Invalid live frame.")
    override fun timeout() = wire.timeout()
    override fun close() = wire.close()
}
