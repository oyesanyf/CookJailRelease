import Foundation
import Compression
import CryptoKit
import Security

/// Clean-room implementation of the public-domain Bitchat v2 BLE mesh binary packet protocol.
/// Wire-identical to Android BitchatPacketCodec (raw RFC 1951 DEFLATE via COMPRESSION_ZLIB).
public enum BitchatWireSpec {
    public static let serviceUuidString = "F47B5E2D-4A9E-4C5A-9B3F-8E1D2C3A4B5C"
    public static let characteristicUuidString = "A1B2C3D4-E5F6-4A5B-8C9D-0E1F2A3B4C5D"

    public static let protocolVersion: UInt8 = 0x02
    public static let defaultTtl: Int = 4
    public static let maxTtl: Int = 7
    public static let senderIdLen: Int = 8
    public static let signatureLen: Int = 64
    public static let maxPayloadBytes: Int = 4096
    public static let maxUserMessageChars: Int = 240
    public static let defaultMaxFrameBytes: Int = 180

    public static let typeAnnounce: UInt8 = 0x01
    public static let typeMessage: UInt8 = 0x02
    public static let typeLeave: UInt8 = 0x03
    public static let typeFragment: UInt8 = 0x20

    public static let flagHasRecipient: UInt8 = 0x01
    public static let flagHasSignature: UInt8 = 0x02
    public static let flagIsCompressed: UInt8 = 0x04

    public static func generateEphemeralSenderId() -> Data {
        var bytes = [UInt8](repeating: 0, count: senderIdLen)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        if status != errSecSuccess {
            for i in 0..<bytes.count {
                bytes[i] = UInt8.random(in: 0...255)
            }
        }
        return Data(bytes)
    }

    public static func toHex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    public static func defaultEphemeralHandle(senderId: Data) -> String {
        let suffix = String(toHex(senderId).prefix(4)).uppercased()
        return "Div5-\(suffix)"
    }

    public static func sanitizeUserMessage(_ raw: String) -> String {
        let scalars = raw.unicodeScalars.map { scalar -> Character in
            if scalar.value < 0x20 || scalar.value == 0x7F {
                return " "
            }
            return Character(scalar)
        }
        let collapsed = String(scalars)
            .components(separatedBy: .whitespacesAndNewlines)
            .filter { !$0.isEmpty }
            .joined(separator: " ")
        return String(collapsed.prefix(maxUserMessageChars))
    }
}

public struct BitchatPacket: Equatable, Sendable {
    public let version: UInt8
    public let type: UInt8
    public let ttl: Int
    public let timestampMs: Int64
    public let senderId: Data
    public let recipientId: Data?
    public let payload: Data
    public let signature: Data?
    public let isCompressed: Bool

    public init(
        version: UInt8 = BitchatWireSpec.protocolVersion,
        type: UInt8,
        ttl: Int = BitchatWireSpec.defaultTtl,
        timestampMs: Int64,
        senderId: Data,
        recipientId: Data? = nil,
        payload: Data,
        signature: Data? = nil,
        isCompressed: Bool = false
    ) {
        self.version = version
        self.type = type
        self.ttl = ttl
        self.timestampMs = timestampMs
        self.senderId = senderId
        self.recipientId = recipientId
        self.payload = payload
        self.signature = signature
        self.isCompressed = isCompressed
    }

    public var senderIdHex: String {
        BitchatWireSpec.toHex(senderId)
    }

    /// Deterministic dedup fingerprint excluding the volatile TTL byte.
    public func dedupKey() -> String {
        var hasher = SHA256()
        hasher.update(data: Data([version, type]))
        var tsBig = UInt64(bitPattern: timestampMs).bigEndian
        withUnsafeBytes(of: &tsBig) { hasher.update(bufferPointer: $0) }
        hasher.update(data: senderId)
        if let recipientId { hasher.update(data: recipientId) }
        hasher.update(data: payload)
        let digest = Data(hasher.finalize().prefix(16))
        return BitchatWireSpec.toHex(digest)
    }

    public func withDecrementedTtl() -> BitchatPacket? {
        guard ttl > 1 else { return nil }
        return BitchatPacket(
            version: version,
            type: type,
            ttl: min(max(ttl - 1, 1), BitchatWireSpec.maxTtl),
            timestampMs: timestampMs,
            senderId: senderId,
            recipientId: recipientId,
            payload: payload,
            signature: signature,
            isCompressed: isCompressed
        )
    }
}

