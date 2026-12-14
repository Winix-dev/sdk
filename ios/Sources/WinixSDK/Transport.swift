import Compression
import Foundation
import Network
import Security

struct Reply {
    let status: Int
    let body: [String: Any]?
    let retryAfter: TimeInterval?
}

protocol Transport: AnyObject {
    func send(path: String, data: Data, compress: Bool, permitted: @escaping () -> Bool, completion: @escaping (Result<Reply, Error>) -> Void)
    func cancel()
}

extension Transport {
    func send(path: String, data: Data, permitted: @escaping () -> Bool, completion: @escaping (Result<Reply, Error>) -> Void) {
        send(path: path, data: data, compress: false, permitted: permitted, completion: completion)
    }
}

enum Gzip {
    private static let table: [UInt32] = (0..<256).map { index -> UInt32 in
        var value = UInt32(index)
        for _ in 0..<8 { value = value & 1 == 1 ? 0xEDB8_8320 ^ (value >> 1) : value >> 1 }
        return value
    }

    static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data { crc = table[Int((crc ^ UInt32(byte)) & 0xFF)] ^ (crc >> 8) }
        return crc ^ 0xFFFF_FFFF
    }

    static func encode(_ data: Data) -> Data? {
        guard !data.isEmpty, data.count < Int(UInt32.max) else { return nil }
        let capacity = data.count + data.count / 8 + 1024
        var deflated = Data(count: capacity)
        let written = deflated.withUnsafeMutableBytes { target -> Int in
            data.withUnsafeBytes { source -> Int in
                guard let output = target.bindMemory(to: UInt8.self).baseAddress, let input = source.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                return compression_encode_buffer(output, capacity, input, data.count, nil, COMPRESSION_ZLIB)
            }
        }
        guard written > 0, written < capacity else { return nil }
        var result = Data([0x1F, 0x8B, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF])
        result.append(deflated.prefix(written))
        for value in [crc32(data), UInt32(truncatingIfNeeded: data.count)] {
            withUnsafeBytes(of: value.littleEndian) { result.append(contentsOf: $0) }
        }
        return result
    }
}

enum TransportError: Error {
    case tooLarge, malformed, incomplete, timedOut, cancelled, unsupported
}

struct ResponseParser {
    static let headLimit = 16384
    static let bodyLimit = 65536
    private static let lineEnd = Data([13, 10])
    private static let headEnd = Data([13, 10, 13, 10])

    private enum Mode {
        case head, fixed(Int), chunkSize, chunkData(Int), chunkEnd, trailers(Int), untilClose, done
    }

    private var buffer = Data()
    private var body = Data()
    private var mode = Mode.head
    private var interim = 0
    private var received = 0
    private var status = 0
    private var headers = [String: String]()
    private(set) var keepAlive = false

