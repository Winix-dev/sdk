#if canImport(CSQLite)
import CSQLite
#else
import SQLite3
#endif
import Foundation

struct Message {
    let id: String
    let kind: String
    let data: Data
    let attempts: Int
    var createdAt: Int64 = 0

    func wire() throws -> [String: Any] {
        let body = try Wire.decode(data)
        guard let content = body["data"] as? [String: Any] else { throw SDKError.invalidJSON }
        let created = (body["created_at"] as? NSNumber).map { $0.int64Value } ?? createdAt
        return Wire.message(kind, id: id, createdAt: created, data: content)
    }
}

struct Selection {
    var messages: [Message] = []
    var full = false
}

final class Ledger {
    static let maximumDelayMillis: Int64 = 86_400_000
    static let maximumRetention: TimeInterval = 315_360_000
    static let kinds: Set<String> = ["install", "signal", "link", "event"]
    static let legacyKinds: Set<String> = ["open", "signals", "link", "events"]
    static let format = "batch1"
    private static let clockTolerance: Int64 = 60_000
    static let indexes = [
        "CREATE INDEX IF NOT EXISTS outbox_created ON outbox(created_at)",
        "CREATE INDEX IF NOT EXISTS outbox_next ON outbox(next_at)",
        "CREATE INDEX IF NOT EXISTS outbox_kind ON outbox(kind,sequence)",
        "CREATE INDEX IF NOT EXISTS outbox_bytes ON outbox(bytes)",
        "CREATE INDEX IF NOT EXISTS outbox_urgent ON outbox(sequence) WHERE kind<>'event'",
    ]
    static let heal = "UPDATE outbox SET next_at=? WHERE next_at>? AND next_at-MIN(MAX(delay,0),86400000)>CAST(? AS INTEGER)"
    static let urgentHead = "SELECT sequence,id,kind,body,attempts,next_at,created_at FROM outbox WHERE kind<>'event' AND next_at<=? ORDER BY sequence LIMIT ?"
    static let eventHead = "SELECT sequence,id,kind,body,attempts,next_at,created_at FROM outbox WHERE kind='event' AND next_at<=? ORDER BY sequence LIMIT ?"
    static let urgentDue = "SELECT 1 FROM outbox WHERE kind<>'event' AND next_at<=? ORDER BY sequence LIMIT 1"
    static let nextDue = "SELECT MIN(next_at) FROM outbox WHERE next_at>?"
    static let oldestEvent = "SELECT created_at FROM outbox WHERE kind='event' AND next_at<=? ORDER BY sequence LIMIT 1"
    static let strays = "SELECT sequence FROM outbox WHERE kind IS NULL OR kind NOT IN ('install','signal','link','event') LIMIT 500"
    static let legacy = "SELECT sequence,id,kind,body,created_at FROM outbox WHERE kind IN ('open','signals','link','events') ORDER BY sequence"
    static let eventCount = "SELECT COUNT(*),0 FROM outbox WHERE kind='event'"
    static let expiry = "DELETE FROM outbox WHERE created_at<?"
    static let totals = "SELECT COUNT(*),COALESCE(SUM(MIN(MAX(bytes,0),262144)),0) FROM outbox"

    private var database: OpaquePointer?
    private let configuration: WinixConfiguration
    private let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    private(set) var recovered = false
    private var opening = false
    private var swept = false

    static func file(_ directory: URL, _ configuration: WinixConfiguration) -> URL {
        directory.appendingPathComponent("winix-\(configuration.appID)-\(configuration.environment).sqlite")
    }

    static func consentFile(_ directory: URL, _ configuration: WinixConfiguration) -> URL {
        directory.appendingPathComponent("winix-\(configuration.appID)-\(configuration.environment).consent")
    }

    static func destroy(directory: URL, configuration: WinixConfiguration) {
        let path = file(directory, configuration).path
        for suffix in ["", "-wal", "-shm", "-journal"] { try? FileManager.default.removeItem(atPath: path + suffix) }
    }

