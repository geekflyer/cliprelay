// Chunked, authenticated file streaming used by file transfers over TCP.
//
// Wire format (after the 16-byte TCP nonce preamble):
//   repeat: [u32 big-endian frame length][AES-256-GCM sealed chunk]   — plaintext chunks, ≤ chunkSize each
//   then:   [u32 big-endian frame length][sealed 32-byte SHA-256 of the whole plaintext]  — trailer
// The receiver knows the exact plaintext size from the OFFER, so it knows when the
// trailer is due. Each chunk is authenticated (GCM) and the trailer hash binds order and
// completeness. The receiver then answers with one byte: ackOK or ackFail.
// Must stay byte-compatible with android/.../tcp/FileStreamCodec.kt.

import CryptoKit
import Foundation

enum FileStreamCodec {
    static let chunkSize = 256 * 1024
    static let gcmOverhead = 28
    static let maxFrameSize = chunkSize + gcmOverhead
    static let ackOK: UInt8 = 1
    static let ackFail: UInt8 = 0
    /// Hard upper bound on a single file (plaintext bytes).
    static let maxFileSize: Int64 = 4 * 1024 * 1024 * 1024

    enum CodecError: Error, LocalizedError {
        case sourceEnded(sent: Int64, expected: Int64)
        case invalidFrameLength(Int)
        case overrun
        case hashMismatch

        var errorDescription: String? {
            switch self {
            case .sourceEnded(let sent, let expected): return "Source ended after \(sent) of \(expected) bytes"
            case .invalidFrameLength(let len): return "Invalid frame length: \(len)"
            case .overrun: return "Chunk overruns declared size"
            case .hashMismatch: return "File hash mismatch"
            }
        }
    }

    /// Encrypts exactly `size` bytes pulled from `read` (returns up to n bytes; empty = EOF)
    /// and pushes frames through `write`, followed by the hash trailer. Returns the SHA-256.
    @discardableResult
    static func send(
        size: Int64,
        key: SymmetricKey,
        read: (Int) throws -> Data,
        write: (Data) throws -> Void,
        progress: (Int64) -> Void = { _ in }
    ) throws -> Data {
        var hasher = SHA256()
        var sent: Int64 = 0
        while sent < size {
            let want = Int(min(Int64(chunkSize), size - sent))
            var chunk = Data()
            chunk.reserveCapacity(want)
            while chunk.count < want {
                let piece = try read(want - chunk.count)
                if piece.isEmpty { throw CodecError.sourceEnded(sent: sent + Int64(chunk.count), expected: size) }
                chunk.append(piece)
            }
            hasher.update(data: chunk)
            try write(frame(try E2ECrypto.seal(chunk, key: key)))
            sent += Int64(chunk.count)
            progress(sent)
        }
        let hash = Data(hasher.finalize())
        try write(frame(try E2ECrypto.seal(hash, key: key)))
        return hash
    }

    /// Reads frames via `readExactly` until `size` plaintext bytes and the trailer have
    /// arrived, handing plaintext to `write`. Returns the verified SHA-256.
    @discardableResult
    static func receive(
        size: Int64,
        key: SymmetricKey,
        readExactly: (Int) throws -> Data,
        write: (Data) throws -> Void,
        progress: (Int64) -> Void = { _ in }
    ) throws -> Data {
        var hasher = SHA256()
        var received: Int64 = 0
        while received < size {
            let plain = try E2ECrypto.open(try readFrame(readExactly), key: key)
            if plain.isEmpty || received + Int64(plain.count) > size { throw CodecError.overrun }
            hasher.update(data: plain)
            try write(plain)
            received += Int64(plain.count)
            progress(received)
        }
        let expected = Data(hasher.finalize())
        let trailer = try E2ECrypto.open(try readFrame(readExactly), key: key)
        guard trailer.count == expected.count else { throw CodecError.hashMismatch }
        var diff: UInt8 = 0
        for i in 0..<expected.count { diff |= expected[i] ^ trailer[trailer.startIndex + i] }
        guard diff == 0 else { throw CodecError.hashMismatch }
        return expected
    }

    private static func frame(_ sealed: Data) -> Data {
        var out = Data(capacity: sealed.count + 4)
        var len = UInt32(sealed.count).bigEndian
        withUnsafeBytes(of: &len) { out.append(contentsOf: $0) }
        out.append(sealed)
        return out
    }

    private static func readFrame(_ readExactly: (Int) throws -> Data) throws -> Data {
        let header = try readExactly(4)
        let len = header.withUnsafeBytes { Int(UInt32(bigEndian: $0.loadUnaligned(as: UInt32.self))) }
        guard len > gcmOverhead, len <= maxFrameSize else { throw CodecError.invalidFrameLength(len) }
        return try readExactly(len)
    }
}