    mutating func consume(_ data: Data) throws -> Reply? {
        received += data.count
        guard received <= ResponseParser.headLimit * 5 + ResponseParser.bodyLimit * 2 else { throw TransportError.tooLarge }
        buffer.append(data)
        while true {
            switch mode {
            case .head:
                guard let end = buffer.range(of: ResponseParser.headEnd) else {
                    guard buffer.count <= ResponseParser.headLimit else { throw TransportError.tooLarge }
                    return nil
                }
                guard end.lowerBound - buffer.startIndex <= ResponseParser.headLimit else { throw TransportError.tooLarge }
                let head = Data(buffer[buffer.startIndex..<end.lowerBound])
                buffer = Data(buffer[end.upperBound...])
                try parseHead(head)
            case .fixed(let length):
                guard buffer.count >= length else { return nil }
                body = Data(buffer.prefix(length))
                buffer = Data(buffer.dropFirst(length))
                mode = .done
            case .chunkSize:
                guard let end = buffer.range(of: ResponseParser.lineEnd) else {
                    guard buffer.count <= 64 else { throw TransportError.malformed }
                    return nil
                }
                let line = String(decoding: buffer[buffer.startIndex..<end.lowerBound], as: UTF8.self)
                let digits = line.split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false).first.map { $0.trimmingCharacters(in: .whitespaces) } ?? ""
                guard !digits.isEmpty, digits.count <= 8, let size = Int(digits, radix: 16), size >= 0 else { throw TransportError.malformed }
                guard body.count + size <= ResponseParser.bodyLimit else { throw TransportError.tooLarge }
                buffer = Data(buffer[end.upperBound...])
                mode = size == 0 ? .trailers(0) : .chunkData(size)
            case .chunkData(let size):
                guard buffer.count >= size else { return nil }
                body.append(buffer.prefix(size))
                buffer = Data(buffer.dropFirst(size))
                mode = .chunkEnd
            case .chunkEnd:
                guard buffer.count >= 2 else { return nil }
                guard buffer.prefix(2) == ResponseParser.lineEnd else { throw TransportError.malformed }
                buffer = Data(buffer.dropFirst(2))
                mode = .chunkSize
            case .trailers(let lines):
                guard let end = buffer.range(of: ResponseParser.lineEnd) else {
                    guard buffer.count <= 1024 else { throw TransportError.malformed }
                    return nil
                }
                let empty = end.lowerBound == buffer.startIndex
                buffer = Data(buffer[end.upperBound...])
                if empty { mode = .done } else {
                    guard lines < 16 else { throw TransportError.malformed }
                    mode = .trailers(lines + 1)
                }
            case .untilClose:
                body.append(buffer)
                buffer = Data()
                guard body.count <= ResponseParser.bodyLimit else { throw TransportError.tooLarge }
                return nil
            case .done:
                if !buffer.isEmpty { keepAlive = false }
                return reply()
            }
        }
    }

    mutating func finish() throws -> Reply {
        keepAlive = false
        switch mode {
        case .untilClose, .done:
            mode = .done
            return reply()
        default: throw TransportError.incomplete
        }
    }

    private func reply() -> Reply {
        let encoding = headers["content-encoding"]?.lowercased() ?? "identity"
        let decoded = encoding == "identity" ? try? Wire.decode(body) : nil
        return Reply(status: status, body: decoded, retryAfter: RetryPolicy.retryAfter(headers["retry-after"], date: headers["date"]))
    }

    private mutating func parseHead(_ head: Data) throws {
        let lines = String(decoding: head, as: UTF8.self).components(separatedBy: "\r\n")
        let start = lines[0].split(separator: " ", maxSplits: 2, omittingEmptySubsequences: false)
        guard start.count >= 2, start[0] == "HTTP/1.1" || start[0] == "HTTP/1.0", start[1].count == 3, start[1].allSatisfy({ $0.isASCII && $0.isNumber }),
              let code = Int(start[1]), (100...599).contains(code) else { throw TransportError.malformed }
        var fields = [String: String]()
        for line in lines.dropFirst() {
            guard let separator = line.firstIndex(of: ":") else { throw TransportError.malformed }
            let name = line[..<separator].lowercased()
            let value = line[line.index(after: separator)...].trimmingCharacters(in: .whitespaces)
            guard !name.isEmpty, !name.contains(" "), !name.contains("\t") else { throw TransportError.malformed }
            if let existing = fields[name] {
                if name == "content-length" || name == "transfer-encoding" {
                    guard existing == value else { throw TransportError.malformed }
                } else { fields[name] = existing + ", " + value }
            } else { fields[name] = value }
        }
        if (100...199).contains(code) {
            interim += 1
            guard interim <= 4, code != 101 else { throw TransportError.malformed }
            return
        }
        status = code
        headers = fields
        let chunked = fields["transfer-encoding"].map { $0.lowercased().split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.last == "chunked" } ?? false
        if fields["transfer-encoding"] != nil && !chunked { throw TransportError.malformed }
        if chunked && fields["content-length"] != nil { throw TransportError.malformed }
        if code == 204 || code == 304 {
            mode = .done
        } else if chunked {
            mode = .chunkSize
        } else if let raw = fields["content-length"] {
            guard !raw.isEmpty, raw.count <= 10, raw.allSatisfy({ $0.isASCII && $0.isNumber }), let length = Int(raw) else { throw TransportError.malformed }
            guard length <= ResponseParser.bodyLimit else { throw TransportError.tooLarge }
            mode = length == 0 ? .done : .fixed(length)
        } else {
            mode = .untilClose
        }
        let closing = fields["connection"].map { $0.lowercased().contains("close") } ?? false
        if case .untilClose = mode { keepAlive = false } else { keepAlive = start[0] == "HTTP/1.1" && !closing }
    }
}

final class HTTPTransport: Transport {
    private final class Exchange {
        let id: Int
        let connection: NWConnection
        let payload: Data
        let deadline: DispatchTime
        let reused: Bool
        let permitted: () -> Bool
        let completion: (Result<Reply, Error>) -> Void
        var parser = ResponseParser()
        var receivedAny = false
        var timer: DispatchWorkItem?

        init(id: Int, connection: NWConnection, payload: Data, deadline: DispatchTime, reused: Bool, permitted: @escaping () -> Bool, completion: @escaping (Result<Reply, Error>) -> Void) {
            self.id = id
            self.connection = connection
            self.payload = payload
            self.deadline = deadline
            self.reused = reused
            self.permitted = permitted
            self.completion = completion
        }
    }