public enum BitchatPacketCodec {
    private static let fixedHeaderLen = 12

    public static func encode(_ packet: BitchatPacket, allowCompression: Bool = true) -> Data {
        precondition(packet.senderId.count == BitchatWireSpec.senderIdLen)
        if let recipient = packet.recipientId {
            precondition(recipient.count == BitchatWireSpec.senderIdLen)
        }
        if let sig = packet.signature {
            precondition(sig.count == BitchatWireSpec.signatureLen)
        }

        var wirePayload = packet.payload
        var compressed = false
        if allowCompression && packet.type != BitchatWireSpec.typeFragment && wirePayload.count >= 140 {
            if let deflated = deflateRaw(wirePayload), deflated.count < wirePayload.count {
                wirePayload = deflated
                compressed = true
            }
        }
        precondition(wirePayload.count <= BitchatWireSpec.maxPayloadBytes)

        var flags: UInt8 = 0
        if packet.recipientId != nil { flags |= BitchatWireSpec.flagHasRecipient }
        if packet.signature != nil { flags |= BitchatWireSpec.flagHasSignature }
        if compressed { flags |= BitchatWireSpec.flagIsCompressed }

        var out = Data()
        out.reserveCapacity(fixedHeaderLen + BitchatWireSpec.senderIdLen + 2 + wirePayload.count + 64)
        out.append(packet.version)
        out.append(packet.type)
        out.append(UInt8(min(max(packet.ttl, 0), BitchatWireSpec.maxTtl)))
        appendBigEndianUInt64(UInt64(bitPattern: packet.timestampMs), to: &out)
        out.append(flags)
        out.append(packet.senderId)
        if let recipient = packet.recipientId {
            out.append(recipient)
        }
        appendBigEndianUInt16(UInt16(wirePayload.count), to: &out)
        out.append(wirePayload)
        if let sig = packet.signature {
            out.append(sig)
        }
        return out
    }

    public static func decode(_ data: Data) -> BitchatPacket? {
        let minLen = fixedHeaderLen + BitchatWireSpec.senderIdLen + 2
        guard data.count >= minLen else { return nil }
        let bytes = [UInt8](data)
        var offset = 0

        let version = bytes[offset]; offset += 1
        guard version == BitchatWireSpec.protocolVersion else { return nil }
        let type = bytes[offset]; offset += 1
        let ttl = Int(bytes[offset]); offset += 1
        guard let tsUnsigned = readBigEndianUInt64(bytes, offset: offset) else { return nil }
        let timestampMs = Int64(bitPattern: tsUnsigned)
        offset += 8
        let flags = bytes[offset]; offset += 1

        let senderId = Data(bytes[offset..<(offset + BitchatWireSpec.senderIdLen)])
        offset += BitchatWireSpec.senderIdLen

        var recipientId: Data? = nil
        if (flags & BitchatWireSpec.flagHasRecipient) != 0 {
            guard bytes.count - offset >= BitchatWireSpec.senderIdLen + 2 else { return nil }
            recipientId = Data(bytes[offset..<(offset + BitchatWireSpec.senderIdLen)])
            offset += BitchatWireSpec.senderIdLen
        }

        guard let payloadLenU16 = readBigEndianUInt16(bytes, offset: offset) else { return nil }
        let payloadLen = Int(payloadLenU16)
        offset += 2
        guard payloadLen <= BitchatWireSpec.maxPayloadBytes, bytes.count - offset >= payloadLen else { return nil }

        let rawPayload = Data(bytes[offset..<(offset + payloadLen)])
        offset += payloadLen

        var signature: Data? = nil
        if (flags & BitchatWireSpec.flagHasSignature) != 0 {
            guard bytes.count - offset >= BitchatWireSpec.signatureLen else { return nil }
            signature = Data(bytes[offset..<(offset + BitchatWireSpec.signatureLen)])
            offset += BitchatWireSpec.signatureLen
        }

        let isCompressed = (flags & BitchatWireSpec.flagIsCompressed) != 0
        let payload: Data
        if isCompressed {
            guard let inflated = inflateRaw(rawPayload) else { return nil }
            payload = inflated
        } else {
            payload = rawPayload
        }

        return BitchatPacket(
            version: version,
            type: type,
            ttl: min(max(ttl, 0), BitchatWireSpec.maxTtl),
            timestampMs: timestampMs,
            senderId: senderId,
            recipientId: recipientId,
            payload: payload,
            signature: signature,
            isCompressed: isCompressed
        )
    }