    static func excludeFromBackup(_ url: URL) {
        var location = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? location.setResourceValues(values)
    }

    init(directory: URL, configuration: WinixConfiguration, ownsDirectory: Bool = false) throws {
        self.configuration = configuration
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        if ownsDirectory { Ledger.excludeFromBackup(directory) }
        let file = Ledger.file(directory, configuration)
        do { try open(file) } catch SDKError.storageCorrupt {
            close()
            Ledger.destroy(directory: directory, configuration: configuration)
            try open(file)
            recovered = true
        }
        if !ownsDirectory {
            for suffix in ["", "-wal", "-shm"] where FileManager.default.fileExists(atPath: file.path + suffix) {
                Ledger.excludeFromBackup(URL(fileURLWithPath: file.path + suffix))
            }
        }
    }

    private func open(_ file: URL) throws {
        opening = true
        defer { opening = false }
        let opened = sqlite3_open_v2(file.path, &database, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil)
        guard opened == SQLITE_OK else {
            close()
            throw failure(opened)
        }
        sqlite3_busy_timeout(database, 5000)
        try execute("PRAGMA journal_mode=WAL")
        try execute("PRAGMA synchronous=FULL")
        try execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY,value TEXT NOT NULL)")
        try execute("CREATE TABLE IF NOT EXISTS outbox (sequence INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE NOT NULL,kind TEXT NOT NULL,body TEXT NOT NULL,bytes INTEGER NOT NULL,created_at INTEGER NOT NULL,attempts INTEGER NOT NULL DEFAULT 0,next_at INTEGER NOT NULL DEFAULT 0,delay INTEGER NOT NULL DEFAULT 0)")
        try execute("CREATE TABLE IF NOT EXISTS trace (sequence INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE NOT NULL,body TEXT NOT NULL,bytes INTEGER NOT NULL)")
        for shape in ["SELECT key,value FROM meta LIMIT 0", "SELECT sequence,id,kind,body,bytes,created_at,attempts,next_at FROM outbox LIMIT 0", "SELECT sequence,id,body,bytes FROM trace LIMIT 0"] {
            guard try compiles(shape) else { throw SDKError.storageCorrupt }
        }
        var verdict: String?
        try rows("PRAGMA quick_check(1)") { verdict = text($0, 0); return false }
        guard verdict == "ok" else { throw SDKError.storageCorrupt }
        if sqlite3_db_readonly(database, "main") == 1 && access(file.path, W_OK) == 0 { throw SDKError.storageCorrupt }
        if try !compiles("SELECT delay FROM outbox LIMIT 0") { try execute("ALTER TABLE outbox ADD COLUMN delay INTEGER NOT NULL DEFAULT 0") }
        for index in Ledger.indexes { try execute(index) }
        if try value("message_format") != Ledger.format { try convertLegacy() }
    }

    static func convert(kind: String, body: [String: Any], createdAt: Int64) -> [(id: String, kind: String, body: [String: Any])]? {
        func number(_ value: Any?) -> Int64? {
            guard let value = value as? NSNumber, CFGetTypeID(value) != CFBooleanGetTypeID() else { return nil }
            return value.int64Value
        }
        func signals(_ value: Any?) -> [(id: String, kind: String, body: [String: Any])]? {
            guard let items = value as? [Any] else { return value == nil ? [] : nil }
            var result = [(id: String, kind: String, body: [String: Any])]()
            for item in items {
                guard let signal = item as? [String: Any], let id = signal["signal_id"] as? String, !id.isEmpty, let name = signal["kind"] as? String,
                      let at = number(signal["captured_at"]), let data = signal["data"] as? [String: Any] else { return nil }
                result.append((id, "signal", Wire.signal(name, data, id: id, at: at)))
            }
            return result
        }
        switch kind {
        case "open":
            guard let id = body["request_id"] as? String, !id.isEmpty, let first = number(body["first_opened_at"]), let extra = signals(body["signals"]) else { return nil }
            return [(id, "install", Wire.message("install", id: id, createdAt: first, data: ["first_opened_at": first]))] + extra
        case "signals":
            guard let converted = signals(body["signals"]), !converted.isEmpty else { return nil }
            return converted
        case "link":
            if body["type"] != nil { return [] }
            guard let id = body["request_id"] as? String, !id.isEmpty, let token = body["token"] as? String else { return nil }
            return [(id, "link", Wire.message("link", id: id, createdAt: createdAt, data: ["token": token, "source": body["source"] as? String ?? "link"]))]
        case "events":
            guard let id = body["event_id"] as? String, !id.isEmpty, let name = body["name"] as? String, let sequence = number(body["sequence"]),
                  let at = number(body["occurred_at"]) else { return nil }
            let properties = body["properties"] as? [String: Any] ?? [:]
            return [(id, "event", Wire.message("event", id: id, createdAt: at, data: ["name": name, "sequence": sequence, "properties": properties]))]
        default: return nil
        }
    }

    private func convertLegacy() throws {
        var legacyRows = [(sequence: Int64, kind: String, body: String, createdAt: Int64)]()
        try rows(Ledger.legacy) { query in
            if let kind = text(query, 2), let body = text(query, 3) { legacyRows.append((sqlite3_column_int64(query, 0), kind, body, sqlite3_column_int64(query, 4))) }
            return true
        }
        try transaction {
            for row in legacyRows {
                guard let body = try? Wire.decode(Data(row.body.utf8)), let messages = Ledger.convert(kind: row.kind, body: body, createdAt: row.createdAt) else { continue }
                if messages.isEmpty && row.kind == "link" { continue }
                var replaced = false
                for message in messages {
                    let data = try Wire.encode(message.body)
                    let encoded = String(decoding: data, as: UTF8.self)
                    var taken = false
                    try self.rows("SELECT 1 FROM outbox WHERE id=? AND sequence<>?", [message.id, String(row.sequence)]) { _ in taken = true; return false }
                    if taken { continue }
                    if !replaced {
                        try execute("UPDATE outbox SET id=?,kind=?,body=?,bytes=? WHERE sequence=?", [message.id, message.kind, encoded, String(data.count), String(row.sequence)])
                        replaced = true
                    } else {
                        try execute("INSERT OR IGNORE INTO outbox(id,kind,body,bytes,created_at) VALUES (?,?,?,?,?)", [message.id, message.kind, encoded, String(data.count), String(row.createdAt)])
                    }
                }
                if !replaced { try execute("DELETE FROM outbox WHERE sequence=?", [String(row.sequence)]) }
            }
            try set("message_format", Ledger.format)
        }
    }

    private func compiles(_ sql: String) throws -> Bool {
        var probe: OpaquePointer?
        let code = sqlite3_prepare_v2(database, sql, -1, &probe, nil)
        sqlite3_finalize(probe)
        if code == SQLITE_OK { return true }
        if code == SQLITE_ERROR { return false }
        throw failure(code)
    }

    private func close() {
        if database != nil { sqlite3_close(database); database = nil }
    }

    deinit { close() }

    private func failure(_ code: Int32) -> SDKError {
        let primary = code & 0xff
        if opening && primary == SQLITE_ERROR { return .storageCorrupt }
        return primary == SQLITE_CORRUPT || primary == SQLITE_NOTADB ? .storageCorrupt : .storageUnavailable
    }

    private func statement(_ sql: String, _ arguments: [String] = []) throws -> OpaquePointer {
        guard database != nil else { throw SDKError.storageUnavailable }
        var query: OpaquePointer?
        let prepared = sqlite3_prepare_v2(database, sql, -1, &query, nil)
        guard prepared == SQLITE_OK, let query else {
            sqlite3_finalize(query)
            throw failure(prepared)
        }
        for (index, value) in arguments.enumerated() {
            let bound = sqlite3_bind_text(query, Int32(index + 1), value, -1, transient)
            guard bound == SQLITE_OK else {
                sqlite3_finalize(query)
                throw failure(bound)
            }
        }
        return query
    }

    private func rows(_ sql: String, _ arguments: [String] = [], _ visit: (OpaquePointer) throws -> Bool) throws {
        let query = try statement(sql, arguments)
        defer { sqlite3_finalize(query) }
        while true {
            let code = sqlite3_step(query)
            if code == SQLITE_DONE { return }
            guard code == SQLITE_ROW else { throw failure(code) }
            if try !visit(query) { return }
        }
    }

    private func text(_ query: OpaquePointer, _ index: Int32) -> String? {
        guard sqlite3_column_type(query, index) != SQLITE_NULL, let pointer = sqlite3_column_text(query, index) else { return nil }
        return String(cString: pointer)
    }

    private func changes() -> Int { Int(sqlite3_changes(database)) }

    func execute(_ sql: String, _ arguments: [String] = []) throws {
        let query = try statement(sql, arguments)
        defer { sqlite3_finalize(query) }
        let code = sqlite3_step(query)
        guard code == SQLITE_DONE || code == SQLITE_ROW else { throw failure(code) }
    }

    func value(_ key: String) throws -> String? {
        var result: String?
        try rows("SELECT value FROM meta WHERE key=?", [key]) { result = text($0, 0); return false }
        return result
    }

    func set(_ key: String, _ value: String) throws { try execute("INSERT OR REPLACE INTO meta VALUES (?,?)", [key, value]) }

    func claim(_ key: String, _ candidate: String) throws -> String {
        try execute("INSERT OR IGNORE INTO meta VALUES (?,?)", [key, candidate])
        guard let stored = try value(key), !stored.isEmpty else {
            try set(key, candidate)
            return candidate
        }
        return stored
    }

    func increment(_ key: String, by: Int = 1) throws {
        let current = max(0, Int(try value(key) ?? "0") ?? 0)
        let (sum, overflow) = current.addingReportingOverflow(max(0, by))
        try set(key, String(overflow ? Int.max : sum))
    }

    func transaction<T>(_ action: () throws -> T) throws -> T {
        try execute("BEGIN IMMEDIATE")
        do {
            let result = try action()
            try execute("COMMIT")
            return result
        } catch {
            try? execute("ROLLBACK")
            throw error
        }
    }

    func nextSequence() throws -> Int {
        let current = max(0, Int(try value("sequence") ?? "0") ?? 0)
        let sequence = current == Int.max ? current : current + 1
        try set("sequence", String(sequence))
        return sequence
    }

    private func count(_ sql: String) throws -> (count: Int, bytes: Int) {
        var result = (count: 0, bytes: 0)
        var found = false
        try rows(sql) { query in
            result = (Int(sqlite3_column_int64(query, 0)), Int(sqlite3_column_int64(query, 1)))
            found = true
            return false
        }
        guard found else { throw SDKError.storageUnavailable }
        return result
    }

    func traceInsert(id: String, body: [String: Any], maxRecords: Int = 500, maxBytes: Int = 131072) throws -> Int {
        let data = try Wire.encode(body)
        guard data.count <= 4096 else { return 1 }
        return try transaction {
            try execute("INSERT OR IGNORE INTO trace(id,body,bytes) VALUES (?,?,?)", [id, String(decoding: data, as: UTF8.self), String(data.count)])
            var dropped = 0
            for _ in 0..<(maxRecords + 2) {
                let stats = try traceStats()
                if stats.count <= maxRecords && stats.bytes <= maxBytes && stats.bytes >= 0 { break }
                try execute("DELETE FROM trace WHERE sequence IN (SELECT sequence FROM trace ORDER BY sequence LIMIT ?)", [String(max(1, stats.count - maxRecords))])
                let removed = changes()
                if removed == 0 { break }
                dropped += removed
            }
            return dropped
        }
    }

    func traceBatch(limit: Int) throws -> [(id: String, body: [String: Any])] {
        var result = [(id: String, body: [String: Any])]()
        var poisoned = [Int64]()
        try rows("SELECT id,body,sequence FROM trace ORDER BY sequence LIMIT ?", [String(min(max(limit, 1), 100))]) { query in
            let sequence = sqlite3_column_int64(query, 2)
            guard let id = text(query, 0), let raw = text(query, 1), var body = try? Wire.decode(Data(raw.utf8)) else {
                poisoned.append(sequence)
                return true
            }
            body["seq"] = sequence
            result.append((id, body))
            return true
        }
        if !poisoned.isEmpty {
            try transaction { for sequence in poisoned { try execute("DELETE FROM trace WHERE sequence=?", [String(sequence)]) } }
            onCorrupt?(poisoned.count)
        }
        return result
    }

    func traceAcknowledge(_ ids: [String]) throws {
        try transaction { for id in ids { try execute("DELETE FROM trace WHERE id=?", [id]) } }
    }

    func traceStats() throws -> (count: Int, bytes: Int) { try count("SELECT COUNT(*),COALESCE(SUM(MIN(MAX(bytes,0),4096)),0) FROM trace") }

    func traceClear() throws { try execute("DELETE FROM trace") }

    func enqueue(id: String, kind: String, body: [String: Any]) throws -> Bool {
        try expire()
        let data = try Wire.encode(body)
        let stats = try self.stats()
        let limit = configuration.maxEvents + (kind == "event" ? 0 : 200)
        let queued = kind == "event" ? try count(Ledger.eventCount).count : stats.count
        let byteLimit = configuration.maxQueueBytes - (kind == "event" ? min(65536, configuration.maxQueueBytes / 8) : 0)
        guard queued < limit, data.count <= 240000, max(0, stats.bytes) <= byteLimit - data.count else {
            try increment("rejected")
            return false
        }
        try execute("INSERT INTO outbox(id,kind,body,bytes,created_at) VALUES (?,?,?,?,?)", [id, kind, String(decoding: data, as: UTF8.self), String(data.count), String(Wire.now())])
        return true
    }

    private func message(_ query: OpaquePointer) -> Message? {
        guard let id = text(query, 1), let kind = text(query, 2), let body = text(query, 3), Ledger.kinds.contains(kind),
              body.utf8.count <= 240000, let decoded = try? Wire.decode(Data(body.utf8)), decoded["data"] is [String: Any] else { return nil }
        return Message(id: id, kind: kind, data: Data(body.utf8), attempts: Int(max(0, min(sqlite3_column_int64(query, 4), 1_000_000))), createdAt: sqlite3_column_int64(query, 6))
    }

    func batch(limit: Int = 500, budget: Int = 524288) throws -> Selection {
        try expire()
        let now = Wire.now()
        try execute(Ledger.heal, [String(now), String(now + Ledger.clockTolerance), String(now + Ledger.clockTolerance)])
        let capacity = min(max(limit, 1), 500)
        var selection = Selection()
        var poisoned = Set<Int64>()
        if !swept {
            try rows(Ledger.strays) { poisoned.insert(sqlite3_column_int64($0, 0)); return true }
            swept = poisoned.count < 500
        }
        var bytes = 0
        for sql in [Ledger.urgentHead, Ledger.eventHead] where !selection.full {
            try rows(sql, [String(now), String(capacity - selection.messages.count)]) { query in
                guard let item = message(query) else {
                    poisoned.insert(sqlite3_column_int64(query, 0))
                    return true
                }
                if !selection.messages.isEmpty && bytes + item.data.count > budget {
                    selection.full = true
                    return false
                }
                bytes += item.data.count
                selection.messages.append(item)
                if selection.messages.count >= capacity { selection.full = true }
                return !selection.full
            }
        }
        if !poisoned.isEmpty {
            try transaction {
                for sequence in poisoned { try execute("DELETE FROM outbox WHERE sequence=?", [String(sequence)]) }
                try increment("rejected", by: poisoned.count)
            }
            onCorrupt?(poisoned.count)
        }
        return selection
    }

    func acknowledge(_ ids: Set<String>) throws {
        try transaction { for id in ids { try execute("DELETE FROM outbox WHERE id=?", [id]) } }
    }

    func retry(_ messages: [Message], delay: TimeInterval) throws {
        let bounded = Int64(min(max(delay.isFinite ? delay : 0, 0), 86400) * 1000)
        try transaction {
            for item in messages { try execute("UPDATE outbox SET attempts=min(attempts,1000000)+1,next_at=?,delay=? WHERE id=?", [String(Wire.now() + bounded), String(bounded), item.id]) }
        }
    }

    func expedite(_ ids: Set<String>) throws {
        let now = String(Wire.now())
        try transaction {
            for id in ids { try execute("UPDATE outbox SET next_at=CAST(? AS INTEGER),delay=0 WHERE id=? AND next_at>CAST(? AS INTEGER)", [now, id, now]) }
        }
    }

    func nextDelay() throws -> TimeInterval? {
        let now = Wire.now()
        var next: Int64?
        try rows(Ledger.nextDue, [String(now)]) { query in
            if sqlite3_column_type(query, 0) != SQLITE_NULL { next = sqlite3_column_int64(query, 0) }
            return false
        }
        guard let next else { return nil }
        let (difference, overflow) = next.subtractingReportingOverflow(now)
        return Double(overflow ? 0 : min(max(difference, 0), Ledger.maximumDelayMillis)) / 1000
    }

    func oldestDueEvent() throws -> Int64? {
        var oldest: Int64?
        try rows(Ledger.oldestEvent, [String(Wire.now())]) { oldest = sqlite3_column_int64($0, 0); return false }
        return oldest
    }

    func urgentPending() throws -> Bool {
        var found = false
        try rows(Ledger.urgentDue, [String(Wire.now())]) { _ in found = true; return false }
        return found
    }

    func hasPending(_ kind: String) throws -> Bool {
        try expire()
        var found = false
        try rows("SELECT 1 FROM outbox WHERE kind=? LIMIT 1", [kind]) { _ in found = true; return false }
        return found
    }

    func stats() throws -> (count: Int, bytes: Int) { try count(Ledger.totals) }

    var onExpired: ((Int) -> Void)?
    var onCorrupt: ((Int) -> Void)?

    private func expire() throws {
        let retention = min(max(configuration.retention.isFinite ? configuration.retention : Ledger.maximumRetention, 0), Ledger.maximumRetention)
        try execute(Ledger.expiry, [String(Wire.now() - Int64(retention * 1000))])
        let removed = changes()
        if removed > 0 {
            try increment("expired", by: removed)
            onExpired?(removed)
        }
    }

    func purgeAdvertising() throws -> Int {
        try execute("DELETE FROM outbox WHERE kind='signal' AND instr(body,'\"kind\":\"advertising_id\"')>0")
        return changes()
    }

    func purgeQueues() throws {
        try transaction {
            try execute("DELETE FROM outbox")
            try execute("DELETE FROM trace")
            try execute("DELETE FROM meta WHERE key='open_queued'")
        }
    }

    func disable() throws {
        try transaction {
            try execute("INSERT OR REPLACE INTO meta VALUES ('enabled','false')")
            try execute("DELETE FROM outbox")
            try execute("DELETE FROM trace")
            try execute("DELETE FROM meta WHERE key='open_queued'")
        }
    }

    func reset(installation: String) throws {
        try transaction {
            try execute("DELETE FROM outbox")
            try execute("DELETE FROM meta")
            try execute("DELETE FROM trace")
            try execute("DELETE FROM sqlite_sequence WHERE name IN ('outbox','trace')")
            try execute("INSERT OR REPLACE INTO meta VALUES ('enabled','false')")
            try execute("INSERT OR REPLACE INTO meta VALUES ('installation',?)", [installation])
            try execute("INSERT OR REPLACE INTO meta VALUES ('history_deletion','pending')")
        }
    }

    func clear() throws {
        try transaction {
            try execute("DELETE FROM outbox")
            try execute("DELETE FROM meta")
            try execute("DELETE FROM trace")
        }
    }
}