    private static let idleSeconds = 4.0
    private let configuration: WinixConfiguration
    private let endpoint: URL
    private let queue = DispatchQueue(label: "app.winix.sdk.transport", qos: .utility)
    private var active: Exchange?
    private var idle: NWConnection?
    private var idleTimer: DispatchWorkItem?
    private var serial = 0

    init(configuration: WinixConfiguration, endpoint: URL? = nil) {
        self.configuration = configuration
        self.endpoint = endpoint ?? configuration.endpoint
    }

    deinit {
        active?.timer?.cancel()
        active?.connection.cancel()
        idleTimer?.cancel()
        idle?.cancel()
    }

    func send(path: String, data: Data, compress: Bool, permitted: @escaping () -> Bool, completion: @escaping (Result<Reply, Error>) -> Void) {
        queue.async { [weak self] in
            guard let self, permitted() else { completion(.failure(TransportError.cancelled)); return }
            if let current = self.active { self.finish(current.id, .failure(TransportError.cancelled)) }
            let encoded = compress ? Gzip.encode(data) : nil
            guard let payload = self.request(path: path, body: encoded ?? data, gzip: encoded != nil) else { completion(.failure(TransportError.unsupported)); return }
            self.begin(payload, .now() + self.configuration.networkTimeout, allowReuse: true, permitted, completion)
        }
    }

    func cancel() {
        queue.async { [weak self] in
            guard let self, let current = self.active else { return }
            self.finish(current.id, .failure(TransportError.cancelled))
        }
    }

    func target() -> (host: String, port: UInt16, secure: Bool, base: String)? {
        guard let components = URLComponents(url: endpoint, resolvingAgainstBaseURL: false), var host = components.host, !host.isEmpty else { return nil }
        if host.hasPrefix("[") && host.hasSuffix("]") { host = String(host.dropFirst().dropLast()) }
        let secure = components.scheme == "https"
        let port = components.port ?? (secure ? 443 : 80)
        guard (1...65535).contains(port), secure || components.scheme == "http" else { return nil }
        var base = components.percentEncodedPath
        while base.hasSuffix("/") { base.removeLast() }
        return (host, UInt16(port), secure, base)
    }

    func request(path: String, body: Data, gzip: Bool) -> Data? {
        guard let target = target() else { return nil }
        let route = target.base + "/" + path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard route.unicodeScalars.allSatisfy({ $0.isASCII && $0.value > 32 && $0.value != 127 }) else { return nil }
        let name = target.host.contains(":") ? "[" + target.host + "]" : target.host
        let authority = target.port == (target.secure ? 443 : 80) ? name : name + ":" + String(target.port)
        let head = "POST \(route) HTTP/1.1\r\nHost: \(authority)\r\nContent-Type: application/json\r\nAccept: application/json\r\nAccept-Encoding: identity\r\n"
            + (gzip ? "Content-Encoding: gzip\r\n" : "") + "User-Agent: WinixSDK/\(Wire.version)\r\nContent-Length: \(body.count)\r\n\r\n"
        return Data(head.utf8) + body
    }

    private func connection() -> NWConnection? {
        guard let target = target(), let port = NWEndpoint.Port(rawValue: target.port) else { return nil }
        let transport = NWProtocolTCP.Options()
        transport.connectionTimeout = max(1, Int(configuration.networkTimeout.rounded(.up)))
        transport.noDelay = true
        var security: NWProtocolTLS.Options?
        if target.secure {
            let options = NWProtocolTLS.Options()
            sec_protocol_options_set_min_tls_protocol_version(options.securityProtocolOptions, .TLSv12)
            sec_protocol_options_add_tls_application_protocol(options.securityProtocolOptions, "http/1.1")
            security = options
        }
        return NWConnection(host: NWEndpoint.Host(target.host), port: port, using: NWParameters(tls: security, tcp: transport))
    }

