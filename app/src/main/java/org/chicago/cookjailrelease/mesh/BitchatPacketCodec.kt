package org.chicago.cookjailrelease.mesh

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Clean-room implementation of the public-domain Bitchat v2 BLE mesh binary packet protocol.
 * Compatible with Bitchat BLE GATT UUIDs and wire framing with zero third-party or copyleft code.
 */
object BitchatWireSpec {
    val SERVICE_UUID: UUID = UUID.fromString("F47B5E2D-4A9E-4C5A-9B3F-8E1D2C3A4B5C")
    val CHARACTERISTIC_UUID: UUID = UUID.fromString("A1B2C3D4-E5F6-4A5B-8C9D-0E1F2A3B4C5D")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    const val PROTOCOL_VERSION: Byte = 0x02
    const val DEFAULT_TTL: Int = 4
    const val MAX_TTL: Int = 7
    const val SENDER_ID_LEN: Int = 8
    const val SIGNATURE_LEN: Int = 64
    const val MAX_PAYLOAD_BYTES: Int = 4096
    const val MAX_USER_MESSAGE_CHARS: Int = 240
    const val DEFAULT_MAX_FRAME_BYTES: Int = 180

    const val TYPE_ANNOUNCE: Byte = 0x01
    const val TYPE_MESSAGE: Byte = 0x02
    const val TYPE_LEAVE: Byte = 0x03
    const val TYPE_FRAGMENT: Byte = 0x20

    const val FLAG_HAS_RECIPIENT: Int = 0x01
    const val FLAG_HAS_SIGNATURE: Int = 0x02
    const val FLAG_IS_COMPRESSED: Int = 0x04

    private val secureRandom = SecureRandom()

    fun generateEphemeralSenderId(): ByteArray {
        val bytes = ByteArray(SENDER_ID_LEN)
        secureRandom.nextBytes(bytes)
        return bytes
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun defaultEphemeralHandle(senderId: ByteArray): String {
        val suffix = toHex(senderId).take(4).uppercase()
        return "Div5-$suffix"
    }

    fun sanitizeUserMessage(raw: String): String {
        val stripped = raw
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return stripped.take(MAX_USER_MESSAGE_CHARS)
    }
}

data class BitchatPacket(
    val version: Byte = BitchatWireSpec.PROTOCOL_VERSION,
    val type: Byte,
    val ttl: Int = BitchatWireSpec.DEFAULT_TTL,
    val timestampMs: Long,
    val senderId: ByteArray,
    val recipientId: ByteArray? = null,
    val payload: ByteArray,
    val signature: ByteArray? = null,
    val isCompressed: Boolean = false
) {
    val senderIdHex: String get() = BitchatWireSpec.toHex(senderId)

    /**
     * Deterministic packet dedup fingerprint excluding the volatile TTL hop byte.
     */
    fun dedupKey(): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(version)
        md.update(type)
        md.update(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(timestampMs).array())
        md.update(senderId)
        recipientId?.let { md.update(it) }
        md.update(payload)
        return BitchatWireSpec.toHex(md.digest().copyOf(16))
    }

    fun withDecrementedTtl(): BitchatPacket? {
        if (ttl <= 1) return null
        return copy(ttl = (ttl - 1).coerceIn(1, BitchatWireSpec.MAX_TTL))
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BitchatPacket) return false
        return version == other.version &&
            type == other.type &&
            ttl == other.ttl &&
            timestampMs == other.timestampMs &&
            senderId.contentEquals(other.senderId) &&
            (recipientId == null && other.recipientId == null ||
                (recipientId != null && other.recipientId != null && recipientId.contentEquals(other.recipientId))) &&
            payload.contentEquals(other.payload) &&
            (signature == null && other.signature == null ||
                (signature != null && other.signature != null && signature.contentEquals(other.signature))) &&
            isCompressed == other.isCompressed
    }

    override fun hashCode(): Int {
        var r = version.toInt()
        r = 31 * r + type.toInt()
        r = 31 * r + ttl
        r = 31 * r + timestampMs.hashCode()
        r = 31 * r + senderId.contentHashCode()
        r = 31 * r + (recipientId?.contentHashCode() ?: 0)
        r = 31 * r + payload.contentHashCode()
        r = 31 * r + (signature?.contentHashCode() ?: 0)
        r = 31 * r + isCompressed.hashCode()
        return r
    }
}

object BitchatPacketCodec {
    private const val FIXED_HEADER_LEN = 12

