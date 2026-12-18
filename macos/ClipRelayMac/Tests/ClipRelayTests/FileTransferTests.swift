import CryptoKit
import XCTest
@testable import ClipRelay

final class FileTransferTests: XCTestCase {
    private let key = SymmetricKey(data: Data((0..<32).map { UInt8($0) }))

    private func encode(_ data: Data, declared: Int64? = nil) throws -> Data {
        var offset = 0
        var wire = Data()
        try FileStreamCodec.send(
            size: declared ?? Int64(data.count), key: key,
            read: { n in
                let end = min(offset + n, data.count)
                defer { offset = end }
                return data.subdata(in: offset..<end)
            },
            write: { wire.append($0) }
        )
        return wire
    }

    private func decode(_ wire: Data, size: Int64, key: SymmetricKey? = nil) throws -> Data {
        var offset = 0
        var out = Data()
        try FileStreamCodec.receive(
            size: size, key: key ?? self.key,
            readExactly: { n in
                guard offset + n <= wire.count else { throw TcpTransferError.streamClosed(received: 0, expected: n) }
                defer { offset += n }
                return wire.subdata(in: offset..<offset + n)
            },
            write: { out.append($0) }
        )
        return out
    }

    func testRoundTripMultiChunk() throws {
        let data = Data((0..<(FileStreamCodec.chunkSize * 2 + 99)).map { UInt8($0 % 253) })
        XCTAssertEqual(try decode(try encode(data), size: Int64(data.count)), data)
    }

    func testRoundTripEmpty() throws {
        XCTAssertEqual(try decode(try encode(Data()), size: 0), Data())
    }

    func testTamperedFrameFails() throws {
        var wire = try encode(Data(repeating: 1, count: 1000))
        wire[40] ^= 0x01
        XCTAssertThrowsError(try decode(wire, size: 1000))
    }

    func testTruncatedFails() throws {
        let wire = try encode(Data(repeating: 2, count: 5000))
        XCTAssertThrowsError(try decode(wire.prefix(wire.count - 10), size: 5000))
    }

    func testWrongKeyFails() throws {
        let wire = try encode(Data(repeating: 3, count: 100))
        XCTAssertThrowsError(try decode(wire, size: 100, key: SymmetricKey(size: .bits256)))
    }

    func testShortSourceFails() {
        XCTAssertThrowsError(try encode(Data(count: 10), declared: 20))
    }

    /// Shared fixture also decoded by Android's FileStreamCodecTest.
    func testDecodesCrossPlatformFixture() throws {
        var dir = URL(fileURLWithPath: #filePath)
        var fixture: URL?
        while dir.path != "/" {
            let candidate = dir.appendingPathComponent("test-fixtures/protocol/tcp/file_stream_fixture.json")
            if FileManager.default.fileExists(atPath: candidate.path) { fixture = candidate; break }
            dir.deleteLastPathComponent()
        }
        let url = try XCTUnwrap(fixture)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        let fixtureKey = SymmetricKey(data: try XCTUnwrap(E2ECrypto.hexToData(json["keyHex"] as! String)))
        let size = (json["size"] as! NSNumber).int64Value
        let wire = try XCTUnwrap(Data(base64Encoded: json["wireBase64"] as! String))
        let plain = try decode(wire, size: size, key: fixtureKey)
        XCTAssertEqual(plain, Data((0..<Int(size)).map { UInt8(($0 * 7 + 3) % 251) }))
    }

    func testSanitizeFileName() {
        XCTAssertEqual(Session.sanitizeFileName("../../etc/passwd"), "passwd")
        XCTAssertEqual(Session.sanitizeFileName("a\\b.txt"), "b.txt")
        XCTAssertEqual(Session.sanitizeFileName(""), "file")
        XCTAssertEqual(Session.sanitizeFileName("..."), "file")
        XCTAssertEqual(Session.sanitizeFileName(".hidden"), "hidden")
        XCTAssertEqual(Session.sanitizeFileName("a\u{0}b.txt"), "ab.txt")
        let cleaned = Session.sanitizeFileName(String(repeating: "x", count: 300) + ".pdf")
        XCTAssertLessThanOrEqual(cleaned.count, 181)
        XCTAssertTrue(cleaned.hasSuffix(".pdf"))
    }

    func testDownloadsSinkWritesUniqueNames() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        for i in 0..<3 {
            let sink = try DownloadsFileSink(name: "report.pdf", directory: dir)
            try sink.write(Data([UInt8(i)]))
            _ = try sink.commit()
        }
        let names = try FileManager.default.contentsOfDirectory(atPath: dir.path).sorted()
        XCTAssertEqual(names, ["report (1).pdf", "report (2).pdf", "report.pdf"])
    }

    func testDownloadsSinkAbortLeavesNothing() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let sink = try DownloadsFileSink(name: "x.bin", directory: dir)
        try sink.write(Data([1, 2, 3]))
        sink.abort()
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: dir.path), [])
    }
}
