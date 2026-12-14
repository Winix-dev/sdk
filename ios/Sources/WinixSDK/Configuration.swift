import Foundation

public struct WinixConfiguration: Equatable {
    public var appID: String
    public var developmentEndpoint: URL?
    public var environment: String
    public var collectionEnabled: Bool
    public var collectDeviceSignals: Bool
    public var collectAdvertisingID: Bool
    public var allowLocalHTTP: Bool
    public var maxEvents: Int
    public var maxQueueBytes: Int
    public var retention: TimeInterval
    public var networkTimeout: TimeInterval
    public var diagnosticsLevel: String
    public var remoteDiagnostics: Bool
    public var localLogs: Bool
    public var developmentTrackingEndpoint: URL?

    public static let productionEndpoint = URL(string: "https://api-business.winix.online")!
    public static let productionTrackingEndpoint = URL(string: "https://tracking-business.winix.online")!

    static var developmentBuild: Bool = {
        #if DEBUG || targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }()

    public var endpoint: URL { developmentEndpoint ?? WinixConfiguration.productionEndpoint }
    public var trackingEndpoint: URL? { developmentEndpoint == nil ? WinixConfiguration.productionTrackingEndpoint : developmentTrackingEndpoint }

    public init(appID: String, developmentEndpoint: URL? = nil, environment: String = "production", collectionEnabled: Bool = true,
                collectDeviceSignals: Bool = false, collectAdvertisingID: Bool = false,
                allowLocalHTTP: Bool = false, maxEvents: Int = 10000, maxQueueBytes: Int = 10485760,
                retention: TimeInterval = 604800, networkTimeout: TimeInterval = 10,
                diagnosticsLevel: String = "auto", remoteDiagnostics: Bool = true, localLogs: Bool = false,
                developmentTrackingEndpoint: URL? = nil) {
        self.appID = appID
        self.developmentEndpoint = developmentEndpoint
        self.environment = environment
        self.collectionEnabled = collectionEnabled
        self.collectDeviceSignals = collectDeviceSignals
        self.collectAdvertisingID = collectAdvertisingID
        self.allowLocalHTTP = allowLocalHTTP
        self.maxEvents = maxEvents
        self.maxQueueBytes = maxQueueBytes
        self.retention = retention
        self.networkTimeout = networkTimeout
        self.diagnosticsLevel = diagnosticsLevel
        self.remoteDiagnostics = remoteDiagnostics
        self.localLogs = localLogs
        self.developmentTrackingEndpoint = developmentTrackingEndpoint
    }

    static let productionEnvironment = "production"

    func forBuild(developmentBuild: Bool) -> WinixConfiguration {
        guard !developmentBuild, developmentEndpoint != nil || developmentTrackingEndpoint != nil || environment != Self.productionEnvironment else { return self }
        var production = self
        production.developmentEndpoint = nil
        production.developmentTrackingEndpoint = nil
        production.environment = Self.productionEnvironment
        return production
    }

    static func onLink(_ raw: String) -> Bool {
        let host = raw.trimmingCharacters(in: CharacterSet(charactersIn: "[]")).lowercased()
        if host.hasSuffix(".local") || host == "local" { return true }
        var v4 = in_addr()
        if inet_pton(AF_INET, host, &v4) == 1 {
            let bytes = withUnsafeBytes(of: v4.s_addr) { Array($0) }
            return bytes[0] == 10 || (bytes[0] == 172 && (16...31).contains(bytes[1])) || (bytes[0] == 192 && bytes[1] == 168) || (bytes[0] == 169 && bytes[1] == 254)
        }
        var v6 = in6_addr()
        if inet_pton(AF_INET6, host.components(separatedBy: "%")[0], &v6) == 1 {
            let bytes = withUnsafeBytes(of: v6) { Array($0) }
            return bytes[0] & 0xfe == 0xfc || (bytes[0] == 0xfe && bytes[1] & 0xc0 == 0x80)
        }
        return false
    }

    func validate() throws {
        guard appID.range(of: "^app_[0-7][0-9a-hjkmnp-tv-z]{25}$", options: .regularExpression) != nil,
              ["production", "development"].contains(environment),
              acceptable(endpoint), trackingEndpoint.map(acceptable) ?? true, developmentTrackingEndpoint.map(acceptable) ?? true,
              (1...100000).contains(maxEvents), (1024...104857600).contains(maxQueueBytes),
              retention > 0, !retention.isNaN, (0.5...30).contains(networkTimeout), TraceLevel.names.contains(diagnosticsLevel) else { throw SDKError.invalidConfiguration }
    }

    private func acceptable(_ url: URL) -> Bool {
        guard url.user == nil, url.password == nil, url.query == nil, url.fragment == nil, let host = url.host, !host.isEmpty else { return false }
        let local = ["127.0.0.1", "localhost", "::1", "[::1]"].contains(host)
        let developmentNetwork = allowLocalHTTP && environment == "development"
        return (!WinixConfiguration.onLink(host) || developmentNetwork) && (url.scheme == "https" || (url.scheme == "http" && local && developmentNetwork))
    }
}

public struct WinixTrackResult {
    public let accepted: Bool
    public let eventID: String?
    public let reason: String?
}

public struct WinixDiagnostics {
    public let enabled: Bool
    public let installationID: String?
    public let queued: Int
    public let queueBytes: Int
    public let rejected: Int
    public let expired: Int
    public let lastHTTPStatus: Int?
    public let lastError: String?
    public let attributionStatus: String?
    public let attributionMethod: String?
    public let sources: [String: String]
    public var diagnosticsQueued = 0
    public var diagnosticsDropped = 0
    public var diagnosticsRemote = false
}

enum SDKError: Error {
    case invalidConfiguration, invalidEvent, invalidJSON, storageUnavailable, storageCorrupt, queueFull, unsupportedProcess
}

enum Wire {
    static let version = "0.3.0"
    static func id() -> String { UUID().uuidString.lowercased() }
    static func now() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    static func scheme(_ bundle: String) -> String { "wnx-" + bundle.lowercased().replacingOccurrences(of: "_", with: "-") }
    static func encode(_ value: [String: Any]) throws -> Data {
        guard JSONSerialization.isValidJSONObject(value) else { throw SDKError.invalidJSON }
        return try JSONSerialization.data(withJSONObject: value, options: [.sortedKeys, .withoutEscapingSlashes])
    }
    static func decode(_ value: Data) throws -> [String: Any] {
        guard let result = try JSONSerialization.jsonObject(with: value) as? [String: Any] else { throw SDKError.invalidJSON }
        return result
    }
    static func message(_ type: String, id: String, createdAt: Int64, data: [String: Any]) -> [String: Any] {
        ["id": id, "type": type, "created_at": createdAt, "data": data]
    }
    static func signal(_ kind: String, _ data: [String: Any], id: String = Wire.id(), at: Int64 = Wire.now()) -> [String: Any] {
        var content = data
        content["kind"] = kind
        return message("signal", id: id, createdAt: at, data: content)
    }
    static func isAdvertising(_ message: [String: Any]) -> Bool {
        message["type"] as? String == "signal" && (message["data"] as? [String: Any])?["kind"] as? String == "advertising_id"
    }
    static func properties(_ value: [String: Any]) throws -> Data {
        var budget = (nodes: 2048, bytes: 8192)
        try validate(value, depth: 0, budget: &budget)
        let data = try encode(value.mapValues(clean))
        guard data.count <= 8192 else { throw SDKError.invalidEvent }
        return data
    }
    static func clean(_ value: Any) -> Any {
        switch value {
        case let text as String: return text.replacingOccurrences(of: "\u{0}", with: "\u{FFFD}")
        case let map as [String: Any]: return map.mapValues(clean)
        case let array as [Any]: return array.map(clean)
        default: return value
        }
    }
    static func validate(_ value: Any, depth: Int, budget: inout (nodes: Int, bytes: Int)) throws {
        budget.nodes -= 1
        guard depth <= 4, budget.nodes >= 0, budget.bytes >= 0 else { throw SDKError.invalidEvent }
        switch value {
        case is NSNull: break
        case let map as [String: Any]:
            guard map.count <= 50 else { throw SDKError.invalidEvent }
            for (key, item) in map {
                guard key.range(of: "^[A-Za-z][A-Za-z0-9_]{0,63}$", options: .regularExpression) != nil,
                      !key.hasPrefix("winix_") else { throw SDKError.invalidEvent }
                budget.bytes -= key.utf8.count
                try validate(item, depth: depth + 1, budget: &budget)
            }
        case let array as [Any]:
            guard array.count <= 50 else { throw SDKError.invalidEvent }
            for item in array { try validate(item, depth: depth + 1, budget: &budget) }
        case let text as String:
            budget.bytes -= text.utf8.count
            guard budget.bytes >= 0, text.unicodeScalars.count <= 2048 else { throw SDKError.invalidEvent }
        case let number as NSNumber:
            guard number.doubleValue.isFinite else { throw SDKError.invalidEvent }
        default: throw SDKError.invalidEvent
        }
    }
    static func token(_ url: URL, scheme: String) -> String? {
        guard url.absoluteString.count <= 2048, let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
              parts.scheme == scheme, parts.host == "m", parts.user == nil, parts.password == nil,
              parts.fragment == nil else { return nil }
        let values = parts.queryItems?.filter { $0.name == "t" }.compactMap(\.value) ?? []
        guard values.count == 1, values[0].range(of: "^[A-Za-z0-9_-]{20,512}$", options: .regularExpression) != nil else { return nil }
        return values[0]
    }
}

enum TraceLevel {
    static let names: Set<String> = ["auto", "off", "error", "warn", "info", "debug"]
    static let serverNames: Set<String> = ["off", "error", "warn", "info", "debug"]
    static func rank(_ level: String) -> Int { ["debug": 10, "info": 20, "warn": 30, "error": 40][level] ?? 100 }
    static func enabled(_ configured: String, _ level: String) -> Bool { rank(configured) < 100 && rank(level) >= rank(configured) }
    static func stricter(_ left: String, _ right: String) -> String { rank(left) >= rank(right) ? left : right }
    static func store(_ configuration: WinixConfiguration) -> String {
        guard configuration.remoteDiagnostics else { return "off" }
        if configuration.diagnosticsLevel == "auto" { return configuration.environment == "development" ? "debug" : "off" }
        return configuration.diagnosticsLevel
    }
    static func local(_ configuration: WinixConfiguration) -> String {
        ["off", "auto"].contains(configuration.diagnosticsLevel) ? "info" : configuration.diagnosticsLevel
    }
}

enum TraceSanitizer {
    private static func matches(_ value: String, _ pattern: String) -> Bool { value.range(of: pattern, options: .regularExpression) != nil }
    static func step(_ value: String) -> String { matches(value, "^[a-z][a-z0-9_.]{0,63}$") ? value : "sdk.invalid_step" }
    static func outcome(_ value: String) -> String {
        let lowered = String(value.lowercased().map { ($0.isASCII && ($0.isLetter || $0.isNumber)) ? $0 : "_" }.prefix(48))
        return matches(lowered, "^[a-z][a-z0-9_]{0,47}$") ? lowered : "unknown"
    }
    static func code(_ value: String?) -> String? {
        guard let value else { return nil }
        let trimmed = String(value.prefix(64))
        return matches(trimmed, "^[A-Za-z0-9_.:-]{1,64}$") ? trimmed : nil
    }
    static func attrs(_ values: [String: Any?]) -> [String: Any] {
        var result = [String: Any]()
        for (key, value) in values.sorted(by: { $0.key < $1.key }).prefix(16) where matches(key, "^[a-z][a-z0-9_]{0,31}$") {
            switch value {
            case .none: result[key] = NSNull()
            case let flag as Bool: result[key] = flag
            case let number as Int: result[key] = number
            case let number as Int64: result[key] = number
            case let number as Double: if number.isFinite { result[key] = number }
            case let some?:
                let text = String(String(describing: some).prefix(128))
                result[key] = text.replacingOccurrences(of: "[A-Za-z0-9_-]{32,}", with: "[redacted]", options: .regularExpression)
            }
        }
        return result
    }
    static func failure(_ error: Error) -> String { String(String(describing: type(of: error)).prefix(64)) }
}