    fun encode(packet: BitchatPacket, allowCompression: Boolean = true): ByteArray {
        require(packet.senderId.size == BitchatWireSpec.SENDER_ID_LEN) {
            "senderId must be ${BitchatWireSpec.SENDER_ID_LEN} bytes"
        }
        require(packet.recipientId == null || packet.recipientId.size == BitchatWireSpec.SENDER_ID_LEN) {
            "recipientId must be ${BitchatWireSpec.SENDER_ID_LEN} bytes"
        }
        require(packet.signature == null || packet.signature.size == BitchatWireSpec.SIGNATURE_LEN) {
            "signature must be ${BitchatWireSpec.SIGNATURE_LEN} bytes"
        }

        var wirePayload = packet.payload
        var compressed = false
        if (allowCompression && packet.type != BitchatWireSpec.TYPE_FRAGMENT && wirePayload.size >= 140) {
            val deflated = deflateZlib(wirePayload)
            if (deflated.size < wirePayload.size) {
                wirePayload = deflated
                compressed = true
            }
        }
        require(wirePayload.size <= BitchatWireSpec.MAX_PAYLOAD_BYTES) {
            "Payload exceeds ${BitchatWireSpec.MAX_PAYLOAD_BYTES} bytes"
        }

        var flags = 0
        if (packet.recipientId != null) flags = flags or BitchatWireSpec.FLAG_HAS_RECIPIENT
        if (packet.signature != null) flags = flags or BitchatWireSpec.FLAG_HAS_SIGNATURE
        if (compressed) flags = flags or BitchatWireSpec.FLAG_IS_COMPRESSED

        val totalSize = FIXED_HEADER_LEN +
            BitchatWireSpec.SENDER_ID_LEN +
            (if (packet.recipientId != null) BitchatWireSpec.SENDER_ID_LEN else 0) +
            2 +
            wirePayload.size +
            (if (packet.signature != null) BitchatWireSpec.SIGNATURE_LEN else 0)

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        buf.put(packet.version)
        buf.put(packet.type)
        buf.put(packet.ttl.coerceIn(0, BitchatWireSpec.MAX_TTL).toByte())
        buf.putLong(packet.timestampMs)
        buf.put(flags.toByte())
        buf.put(packet.senderId)
        packet.recipientId?.let { buf.put(it) }
        buf.putShort(wirePayload.size.toShort())
        buf.put(wirePayload)
        packet.signature?.let { buf.put(it) }
        return buf.array()
    }