    private func begin(_ payload: Data, _ deadline: DispatchTime, allowReuse: Bool, _ permitted: @escaping () -> Bool, _ completion: @escaping (Result<Reply, Error>) -> Void) {
        serial += 1
        let id = serial
        var selected: NWConnection?
        var reused = false
        idleTimer?.cancel()
        idleTimer = nil
        if let kept = idle {
            idle = nil
            if allowReuse, case .ready = kept.state {
                selected = kept
                reused = true
            } else {
                kept.stateUpdateHandler = nil
                kept.cancel()
            }
        }
        guard let link = selected ?? connection() else { completion(.failure(TransportError.unsupported)); return }
        let exchange = Exchange(id: id, connection: link, payload: payload, deadline: deadline, reused: reused, permitted: permitted, completion: completion)
        let timer = DispatchWorkItem { [weak self] in self?.finish(id, .failure(TransportError.timedOut)) }
        exchange.timer = timer
        active = exchange
        queue.asyncAfter(deadline: deadline, execute: timer)
        link.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready: self?.transmit(id)
            case .failed(let error), .waiting(let error): self?.finish(id, .failure(error))
            case .cancelled: self?.finish(id, .failure(TransportError.cancelled))
            default: break
            }
        }
        if reused { transmit(id) } else { link.start(queue: queue) }
    }

    private func transmit(_ id: Int) {
        guard let exchange = active, exchange.id == id else { return }
        guard exchange.permitted() else {
            finish(id, .failure(TransportError.cancelled))
            return
        }
        exchange.connection.send(content: exchange.payload, completion: .contentProcessed { [weak self] error in
            if let error { self?.finish(id, .failure(error)) }
        })
        receive(id)
    }

    private func receive(_ id: Int) {
        guard let exchange = active, exchange.id == id else { return }
        exchange.connection.receive(minimumIncompleteLength: 1, maximumLength: 32768) { [weak self] content, _, complete, error in
            guard let self, let exchange = self.active, exchange.id == id else { return }
            do {
                if let content, !content.isEmpty {
                    exchange.receivedAny = true
                    if let reply = try exchange.parser.consume(content) {
                        self.finish(id, .success(reply))
                        return
                    }
                }
                if complete {
                    self.finish(id, .success(try exchange.parser.finish()))
                    return
                }
                if let error {
                    self.finish(id, .failure(error))
                    return
                }
                self.receive(id)
            } catch {
                self.finish(id, .failure(error))
            }
        }
    }

    private func finish(_ id: Int, _ result: Result<Reply, Error>) {
        guard let exchange = active, exchange.id == id else { return }
        active = nil
        exchange.timer?.cancel()
        exchange.connection.stateUpdateHandler = nil
        var reusable = false
        var retry = false
        switch result {
        case .success: reusable = exchange.parser.keepAlive
        case .failure(let error):
            if let known = error as? TransportError, known == .timedOut || known == .cancelled || known == .tooLarge || known == .malformed { retry = false }
            else { retry = exchange.reused && !exchange.receivedAny }
        }
        if retry {
            exchange.connection.cancel()
            guard exchange.permitted() else {
                exchange.completion(.failure(TransportError.cancelled))
                return
            }
            begin(exchange.payload, exchange.deadline, allowReuse: false, exchange.permitted, exchange.completion)
            return
        }
        if reusable {
            let kept = exchange.connection
            idle = kept
            kept.stateUpdateHandler = { [weak self, weak kept] state in
                switch state {
                case .failed, .cancelled, .waiting:
                    if let self, let kept, self.idle === kept {
                        self.idle = nil
                        self.idleTimer?.cancel()
                        kept.cancel()
                    }
                default: break
                }
            }
            let timer = DispatchWorkItem { [weak self, weak kept] in
                guard let self, let kept, self.idle === kept else { return }
                self.idle = nil
                kept.stateUpdateHandler = nil
                kept.cancel()
            }
            idleTimer = timer
            queue.asyncAfter(deadline: .now() + HTTPTransport.idleSeconds, execute: timer)
        } else if case .failure(let error) = result, (error as? TransportError) == .cancelled {
            exchange.connection.forceCancel()
        } else {
            exchange.connection.cancel()
        }
        exchange.completion(result)
    }
}

enum RetryPolicy {
    static func temporary(_ code: Int) -> Bool { code == 408 || code == 429 || ((500...599).contains(code) && code != 501) }
    static func transient(_ code: Int) -> Bool { (300...399).contains(code) || [408, 425, 429].contains(code) || (500...599).contains(code) }
    static func slow(attempt: Int) -> TimeInterval {
        let cap = min(3600, 300 * pow(2, Double(min(max(attempt, 0), 10))))
        return Double.random(in: (cap / 2)...cap)
    }
    static func delay(attempt: Int, minimum: TimeInterval? = nil) -> TimeInterval {
        let cap = min(900, pow(2, Double(min(max(attempt, 0), 10))))
        let floor = minimum.map { $0.isFinite ? $0 : 0 } ?? 0
        return min(86400, max(Double.random(in: (cap / 2)...cap), floor))
    }
    static func retryAfter(_ value: String?, date: String? = nil) -> TimeInterval? {
        guard let value, value.count <= 64 else { return nil }
        if let seconds = Double(value), seconds.isFinite { return min(86400, max(0, seconds)) }
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.timeZone = TimeZone(secondsFromGMT: 0)
        format.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
        guard let target = format.date(from: value) else { return nil }
        let reference = date.flatMap { $0.count <= 64 ? format.date(from: $0) : nil } ?? Date()
        return min(86400, max(0, target.timeIntervalSince(reference)))
    }
}