    public static func splitIntoFrames(
        _ packet: BitchatPacket,
        maxFrameBytes: Int = BitchatWireSpec.defaultMaxFrameBytes
    ) -> [Data] {
        let full = encode(packet)
        if full.count <= maxFrameBytes { return [full] }

        let fragmentOverhead = fixedHeaderLen + BitchatWireSpec.senderIdLen + 2 + 8
        let chunkBudget = max(24, maxFrameBytes - fragmentOverhead)
        let totalChunks = (full.count + chunkBudget - 1) / chunkBudget
        let transferId = UInt32(truncatingIfNeeded: (packet.timestampMs ^ Int64(full.count)) & 0x7FFF_FFFF)

        var frames: [Data] = []
        frames.reserveCapacity(totalChunks)
        for idx in 0..<totalChunks {
            let start = idx * chunkBudget
            let end = min(start + chunkBudget, full.count)
            let chunk = full.subdata(in: start..<end)

            var fragPayload = Data()
            fragPayload.reserveCapacity(8 + chunk.count)
            appendBigEndianUInt32(transferId, to: &fragPayload)
            appendBigEndianUInt16(UInt16(idx), to: &fragPayload)
            appendBigEndianUInt16(UInt16(totalChunks), to: &fragPayload)
            fragPayload.append(chunk)

            let fragPacket = BitchatPacket(
                version: packet.version,
                type: BitchatWireSpec.typeFragment,
                ttl: packet.ttl,
                timestampMs: packet.timestampMs,
                senderId: packet.senderId,
                payload: fragPayload
            )
            frames.append(encode(fragPacket, allowCompression: false))
        }
        return frames
    }

    private static func deflateRaw(_ input: Data) -> Data? {
        guard !input.isEmpty else { return Data() }
        let dstCap = max(input.count + 64, 256)
        var dst = [UInt8](repeating: 0, count: dstCap)
        let compressedSize: Int = input.withUnsafeBytes { srcPtr in
            guard let srcBase = srcPtr.bindMemory(to: UInt8.self).baseAddress else { return 0 }
            return compression_encode_buffer(
                &dst, dstCap,
                srcBase, input.count,
                nil,
                COMPRESSION_ZLIB
            )
        }
        guard compressedSize > 0 else { return nil }
        return Data(dst.prefix(compressedSize))
    }

    private static func inflateRaw(_ input: Data) -> Data? {
        guard !input.isEmpty else { return Data() }
        let dstCap = BitchatWireSpec.maxPayloadBytes * 2
        var dst = [UInt8](repeating: 0, count: dstCap)
        let decodedSize: Int = input.withUnsafeBytes { srcPtr in
            guard let srcBase = srcPtr.bindMemory(to: UInt8.self).baseAddress else { return 0 }
            return compression_decode_buffer(
                &dst, dstCap,
                srcBase, input.count,
                nil,
                COMPRESSION_ZLIB
            )
        }
        guard decodedSize > 0 else { return nil }
        return Data(dst.prefix(decodedSize))
    }

    private static func appendBigEndianUInt16(_ value: UInt16, to data: inout Data) {
        var big = value.bigEndian
        withUnsafeBytes(of: &big) { data.append(contentsOf: $0) }
    }

    private static func appendBigEndianUInt32(_ value: UInt32, to data: inout Data) {
        var big = value.bigEndian
        withUnsafeBytes(of: &big) { data.append(contentsOf: $0) }
    }

    private static func appendBigEndianUInt64(_ value: UInt64, to data: inout Data) {
        var big = value.bigEndian
        withUnsafeBytes(of: &big) { data.append(contentsOf: $0) }
    }

    private static func readBigEndianUInt16(_ bytes: [UInt8], offset: Int) -> UInt16? {
        guard bytes.count - offset >= 2 else { return nil }
        return (UInt16(bytes[offset]) << 8) | UInt16(bytes[offset + 1])
    }