    fun decode(bytes: ByteArray): BitchatPacket? {
        if (bytes.size < FIXED_HEADER_LEN + BitchatWireSpec.SENDER_ID_LEN + 2) return null
        return try {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val version = buf.get()
            if (version != BitchatWireSpec.PROTOCOL_VERSION) return null
            val type = buf.get()
            val ttl = buf.get().toInt() and 0xFF
            val timestampMs = buf.getLong()
            val flags = buf.get().toInt() and 0xFF

            val senderId = ByteArray(BitchatWireSpec.SENDER_ID_LEN)
            buf.get(senderId)

            val recipientId = if ((flags and BitchatWireSpec.FLAG_HAS_RECIPIENT) != 0) {
                if (buf.remaining() < BitchatWireSpec.SENDER_ID_LEN + 2) return null
                ByteArray(BitchatWireSpec.SENDER_ID_LEN).also { buf.get(it) }
            } else {
                null
            }

            if (buf.remaining() < 2) return null
            val payloadLen = buf.getShort().toInt() and 0xFFFF
            if (payloadLen > BitchatWireSpec.MAX_PAYLOAD_BYTES || buf.remaining() < payloadLen) return null

            val rawPayload = ByteArray(payloadLen)
            buf.get(rawPayload)

            val signature = if ((flags and BitchatWireSpec.FLAG_HAS_SIGNATURE) != 0) {
                if (buf.remaining() < BitchatWireSpec.SIGNATURE_LEN) return null
                ByteArray(BitchatWireSpec.SIGNATURE_LEN).also { buf.get(it) }
            } else {
                null
            }

            val isCompressed = (flags and BitchatWireSpec.FLAG_IS_COMPRESSED) != 0
            val payload = if (isCompressed) {
                inflateZlib(rawPayload) ?: return null
            } else {
                rawPayload
            }

            BitchatPacket(
                version = version,
                type = type,
                ttl = ttl.coerceIn(0, BitchatWireSpec.MAX_TTL),
                timestampMs = timestampMs,
                senderId = senderId,
                recipientId = recipientId,
                payload = payload,
                signature = signature,
                isCompressed = isCompressed
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Splits an encoded packet into MTU-safe BLE GATT frames.
     * If it already fits within [maxFrameBytes], returns a single-element list.
     */
    fun splitIntoFrames(
        packet: BitchatPacket,
        maxFrameBytes: Int = BitchatWireSpec.DEFAULT_MAX_FRAME_BYTES
    ): List<ByteArray> {
        val full = encode(packet)
        if (full.size <= maxFrameBytes) return listOf(full)

        val fragmentOverhead = FIXED_HEADER_LEN + BitchatWireSpec.SENDER_ID_LEN + 2 + 8 // 8B frag header
        val chunkBudget = (maxFrameBytes - fragmentOverhead).coerceAtLeast(24)
        val totalChunks = (full.size + chunkBudget - 1) / chunkBudget
        val transferId = ((packet.timestampMs xor full.size.toLong()).toInt() and 0x7FFFFFFF)

        val frames = ArrayList<ByteArray>(totalChunks)
        for (idx in 0 until totalChunks) {
            val start = idx * chunkBudget
            val end = (start + chunkBudget).coerceAtMost(full.size)
            val chunk = full.copyOfRange(start, end)
            val fragPayload = ByteBuffer.allocate(8 + chunk.size).order(ByteOrder.BIG_ENDIAN)
                .putInt(transferId)
                .putShort(idx.toShort())
                .putShort(totalChunks.toShort())
                .put(chunk)
                .array()

            val fragPacket = BitchatPacket(
                version = packet.version,
                type = BitchatWireSpec.TYPE_FRAGMENT,
                ttl = packet.ttl,
                timestampMs = packet.timestampMs,
                senderId = packet.senderId,
                payload = fragPayload
            )
            frames.add(encode(fragPacket, allowCompression = false))
        }
        return frames
    }

    // Raw RFC 1951 DEFLATE (nowrap=true) matches Apple's Compression framework COMPRESSION_ZLIB byte-for-byte
    private fun deflateZlib(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size)
            val buf = ByteArray(256)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateZlib(input: ByteArray): ByteArray? {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(input.size * 2)
            val buf = ByteArray(256)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    total += n
                    if (total > BitchatWireSpec.MAX_PAYLOAD_BYTES * 2) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }
}

/**
 * Bounded LRU packet deduplication ring so relayed packets never cause broadcast loops.
 */
class MeshPacketDeduplicator(private val maxEntries: Int = 512) {
    private val seen = LinkedHashMap<String, Long>(maxEntries + 1, 0.75f, false)

    @Synchronized
    fun markIfNew(dedupKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (seen.containsKey(dedupKey)) return false
        seen[dedupKey] = nowMs
        if (seen.size > maxEntries) {
            val oldest = seen.entries.iterator().next().key
            seen.remove(oldest)
        }
        return true
    }

    @Synchronized
    fun clear() {
        seen.clear()
    }
}

/**
 * Reassembles MTU-split Bitchat FRAGMENT (0x20) packets with strict memory and TTL bounds.
 */
class MeshFragmentReassembler(
    private val maxConcurrentTransfers: Int = 32,
    private val expiryMs: Long = 30_000L
) {
    private data class PartialTransfer(
        val total: Int,
        val createdAtMs: Long,
        val chunks: MutableMap<Int, ByteArray> = mutableMapOf()
    )

    private val transfers = LinkedHashMap<String, PartialTransfer>()

    @Synchronized
    fun ingest(packet: BitchatPacket, nowMs: Long = System.currentTimeMillis()): BitchatPacket? {
        if (packet.type != BitchatWireSpec.TYPE_FRAGMENT) return packet
        if (packet.payload.size < 8) return null

        pruneExpired(nowMs)

        val buf = ByteBuffer.wrap(packet.payload).order(ByteOrder.BIG_ENDIAN)
        val transferId = buf.getInt()
        val index = buf.getShort().toInt() and 0xFFFF
        val total = buf.getShort().toInt() and 0xFFFF
        if (total <= 0 || total > 64 || index >= total) return null

        val chunk = ByteArray(buf.remaining())
        buf.get(chunk)

        val key = "${packet.senderIdHex}:$transferId"
        val transfer = transfers.getOrPut(key) {
            if (transfers.size >= maxConcurrentTransfers) {
                val oldest = transfers.entries.iterator().next().key
                transfers.remove(oldest)
            }
            PartialTransfer(total = total, createdAtMs = nowMs)
        }
        if (transfer.total != total) return null
        transfer.chunks[index] = chunk

        if (transfer.chunks.size < total) return null
        transfers.remove(key)

        val out = ByteArrayOutputStream()
        for (i in 0 until total) {
            val part = transfer.chunks[i] ?: return null
            out.write(part)
        }
        return BitchatPacketCodec.decode(out.toByteArray())
    }

    @Synchronized
    fun clear() {
        transfers.clear()
    }

    private fun pruneExpired(nowMs: Long) {
        val it = transfers.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.createdAtMs > expiryMs) {
                it.remove()
            }
        }
    }
}
