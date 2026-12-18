// File-transfer helpers on the Mac: the ~/Downloads sink for inbound files and
// preparation of outbound files/folders (folders and packages are zipped).

import Foundation
import UniformTypeIdentifiers

/// Writes an inbound file to a hidden partial file in ~/Downloads, then moves it to a
/// unique, non-clobbering name on commit.
final class DownloadsFileSink: InboundFileSink {
    private let directory: URL
    private let finalName: String
    private let partialURL: URL
    private var handle: FileHandle?

    init(name: String, directory: URL = DownloadsFileSink.downloadsDirectory()) throws {
        self.directory = directory
        self.finalName = name
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        partialURL = directory.appendingPathComponent(".\(UUID().uuidString).cliprelay-partial")
        guard FileManager.default.createFile(atPath: partialURL.path, contents: nil) else {
            throw CocoaError(.fileWriteNoPermission)
        }
        handle = try FileHandle(forWritingTo: partialURL)
    }

    static func downloadsDirectory() -> URL {
        FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Downloads")
    }

    func write(_ data: Data) throws {
        guard let handle else { throw CocoaError(.fileWriteUnknown) }
        try handle.write(contentsOf: data)
    }

    func commit() throws -> URL? {
        try handle?.synchronize()
        try handle?.close()
        handle = nil
        let target = DownloadsFileSink.uniqueURL(in: directory, name: finalName)
        try FileManager.default.moveItem(at: partialURL, to: target)
        // Mark as downloaded from another device so Gatekeeper treats executables with care.
        try? (target as NSURL).setResourceValue(
            ["LSQuarantineAgentName": "ClipRelay", "LSQuarantineType": "LSQuarantineTypeOtherDownload"],
            forKey: .quarantinePropertiesKey
        )
        return target
    }

    func abort() {
        try? handle?.close()
        handle = nil
        try? FileManager.default.removeItem(at: partialURL)
    }

    /// "name.ext", then "name (1).ext", "name (2).ext", …
    static func uniqueURL(in directory: URL, name: String) -> URL {
        let fm = FileManager.default
        var candidate = directory.appendingPathComponent(name)
        guard fm.fileExists(atPath: candidate.path) else { return candidate }
        let ns = name as NSString
        let ext = ns.pathExtension
        let stem = ext.isEmpty ? name : ns.deletingPathExtension
        var i = 1
        repeat {
            let next = ext.isEmpty ? "\(stem) (\(i))" : "\(stem) (\(i)).\(ext)"
            candidate = directory.appendingPathComponent(next)
            i += 1
        } while fm.fileExists(atPath: candidate.path)
        return candidate
    }
}

/// A file ready to send: a regular file on disk (possibly a temporary zip of a folder).
struct PreparedFile {
    let url: URL
    let name: String
    let mimeType: String
    let size: Int64
    /// True when `url` is a temporary file we created and must delete after sending.
    let isTemporary: Bool
}

enum OutboundFilePreparer {
    static func mimeType(for url: URL) -> String {
        UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
    }

    /// Resolves the given URLs into sendable files. Directories and bundles are zipped
    /// (with `ditto`, preserving the top-level folder). Unreadable items are skipped.
    static func prepare(_ urls: [URL]) -> [PreparedFile] {
        var result: [PreparedFile] = []
        for url in urls {
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir) else { continue }
            if isDir.boolValue {
                if let zip = zipDirectory(url),
                   let size = fileSize(zip) {
                    result.append(PreparedFile(url: zip, name: zip.lastPathComponent,
                                               mimeType: "application/zip", size: size, isTemporary: true))
                }
            } else if let size = fileSize(url) {
                result.append(PreparedFile(url: url, name: Session.sanitizeFileName(url.lastPathComponent),
                                           mimeType: mimeType(for: url), size: size, isTemporary: false))
            }
        }
        return result
    }

    private static func fileSize(_ url: URL) -> Int64? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = attrs[.size] as? NSNumber else { return nil }
        return size.int64Value
    }

    private static func zipDirectory(_ url: URL) -> URL? {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("ClipRelayOutbound", isDirectory: true)
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        } catch {
            return nil
        }
        let base = Session.sanitizeFileName(url.lastPathComponent)
        let zipURL = tmpDir.appendingPathComponent("\(base).zip")
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        process.arguments = ["-c", "-k", "--sequesterRsrc", "--keepParent", url.path, zipURL.path]
        do {
            try process.run()
            process.waitUntilExit()
        } catch {
            return nil
        }
        return process.terminationStatus == 0 ? zipURL : nil
    }
}
