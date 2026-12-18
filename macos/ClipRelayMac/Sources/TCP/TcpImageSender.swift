import Foundation

enum TcpImageSender {
    /// Connects to a TCP server and sends the given data, optionally prefixed with a nonce.
    /// When `sourceIp` is provided, binds the socket to that local address before connecting
    /// (forces routing over the LAN interface even when a VPN is active).
    static func send(
        host: String,
        port: UInt16,
        data: Data,
        nonce: Data? = nil,
        sourceIp: String? = nil,
        connectTimeoutMs: Int = 3000
    ) throws {
        let fd = try connect(host: host, port: port, sourceIp: sourceIp, connectTimeoutMs: connectTimeoutMs)
        defer { close(fd) }

        // Write nonce prefix if provided
        if let nonce = nonce {
            try SocketIO.writeAll(fd: fd, data: nonce)
        }

        // Write payload
        try SocketIO.writeAll(fd: fd, data: data)
    }

    /// Opens a TCP connection to `host:port` and returns the connected fd (caller closes it).
    /// When `sourceIp` is given, binds to it first so traffic leaves via the LAN interface
    /// even when a VPN owns the default route.
    static func connect(
        host: String,
        port: UInt16,
        sourceIp: String? = nil,
        connectTimeoutMs: Int = 3000
    ) throws -> Int32 {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else {
            throw TcpTransferError.sendFailed("socket() failed: \(errno)")
        }
        var connected = false
        defer { if !connected { close(fd) } }

        var noSigPipe: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))

        // Bind to LAN interface to bypass VPN routing
        if let srcIp = sourceIp {
            var srcAddr = sockaddr_in()
            srcAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            srcAddr.sin_family = sa_family_t(AF_INET)
            srcAddr.sin_port = 0 // OS-assigned source port
            if srcIp.withCString({ inet_pton(AF_INET, $0, &srcAddr.sin_addr) }) == 1 {
                _ = withUnsafePointer(to: &srcAddr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        bind(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
                // If bind fails, proceed without binding (graceful degradation)
            }
        }

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian

        guard host.withCString({ inet_pton(AF_INET, $0, &addr.sin_addr) }) == 1 else {
            throw TcpTransferError.sendFailed("Invalid host address: \(host)")
        }

        // Set send timeout
        var tv = timeval()
        tv.tv_sec = connectTimeoutMs / 1000
        tv.tv_usec = Int32((connectTimeoutMs % 1000) * 1000)
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        let connectResult = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.connect(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard connectResult == 0 else {
            throw TcpTransferError.sendFailed("connect() failed: \(errno)")
        }
        connected = true
        return fd
    }
}

/// Blocking socket helpers shared by image and file transfers.
enum SocketIO {
    static func writeAll(fd: Int32, data: Data) throws {
        try data.withUnsafeBytes { rawPtr in
            guard let baseAddress = rawPtr.baseAddress else { return }
            var offset = 0
            while offset < data.count {
                let n = write(fd, baseAddress.advanced(by: offset), data.count - offset)
                if n < 0 {
                    if errno == EINTR { continue }
                    throw TcpTransferError.sendFailed("write() failed: \(errno)")
                }
                offset += n
            }
        }
    }

    /// Reads exactly `count` bytes or throws (EOF, timeout, or error).
    static func readExactly(fd: Int32, count: Int) throws -> Data {
        var buffer = Data(count: count)
        var offset = 0
        while offset < count {
            let n = buffer.withUnsafeMutableBytes { rawPtr in
                read(fd, rawPtr.baseAddress!.advanced(by: offset), count - offset)
            }
            if n == 0 {
                throw TcpTransferError.streamClosed(received: offset, expected: count)
            }
            if n < 0 {
                if errno == EINTR { continue }
                if errno == EAGAIN || errno == EWOULDBLOCK {
                    throw TcpTransferError.receiveFailed("Timed out")
                }
                throw TcpTransferError.receiveFailed("read() failed: \(errno)")
            }
            offset += n
        }
        return buffer
    }

    static func setTimeouts(fd: Int32, receiveMs: Int, sendMs: Int) {
        var rtv = timeval(tv_sec: receiveMs / 1000, tv_usec: Int32((receiveMs % 1000) * 1000))
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &rtv, socklen_t(MemoryLayout<timeval>.size))
        var stv = timeval(tv_sec: sendMs / 1000, tv_usec: Int32((sendMs % 1000) * 1000))
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &stv, socklen_t(MemoryLayout<timeval>.size))
    }
}