    private static func readBigEndianUInt32(_ bytes: [UInt8], offset: Int) -> UInt32? {
        guard bytes.count - offset >= 4 else { return nil }
        return (UInt32(bytes[offset]) << 24)
            | (UInt32(bytes[offset + 1]) << 16)
            | (UInt32(bytes[offset + 2]) << 8)
            | UInt32(bytes[offset + 3])
    }

    private static func readBigEndianUInt64(_ bytes: [UInt8], offset: Int) -> UInt64? {
        guard bytes.count - offset >= 8 else { return nil }
        var val: UInt64 = 0
        for i in 0..<8 {
            val = (val << 8) | UInt64(bytes[offset + i])
        }
        return val
    }
}

public final class MeshPacketDeduplicator: @unchecked Sendable {
    private let maxEntries: Int
    private let lock = NSLock()
    private var order: [String] = []
    private var set: Set<String> = []

    public init(maxEntries: Int = 512) {
        self.maxEntries = max(maxEntries, 1)
    }

    public func markIfNew(_ key: String) -> Bool {
        lock.withLock {
            if set.contains(key) { return false }
            set.insert(key)
            order.append(key)
            if order.count > maxEntries {
                let oldest = order.removeFirst()
                set.remove(oldest)
            }
            return true
        }
    }

    public func clear() {
        lock.withLock {
            order.removeAll()
            set.removeAll()
        }
    }
}

public final class MeshFragmentReassembler: @unchecked Sendable {
    private struct PartialTransfer {
        let total: Int
        let createdAtMs: Int64
        var chunks: [Int: Data]
    }

    private let maxConcurrentTransfers: Int
    private let expiryMs: Int64
    private let lock = NSLock()
    private var transfers: [String: PartialTransfer] = [:]
    private var insertionOrder: [String] = []

    public init(maxConcurrentTransfers: Int = 32, expiryMs: Int64 = 30_000) {
        self.maxConcurrentTransfers = max(maxConcurrentTransfers, 1)
        self.expiryMs = expiryMs
    }

    public func ingest(_ packet: BitchatPacket, nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> BitchatPacket? {
        guard packet.type == BitchatWireSpec.typeFragment else { return packet }
        guard packet.payload.count >= 8 else { return nil }

        let bytes = [UInt8](packet.payload)
        let transferId = (UInt32(bytes[0]) << 24) | (UInt32(bytes[1]) << 16) | (UInt32(bytes[2]) << 8) | UInt32(bytes[3])
        let index = Int((UInt16(bytes[4]) << 8) | UInt16(bytes[5]))
        let total = Int((UInt16(bytes[6]) << 8) | UInt16(bytes[7]))
        guard total > 0, total <= 64, index < total else { return nil }

        let chunk = Data(bytes[8...])
        let key = "\(packet.senderIdHex):\(transferId)"

        return lock.withLock {
            pruneExpiredLocked(nowMs: nowMs)
            if transfers[key] == nil {
                if insertionOrder.count >= maxConcurrentTransfers, let oldest = insertionOrder.first {
                    insertionOrder.removeFirst()
                    transfers.removeValue(forKey: oldest)
                }
                transfers[key] = PartialTransfer(total: total, createdAtMs: nowMs, chunks: [:])
                insertionOrder.append(key)
            }
            guard var entry = transfers[key], entry.total == total else { return nil }
            entry.chunks[index] = chunk
            transfers[key] = entry

            guard entry.chunks.count == total else { return nil }
            transfers.removeValue(forKey: key)
            insertionOrder.removeAll { $0 == key }

            var full = Data()
            for i in 0..<total {
                guard let part = entry.chunks[i] else { return nil }
                full.append(part)
            }
            return BitchatPacketCodec.decode(full)
        }
    }

    public func clear() {
        lock.withLock {
            transfers.removeAll()
            insertionOrder.removeAll()
        }
    }

    private func pruneExpiredLocked(nowMs: Int64) {
        let expiredKeys = transfers.compactMap { (k, v) in (nowMs - v.createdAtMs > expiryMs) ? k : nil }
        for k in expiredKeys {
            transfers.removeValue(forKey: k)
            insertionOrder.removeAll { $0 == k }
        }
    }
}
