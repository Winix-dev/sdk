import Foundation
import Network
import os
#if canImport(UIKit)
import UIKit
#endif

struct Consent: Equatable {
    static let fileName = "winix-pending.consent"
    var deletion = false
    var withdrawal = false
    var requested: Bool?

    var isEmpty: Bool { !deletion && !withdrawal && requested == nil }

    func then(_ call: Consent) -> Consent {
        Consent(deletion: deletion || call.deletion, withdrawal: withdrawal || call.withdrawal || call.deletion, requested: call.requested ?? requested)
    }

    var encoded: String { (deletion ? "delete" : withdrawal ? "disable" : "none") + ";" + (requested.map { $0 ? "1" : "0" } ?? "") }

    init(deletion: Bool = false, withdrawal: Bool = false, requested: Bool? = nil) {
        self.deletion = deletion
        self.withdrawal = withdrawal
        self.requested = requested
    }

    init?(encoded: String) {
        let parts = encoded.trimmingCharacters(in: .whitespacesAndNewlines).components(separatedBy: ";")
        guard parts.count == 2 else { return nil }
        switch parts[1] {
        case "1": requested = true
        case "0": requested = false
        case "": requested = nil
        default: return nil
        }
        switch parts[0] {
        case "delete": deletion = true; withdrawal = true
        case "disable": withdrawal = true
        case "none": break
        default: return nil
        }
    }

    static let queue = DispatchQueue(label: "app.winix.sdk.consent", qos: .utility)

    static func file(_ directory: URL) -> URL { directory.appendingPathComponent(fileName) }

    static func read(_ directory: URL) -> Consent? {
        queue.sync { (try? String(contentsOf: file(directory), encoding: .utf8)).flatMap { Consent(encoded: $0) } }
    }

    static func remember(_ call: Consent, in directory: URL) {
        queue.async {
            let current = (try? String(contentsOf: file(directory), encoding: .utf8)).flatMap { Consent(encoded: $0) } ?? Consent()
            try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try? Data(current.then(call).encoded.utf8).write(to: file(directory), options: .atomic)
        }
    }

    static func clear(_ directory: URL) {
        queue.async { try? FileManager.default.removeItem(at: file(directory)) }
    }
}

public enum Winix {
    private static let lock = NSLock()
    private static var client: WinixClient?
    private static var pending = Consent()

    static var defaultDirectory: URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?.appendingPathComponent("WinixSDK", isDirectory: true)
    }

    @discardableResult public static func initialize(_ configuration: WinixConfiguration) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let effective = configuration.forBuild(developmentBuild: WinixConfiguration.developmentBuild)
        if let client {
            if client.configuration != effective {
                client.record("warn", "sdk.init", "rejected", code: "different_options")
                if client.configuration.collectionEnabled && !effective.collectionEnabled { client.setCollectionEnabled(false) }
            }
            return client.configuration == effective
        }
        do {
            try configuration.validate()
            let created = try WinixClient(configuration: effective, storageDirectory: nil, transport: HTTPTransport(configuration: effective), pending: pending)
            client = created
            pending = Consent()
            if effective.developmentEndpoint != configuration.developmentEndpoint || effective.developmentTrackingEndpoint != configuration.developmentTrackingEndpoint {
                created.record("warn", "sdk.init", "development_endpoint_ignored", code: "release_build")
            }
            if effective.environment != configuration.environment { created.record("warn", "sdk.init", "development_environment_ignored", code: "release_build") }
            return true
        }
        catch SDKError.unsupportedProcess {
            if configuration.localLogs { Logger(subsystem: "app.winix.sdk", category: "trace").error("sdk.init unsupported_process") }
            return false
        }
        catch {
            if configuration.localLogs { Logger(subsystem: "app.winix.sdk", category: "trace").error("sdk.init invalid_configuration") }
            return false
        }
    }

    @discardableResult public static func handleLink(_ url: URL) -> Bool { current()?.handleLink(url) ?? false }
    @discardableResult public static func submitAppTransaction(_ signedJWS: String) -> Bool { current()?.submitAppTransaction(signedJWS) ?? false }
    public static func track(_ name: String, properties: [String: Any] = [:], completion: ((WinixTrackResult) -> Void)? = nil) {
        guard let client = current() else { deliver(completion, WinixTrackResult(accepted: false, eventID: nil, reason: "not_initialized")); return }
        client.track(name, properties: properties, completion: completion)
    }
    public static func flush() { current()?.flush() }
    public static func setCollectionEnabled(_ enabled: Bool) {
        if let client = remember(Consent(withdrawal: !enabled, requested: enabled)) { client.setCollectionEnabled(enabled) }
    }
    public static func deleteLocalData() {
        if let client = remember(Consent(deletion: true, withdrawal: true, requested: false)) { client.deleteLocalData() }
    }
    private static func remember(_ call: Consent) -> WinixClient? {
        lock.lock()
        defer { lock.unlock() }
        if let client { return client }
        pending = pending.then(call)
        if let directory = defaultDirectory { Consent.remember(call, in: directory) }
        return nil
    }
    public static func diagnostics(_ completion: @escaping (WinixDiagnostics) -> Void) {
        if let client = current() { client.diagnostics(completion) }
        else { deliver(completion, WinixDiagnostics(enabled: false, installationID: nil, queued: 0, queueBytes: 0, rejected: 0, expired: 0, lastHTTPStatus: nil, lastError: "not_initialized", attributionStatus: nil, attributionMethod: nil, sources: [:])) }
    }
    static func deliver<Value>(_ completion: ((Value) -> Void)?, _ value: Value) {
        guard let completion else { return }
        DispatchQueue.global(qos: .utility).async { completion(value) }
    }

    @discardableResult static func replaceClient(_ value: WinixClient?) -> WinixClient? {
        lock.lock()
        defer { lock.unlock() }
        let previous = client
        client = value
        return previous
    }

    private static func current() -> WinixClient? {
        lock.lock()
        defer { lock.unlock() }
        return client
    }
}

public final class WinixClient {
    public let configuration: WinixConfiguration
    let core = DispatchQueue(label: "app.winix.sdk.queue", qos: .utility)
    private let transport: Transport
    private let trackingTransport: Transport?
    private let advertisingAuthorization: (WinixConfiguration) -> Bool
    private var trackingPending: [String: Any]?
    private var trackingNextAt: UInt64 = 0
    private var trackingAttempts = 0
    private var trackingNetworkFailure = false
    private var inFlightTracking = false
    private var trackingGzip = true
    private var gzip = true
    private var flushInterval: TimeInterval = 15
    private var serverLevel: String?
    private var flushRequested = false
    private let storeLevel: String
    private let directory: URL
    private let bundleIdentifier: String
    private let logger = Logger(subsystem: "app.winix.sdk", category: "trace")
    private var ledger: Ledger?
    private var installation = ""
    private var enabled: Bool
    private let stateLock = NSLock()
    private var collectionAllowed: Bool
    private var consentEpoch = 0
    private var requested: Bool?
    private var withdrawals = 0
    private var deletions = 0
    private var purged = 0
    private var deleted = 0
    private var pendingAbsorbed = false
    private var pendingCleared = false
    private var activeSources: DeviceSources?
    private var started = false
    private var storageFailures = 0
    private var storageRetryAt: UInt64 = 0
    private var storageResetAt: UInt64 = 0
    private var inFlight = false
    private var inFlightDeferred = false
    private var preempted = false
    private var retryDeadline: UInt64 = 0
    private var generation = 0
    private var batchLimit = 500
    private var retry: DispatchWorkItem?
    private var traceFlush: DispatchWorkItem?
    private var sourceStates = [String: String]()
    private var pendingLinks = [String]()
    private var sourcesStartedAt = Date()
    private var lastError: String?
    private var lastStatus: Int?
    private var observers = [NSObjectProtocol]()
    private var traceNextAt: UInt64 = 0
    private var laneNextAt: UInt64 = 0
    private var laneNetwork = false
    private var traceAttempts = 0
    private var traceDropped = 0
    private(set) var armedRetryTimers = 0
    private let ownsDirectory: Bool
    private var flight = 0
    private var flightAt: UInt64 = 0
    private var watchdog: DispatchWorkItem?
    private var liveness: DispatchWorkItem?
    private var livenessDeadline: UInt64 = 0
    private var networkRetry = Set<String>()
    private var networkFailedAt: UInt64 = 0
    private var traceNetworkFailure = false
    private let pathMonitor = NWPathMonitor()
    private var pathSatisfied: Bool?
    private let workLock = NSLock()
    private var pendingTracks = 0
    private var pendingTrackBytes = 0
    private var pendingCalls = 0
    private var pendingRecords = 0
    private var flushQueued = false
    private var consentQueued = false
    private static let flightGrace: UInt64 = 5_000_000_000
    private static let maximumRearms = 10
    private static let maximumPendingCalls = 256
    private static let maximumPendingRecords = 2048
    private static let foregroundSpacing: UInt64 = 5_000_000_000

    var pendingWork: Int {
        workLock.lock()
        defer { workLock.unlock() }
        return pendingTracks + pendingCalls + pendingRecords + (flushQueued ? 1 : 0) + (consentQueued ? 1 : 0)
    }

    public convenience init(configuration: WinixConfiguration, storageDirectory: URL? = nil) throws {
        try self.init(configuration: configuration, storageDirectory: storageDirectory, transport: HTTPTransport(configuration: configuration))
    }

    init(configuration: WinixConfiguration, storageDirectory: URL? = nil, transport: Transport, trackingTransport: Transport? = nil, advertisingAuthorization: ((WinixConfiguration) -> Bool)? = nil, bundleIdentifier: String? = Bundle.main.bundleIdentifier, bundleURL: URL = Bundle.main.bundleURL, pending: Consent = Consent()) throws {
        try configuration.validate()
        guard bundleURL.pathExtension.lowercased() != "appex" else { throw SDKError.unsupportedProcess }
        guard let bundleIdentifier, !bundleIdentifier.isEmpty else { throw SDKError.invalidConfiguration }
        guard let location = storageDirectory ?? Winix.defaultDirectory else {
            throw SDKError.storageUnavailable
        }
        self.configuration = configuration
        self.transport = transport
        self.trackingTransport = configuration.trackingEndpoint.map { url in
            if let trackingTransport { return trackingTransport }
            return HTTPTransport(configuration: configuration, endpoint: url)
        }
        self.advertisingAuthorization = advertisingAuthorization ?? DeviceSources.advertisingAuthorized
        self.bundleIdentifier = bundleIdentifier
        self.enabled = configuration.collectionEnabled
        self.collectionAllowed = configuration.collectionEnabled
        self.storeLevel = TraceLevel.store(configuration)
        self.directory = location
        self.ownsDirectory = storageDirectory == nil
        absorb(pending)
        core.async { [weak self] in self?.ensureStorage() }
        #if canImport(UIKit)
        for name in [UIApplication.didBecomeActiveNotification, UIApplication.protectedDataDidBecomeAvailableNotification] {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: nil) { [weak self] _ in self?.wake("foreground") })
        }
        observers.append(NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) { [weak self] _ in self?.flush() })
        #endif
        pathMonitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let satisfied = path.status == .satisfied
            let previous = self.pathSatisfied
            self.pathSatisfied = satisfied
            if satisfied, previous == false { self.wake("network") }
        }
        pathMonitor.start(queue: core)
    }

    deinit {
        pathMonitor.cancel()
        watchdog?.cancel()
        liveness?.cancel()
        transport.cancel()
        trackingTransport?.cancel()
        activeSources?.cancel()
        retry?.cancel()
        traceFlush?.cancel()
        for observer in observers { NotificationCenter.default.removeObserver(observer) }
    }

    private func uptime() -> UInt64 { DispatchTime.now().uptimeNanoseconds }

    private func admit() -> Bool {
        workLock.lock()
        defer { workLock.unlock() }
        guard pendingCalls < WinixClient.maximumPendingCalls else { return false }
        pendingCalls += 1
        return true
    }

    private func call(_ action: @escaping (WinixClient) -> Void) -> Bool {
        guard admit() else { return false }
        core.async { [weak self] in
            guard let self else { return }
            self.workLock.lock()
            self.pendingCalls -= 1
            self.workLock.unlock()
            action(self)
        }
        return true
    }

    private func claimFlag(_ flag: ReferenceWritableKeyPath<WinixClient, Bool>) -> Bool {
        workLock.lock()
        defer { workLock.unlock() }
        guard !self[keyPath: flag] else { return false }
        self[keyPath: flag] = true
        return true
    }

    private func releaseFlag(_ flag: ReferenceWritableKeyPath<WinixClient, Bool>) {
        workLock.lock()
        self[keyPath: flag] = false
        workLock.unlock()
    }

    func wake(_ trigger: String) {
        _ = call { client in
            guard client.ensureStorage(), client.enabled, client.allowed(), let ledger = client.ledger else { return }
            if trigger == "foreground" {
                if client.sourceStates["advertising_id"] != "available" { client.sources()?.refreshAdvertisingID() }
                _ = try? client.clearHistory(ledger)
            }
            if trigger == "network" || client.uptime() - client.networkFailedAt >= WinixClient.foregroundSpacing {
                if !client.networkRetry.isEmpty {
                    try? ledger.expedite(client.networkRetry)
                    client.networkRetry.removeAll()
                }
                if client.traceNetworkFailure {
                    client.traceNextAt = 0
                    client.traceNetworkFailure = false
                }
                if client.trackingNetworkFailure {
                    client.trackingNextAt = 0
                    client.trackingNetworkFailure = false
                }
                if client.laneNetwork {
                    client.laneNextAt = 0
                    client.laneNetwork = false
                }
            }
            client.safely { try client.pump() }
        }
    }

    private func rearm(after delay: TimeInterval? = nil) {
        guard storageFailures <= WinixClient.maximumRearms else { return }
        let now = uptime()
        let wait = delay ?? (storageRetryAt > now ? Double(storageRetryAt - now) / 1_000_000_000 : 0.1)
        let bounded = min(max(0.1, wait.isFinite ? wait : 0.1), 3600)
        let deadline = now + UInt64(bounded * 1_000_000_000)
        if let liveness, !liveness.isCancelled, livenessDeadline <= deadline { return }
        liveness?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.liveness = nil
            if self.ensureStorage() { self.safely { try self.pump() } } else { self.rearm() }
        }
        liveness = work
        livenessDeadline = deadline
        core.asyncAfter(deadline: .now() + bounded, execute: work)
    }

    private func armWatchdog() {
        watchdog?.cancel()
        let work = DispatchWorkItem { [weak self] in self?.safely { try self?.pump() } }
        watchdog = work
        core.asyncAfter(deadline: .now() + configuration.networkTimeout + Double(WinixClient.flightGrace) / 1_000_000_000 + 0.1, execute: work)
    }

    private var sendLevel: String { serverLevel.map { TraceLevel.stricter(storeLevel, $0) } ?? storeLevel }

    func record(_ level: String, _ step: String, _ outcome: String, code: String? = nil, duration: TimeInterval? = nil, attrs: [String: Any?] = [:]) {
        let remote = TraceLevel.enabled(storeLevel, level)
        let local = configuration.localLogs && TraceLevel.enabled(TraceLevel.local(configuration), level)
        guard remote || local else { return }
        let at = Wire.now()
        workLock.lock()
        guard pendingRecords < WinixClient.maximumPendingRecords else {
            workLock.unlock()
            return
        }
        pendingRecords += 1
        workLock.unlock()
        core.async { [weak self] in
            guard let self else { return }
            self.workLock.lock()
            self.pendingRecords -= 1
            self.workLock.unlock()
            var body: [String: Any] = ["record_id": Wire.id(), "at": at, "level": level, "step": TraceSanitizer.step(step),
                                       "outcome": TraceSanitizer.outcome(outcome), "attrs": TraceSanitizer.attrs(attrs)]
            if let code = TraceSanitizer.code(code) { body["code"] = code }
            if let duration { body["duration_ms"] = Int64(min(max(duration.isFinite ? duration : 0, 0), 86400) * 1000) }
            if local {
                let line = "\(step) \(body["outcome"] ?? "") code=\(code ?? "-") \(body["attrs"] ?? [:])"
                switch level {
                case "error": self.logger.error("\(line, privacy: .public)")
                case "warn": self.logger.warning("\(line, privacy: .public)")
                case "info": self.logger.info("\(line, privacy: .public)")
                default: self.logger.debug("\(line, privacy: .public)")
                }
            }
            guard remote, self.serverLevel.map({ TraceLevel.enabled($0, level) }) ?? true, self.enabled, self.allowed(),
                  let ledger = self.ledger, let identifier = body["record_id"] as? String else { return }
            do {
                self.traceDropped += try ledger.traceInsert(id: identifier, body: body)
                self.scheduleDeferred()
            } catch {}
        }
    }

    private func scheduleDeferred() {
        guard traceFlush == nil else { return }
        let work = DispatchWorkItem { [weak self] in
            self?.traceFlush = nil
            self?.safely { try self?.pump() }
        }
        traceFlush = work
        core.asyncAfter(deadline: .now() + flushInterval + 0.05, execute: work)
    }

    private struct Intent {
        let requested: Bool?
        let withdrawals: Int
        let deletions: Int
    }

    private func intent() -> Intent {
        stateLock.lock()
        defer { stateLock.unlock() }
        return Intent(requested: requested, withdrawals: withdrawals, deletions: deletions)
    }

    private func grant(_ value: Bool) {
        stateLock.lock()
        let granted = value && requested != false && withdrawals == purged
        if collectionAllowed != granted { consentEpoch += 1 }
        collectionAllowed = granted
        stateLock.unlock()
    }

    private func absorb(_ call: Consent) {
        guard !call.isEmpty else { return }
        stateLock.lock()
        if call.deletion { deletions += 1 }
        if call.withdrawal || call.deletion {
            withdrawals += 1
            consentEpoch += 1
            collectionAllowed = false
        }
        if let value = call.requested { requested = value }
        stateLock.unlock()
    }

    private func settlePending() {
        guard pendingAbsorbed, !pendingCleared else { return }
        pendingCleared = true
        Consent.clear(directory)
    }

    private func withdraw(deleting: Bool) {
        stateLock.lock()
        requested = false
        withdrawals += 1
        if deleting { deletions += 1 }
        consentEpoch += 1
        collectionAllowed = false
        let current = activeSources
        stateLock.unlock()
        transport.cancel()
        trackingTransport?.cancel()
        current?.cancel()
    }

    private func consentPending(_ wanted: Intent) -> Bool {
        wanted.deletions > deleted || wanted.withdrawals > purged || (wanted.requested != nil && wanted.requested != enabled)
    }

    private func storedConsent() -> Bool? {
        guard let data = try? Data(contentsOf: Ledger.consentFile(directory, configuration)) else { return nil }
        switch String(decoding: data, as: UTF8.self) {
        case "1": return true
        case "0": return false
        default: return nil
        }
    }

    private func storeConsent(_ value: Bool) {
        let file = Ledger.consentFile(directory, configuration)
        guard storedConsent() != value else { return }
        try? Data((value ? "1" : "0").utf8).write(to: file, options: .atomic)
        if !ownsDirectory { Ledger.excludeFromBackup(file) }
    }

    private func permission() -> () -> Bool {
        stateLock.lock()
        let epoch = consentEpoch
        stateLock.unlock()
        return { [weak self] in
            guard let self else { return false }
            self.stateLock.lock()
            defer { self.stateLock.unlock() }
            return self.collectionAllowed && self.consentEpoch == epoch
        }
    }

    private func allowed() -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return collectionAllowed
    }

    private func sources() -> DeviceSources? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return activeSources
    }

    @discardableResult private func replaceSources(_ value: DeviceSources?) -> DeviceSources? {
        stateLock.lock()
        let previous = activeSources
        activeSources = value
        stateLock.unlock()
        return previous
    }

    private func safely(_ action: () throws -> Void) {
        do { try action() } catch {
            fail(error)
            backoff()
            rearm()
        }
    }

    private func settle(_ action: () throws -> Void) {
        do { try action() } catch {
            fail(error)
            backoff()
            let now = uptime()
            schedule(storageRetryAt > now ? Double(storageRetryAt - now) / 1_000_000_000 : 1)
        }
    }

    private func fail(_ error: Error, step: String = "sdk.local", attrs: [String: Any?] = [:]) {
        lastError = step == "sdk.track" ? "local_storage_failed" : "local_operation_failed"
        record("error", step, "failed", code: TraceSanitizer.failure(error), attrs: attrs)
        if case SDKError.storageCorrupt = error { resetStorage() }
    }

    private func backoff() {
        storageFailures += 1
        storageRetryAt = uptime() + UInt64(min(60, pow(2, Double(min(storageFailures, 6))))) * 1_000_000_000
    }

    private func stopCollection() {
        generation += 1
        replaceSources(nil)?.cancel()
        started = false
        retry?.cancel()
        retryDeadline = 0
        traceFlush?.cancel()
        traceFlush = nil
        flushRequested = false
        transport.cancel()
        trackingPending = nil
        trackingTransport?.cancel()
    }

    private func resetStorage() {
        stopCollection()
        ledger = nil
        installation = ""
        sourceStates.removeAll()
        lastError = "local_storage_reset"
        if uptime() < storageResetAt {
            storageRetryAt = storageResetAt
            rearm()
            return
        }
        storageResetAt = uptime() + 60_000_000_000
        Ledger.destroy(directory: directory, configuration: configuration)
        storageRetryAt = 0
        ensureStorage()
    }

    @discardableResult private func ensureStorage() -> Bool {
        if let ledger {
            guard uptime() >= storageRetryAt else { return true }
            reconcile(ledger)
            return self.ledger != nil
        }
        guard uptime() >= storageRetryAt else { return false }
        do {
            try bootstrap()
            return ledger != nil
        } catch {
            ledger = nil
            backoff()
            lastError = "local_storage_failed"
            record("error", "sdk.storage", "unavailable", code: TraceSanitizer.failure(error), attrs: ["attempt": storageFailures])
            if case SDKError.storageCorrupt = error, uptime() >= storageResetAt {
                storageResetAt = uptime() + 60_000_000_000
                Ledger.destroy(directory: directory, configuration: configuration)
                storageRetryAt = 0
                return ensureStorage()
            }
            rearm()
            return false
        }
    }

    private func bootstrap() throws {
        let began = Date()
        if !pendingAbsorbed {
            if let persisted = Consent.read(directory) { absorb(persisted) }
            pendingAbsorbed = true
        }
        let store = try Ledger(directory: directory, configuration: configuration, ownsDirectory: ownsDirectory)
        let existing = try store.value("installation")
        let identifier = try existing ?? store.claim("installation", Wire.id())
        let stored = try store.value("enabled")
        let marker = storedConsent()
        let active: Bool
        if stored == "false" || marker == false { active = false }
        else if stored == "true" { active = true }
        else { active = marker ?? configuration.collectionEnabled }
        if stored == "false" || marker == false { try store.disable() }
        else if !active { try store.purgeQueues() }
        if stored != nil || marker != nil { storeConsent(active) }
        if let raw = try store.value("flush_interval_ms"), let value = Double(raw), value.isFinite { flushInterval = min(max(value, 1000), 60000) / 1000 }
        if let level = try store.value("server_log_level"), TraceLevel.serverNames.contains(level) { serverLevel = level }
        store.onExpired = { [weak self] count in self?.record("warn", "sdk.queue", "expired", code: "retention_elapsed", attrs: ["count": count]) }
        store.onCorrupt = { [weak self] count in self?.record("error", "sdk.queue", "corrupt_rows_dropped", attrs: ["count": count]) }
        ledger = store
        installation = identifier
        enabled = active
        storageFailures = 0
        if store.recovered { record("error", "sdk.storage", "reset", code: "corrupt_database") }
        record("info", "sdk.storage", "opened", duration: Date().timeIntervalSince(began))
        record("info", "sdk.installation", existing == nil ? "created" : "restored", attrs: [
            "environment": configuration.environment, "collection": active, "sdk_version": Wire.version,
        ])
        let wanted = intent()
        if consentPending(wanted) { try applyIntent(wanted, store) }
        else {
            grant(active)
            if active && allowed() { startCollection() } else { record("info", "sdk.collection", "disabled_by_host") }
        }
        settlePending()
        drainLinks()
    }

    private func reconcile(_ ledger: Ledger) {
        let wanted = intent()
        guard consentPending(wanted) else {
            if enabled, !started, allowed() { startCollection() }
            return
        }
        do {
            try applyIntent(wanted, ledger)
            settlePending()
        } catch {
            backoff()
            fail(error)
            let now = uptime()
            let wait = storageRetryAt > now ? Double(storageRetryAt - now) / 1_000_000_000 : 1
            core.asyncAfter(deadline: .now() + max(1, wait)) { [weak self] in self?.applyConsent() }
        }
    }

    private func applyIntent(_ wanted: Intent, _ ledger: Ledger) throws {
        if wanted.deletions > deleted {
            stopCollection()
            storeConsent(false)
            let identifier = Wire.id()
            try ledger.reset(installation: identifier)
            installation = identifier
            sourceStates.removeAll()
            deleted = wanted.deletions
            purged = max(purged, wanted.withdrawals)
        } else if wanted.withdrawals > purged {
            stopCollection()
            storeConsent(false)
            try ledger.disable()
            purged = wanted.withdrawals
        }
        let active = wanted.requested ?? enabled
        guard active else {
            enabled = false
            grant(false)
            return
        }
        if try ledger.value("enabled") != "true" { try ledger.set("enabled", "true") }
        storeConsent(true)
        if enabled && started {
            grant(true)
            safely { try pump() }
            return
        }
        generation += 1
        enabled = true
        grant(true)
        guard allowed() else { return }
        record("info", "sdk.collection", "enabled")
        startCollection()
    }

    private func clearHistory(_ ledger: Ledger) throws -> Bool {
        guard try ledger.value("history_deletion") == "pending" else { return true }
        guard DeviceSources.deleteMarker(configuration: configuration) else { return false }
        try ledger.execute("DELETE FROM meta WHERE key='history_deletion'")
        return true
    }

    private func applyConsent() {
        if let ledger {
            reconcile(ledger)
            return
        }
        if ensureStorage() { return }
        let wanted = intent()
        if wanted.deletions > deleted {
            Ledger.destroy(directory: directory, configuration: configuration)
            storageRetryAt = 0
        }
        if wanted.withdrawals > purged { storeConsent(false) }
        if wanted.deletions > deleted, ensureStorage() { return }
        enabled = wanted.requested ?? enabled
        grant(enabled)
        if !allowed() { stopCollection() }
    }

    private func startCollection() {
        do {
            try begin()
            started = true
            storageFailures = 0
        } catch {
            started = false
            backoff()
            fail(error)
            rearm()
        }
    }

    private func envelope(_ messages: [[String: Any]]) -> [String: Any] {
        ["schema_version": 1, "app_id": configuration.appID, "environment": configuration.environment, "installation_id": installation,
         "platform": "ios", "package_name": bundleIdentifier, "sdk_version": Wire.version, "sent_at": Wire.now(), "messages": messages]
    }

    private func begin() throws {
        guard let ledger else { throw SDKError.storageUnavailable }
        let previous = try ledger.value("first_open")
        let known = previous.flatMap { Int64($0) }
        let first = known ?? Wire.now()
        if known == nil {
            try ledger.set("first_open", String(first))
            record("info", "sdk.first_open", "recorded")
        }
        if try !ledger.hasPending("install") {
            let id = Wire.id()
            try ledger.transaction {
                _ = try ledger.enqueue(id: id, kind: "install", body: Wire.message("install", id: id, createdAt: first, data: ["first_opened_at": first]))
            }
        }
        let purgedAdvertising = try ledger.purgeAdvertising()
        if purgedAdvertising > 0 { record("info", "sdk.source.advertising_id", "purged", code: "main_endpoint_forbidden", attrs: ["count": purgedAdvertising]) }
        replaceSources(nil)?.cancel()
        sourcesStartedAt = Date()
        record("debug", "sdk.sources", "started", attrs: ["device": configuration.collectDeviceSignals, "advertising_id": configuration.collectAdvertisingID])
        let collector = DeviceSources(configuration: configuration, emit: { [weak self] kind, data in
            self?.ingest(kind, data)
        }, status: { [weak self] name, value in
            self?.core.async { [weak self] in self?.sourceState(name, value) }
        })
        replaceSources(collector)
        guard allowed() else {
            replaceSources(nil)?.cancel()
            return
        }
        collector.collect(isNewInstallation: previous == nil, history: try clearHistory(ledger))
        try pump()
    }

    func ingest(_ kind: String, _ data: [String: Any]) {
        core.async { [weak self] in
            guard let self, self.enabled, self.allowed(), let ledger = self.ledger else { return }
            self.safely {
                let message = Wire.signal(kind, data)
                if kind == "advertising_id" {
                    guard self.trackingTransport != nil else { return }
                    if self.trackingPending == nil {
                        self.trackingNextAt = 0
                        self.trackingAttempts = 0
                    }
                    self.trackingPending = message
                } else if let id = message["id"] as? String, !(try ledger.enqueue(id: id, kind: "signal", body: message)) {
                    self.record("warn", "sdk.queue", "rejected", code: "queue_full", attrs: ["kind": "signal"])
                }
                try self.pump()
            }
        }
    }

    private func sourceState(_ name: String, _ value: String) {
        let previous = sourceStates.updateValue(value, forKey: name)
        let level: String
        switch value {
        case "available": level = "info"
        case "unavailable", "device_locked_or_interaction_disallowed": level = "warn"
        case "disabled", "unsupported_platform", "host_evidence_required", "development_only", "not_authorized", "tracking_endpoint_not_configured": level = "debug"
        default: level = "info"
        }
        record(level, "sdk.source." + name, value, duration: Date().timeIntervalSince(sourcesStartedAt), attrs: ["previous": previous])
    }

    public func track(_ name: String, properties: [String: Any] = [:], completion: ((WinixTrackResult) -> Void)? = nil) {
        let encoded: Data
        do {
            guard name.range(of: "^[a-z][a-z0-9_]{0,63}$", options: .regularExpression) != nil else { throw SDKError.invalidEvent }
            encoded = try Wire.properties(properties)
        } catch {
            record("warn", "sdk.track", "rejected", code: "invalid_event")
            Winix.deliver(completion, WinixTrackResult(accepted: false, eventID: nil, reason: "invalid_event"))
            return
        }
        let weight = encoded.count + 256
        workLock.lock()
        guard pendingTracks < configuration.maxEvents, pendingTrackBytes + weight <= configuration.maxQueueBytes else {
            workLock.unlock()
            Winix.deliver(completion, WinixTrackResult(accepted: false, eventID: nil, reason: "queue_full"))
            return
        }
        pendingTracks += 1
        pendingTrackBytes += weight
        workLock.unlock()
        core.async { [weak self] in
            guard let self else { Winix.deliver(completion, WinixTrackResult(accepted: false, eventID: nil, reason: "client_released")); return }
            self.workLock.lock()
            self.pendingTracks -= 1
            self.pendingTrackBytes -= weight
            self.workLock.unlock()
            let available = self.ensureStorage()
            guard self.enabled, self.allowed() else { Winix.deliver(completion, WinixTrackResult(accepted: false, eventID: nil, reason: "collection_disabled")); return }
            guard available, let ledger = self.ledger else {
                self.lastError = "local_storage_failed"
                Winix.deliver(completion, WinixTrackResult(accepted: false, eventID: nil, reason: "local_storage_failed"))
                return
            }
            let result: WinixTrackResult
            do {
                let id = Wire.id()
                let accepted = try ledger.transaction {
                    try ledger.enqueue(id: id, kind: "event", body: Wire.message("event", id: id, createdAt: Wire.now(),
                        data: ["name": name, "sequence": try ledger.nextSequence(), "properties": try Wire.decode(encoded)]))
                }
                result = WinixTrackResult(accepted: accepted, eventID: accepted ? id : nil, reason: accepted ? nil : "queue_full")
                self.record(accepted ? "info" : "warn", "sdk.track", accepted ? "accepted" : "rejected", code: accepted ? nil : "queue_full", attrs: ["event": name])
            } catch {
                result = WinixTrackResult(accepted: false, eventID: nil, reason: "local_storage_failed")
                self.fail(error, step: "sdk.track", attrs: ["event": name])
            }
            Winix.deliver(completion, result)
            self.safely { try self.pump() }
        }
    }

    @discardableResult public func handleLink(_ url: URL) -> Bool {
        guard let token = Wire.token(url, scheme: Wire.scheme(bundleIdentifier)) else { return false }
        return call { client in
            guard client.ensureStorage() else {
                if !client.pendingLinks.contains(token) {
                    if client.pendingLinks.count >= 4 { client.pendingLinks.removeFirst() }
                    client.pendingLinks.append(token)
                }
                client.record("warn", "sdk.link", "deferred", code: "local_storage_failed")
                return
            }
            client.queueLink(token)
        }
    }

    private func queueLink(_ token: String) {
        guard let ledger else { return }
        guard enabled, allowed() else { record("info", "sdk.link", "ignored", code: "collection_disabled"); return }
        safely {
            let id = Wire.id()
            let queued = try ledger.enqueue(id: id, kind: "link", body: Wire.message("link", id: id, createdAt: Wire.now(), data: ["token": token, "source": "link"]))
            record(queued ? "info" : "warn", "sdk.link", queued ? "queued" : "rejected", code: queued ? nil : "queue_full")
            try pump()
        }
    }

    private func drainLinks() {
        while ledger != nil, !pendingLinks.isEmpty { queueLink(pendingLinks.removeFirst()) }
    }

    public func flush() {
        guard claimFlag(\.flushQueued) else { return }
        core.async { [weak self] in
            guard let self else { return }
            self.releaseFlag(\.flushQueued)
            guard self.ensureStorage() else { return }
            self.flushRequested = true
            self.safely { try self.pump() }
        }
    }

    @discardableResult public func submitAppTransaction(_ signedJWS: String) -> Bool {
        guard signedJWS.utf8.count <= 32768, signedJWS.range(of: "^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$", options: .regularExpression) != nil else {
            record("warn", "sdk.app_transaction", "rejected", code: "invalid_shape")
            return false
        }
        return call { _ in
            guard self.ensureStorage(), self.enabled, self.allowed(), let ledger = self.ledger else { return }
            self.safely {
                let message = Wire.signal("app_transaction", ["verification": "requires_server_verification", "signed_transaction": signedJWS])
                if let id = message["id"] as? String, try ledger.enqueue(id: id, kind: "signal", body: message) {
                    self.sourceStates["app_transaction"] = "submitted_requires_server_verification"
                    self.record("info", "sdk.app_transaction", "queued")
                }
                try self.pump()
            }
        }
    }

    public func setCollectionEnabled(_ value: Bool) {
        if value {
            stateLock.lock()
            requested = true
            stateLock.unlock()
        } else { withdraw(deleting: false) }
        queueConsent()
    }

    public func deleteLocalData() {
        withdraw(deleting: true)
        queueConsent()
    }

    private func queueConsent() {
        guard claimFlag(\.consentQueued) else { return }
        core.async { [weak self] in
            guard let self else { return }
            self.releaseFlag(\.consentQueued)
            self.applyConsent()
            if let ledger = self.ledger, (try? self.clearHistory(ledger)) == false { self.lastError = "history_deletion_unavailable" }
        }
    }

    public func diagnostics(_ completion: @escaping (WinixDiagnostics) -> Void) {
        let admitted = call { _ in
            let stats = try? self.ledger?.stats()
            var value = WinixDiagnostics(enabled: self.enabled, installationID: self.installation.isEmpty ? nil : self.installation,
                queued: stats?.count ?? 0, queueBytes: stats?.bytes ?? 0,
                rejected: Int((try? self.ledger?.value("rejected")) ?? "0") ?? 0,
                expired: Int((try? self.ledger?.value("expired")) ?? "0") ?? 0,
                lastHTTPStatus: self.lastStatus, lastError: self.lastError,
                attributionStatus: try? self.ledger?.value("attribution_status"),
                attributionMethod: try? self.ledger?.value("attribution_method"), sources: self.sourceStates)
            value.diagnosticsQueued = (try? self.ledger?.traceStats().count) ?? 0
            value.diagnosticsDropped = self.traceDropped
            value.diagnosticsRemote = self.sendLevel != "off"
            Winix.deliver(completion, value)
        }
        if !admitted {
            Winix.deliver(completion, WinixDiagnostics(enabled: false, installationID: nil, queued: 0, queueBytes: 0, rejected: 0, expired: 0, lastHTTPStatus: nil, lastError: "sdk_unavailable", attributionStatus: nil, attributionMethod: nil, sources: [:]))
        }
    }

    private func logMessage(_ record: (id: String, body: [String: Any])) -> [String: Any]? {
        let body = record.body
        guard let level = body["level"] as? String, TraceLevel.serverNames.contains(level), level != "off",
              let step = body["step"] as? String, let outcome = body["outcome"] as? String else { return nil }
        var data: [String: Any] = ["level": level, "step": step, "outcome": outcome, "attributes": body["attrs"] as? [String: Any] ?? [:]]
        if let code = body["code"] as? String { data["code"] = code }
        if let duration = body["duration_ms"] as? NSNumber { data["duration_ms"] = duration }
        if let sequence = body["seq"] as? NSNumber { data["sequence"] = sequence }
        let at = (body["at"] as? NSNumber)?.int64Value ?? Wire.now()
        return Wire.message("log", id: record.id, createdAt: at, data: data)
    }

    private func mainReady(_ ledger: Ledger) throws -> Bool {
        if try ledger.urgentPending() { return true }
        guard let oldest = try ledger.oldestDueEvent() else { return false }
        let now = Wire.now()
        return flushRequested || oldest <= now - Int64(flushInterval * 1000) || oldest > now + 60_000
    }

    private func pump() throws {
        guard enabled, allowed(), let ledger else { return }
        if inFlight {
            if uptime() - flightAt < UInt64(configuration.networkTimeout * 1_000_000_000) + WinixClient.flightGrace {
                if !preempted {
                    if inFlightTracking, try mainReady(ledger) {
                        preempted = true
                        trackingTransport?.cancel()
                    } else if inFlightDeferred, try ledger.urgentPending() {
                        preempted = true
                        transport.cancel()
                    } else if inFlightTracking, let oldest = try ledger.oldestDueEvent() {
                        schedule(Double(oldest + Int64(flushInterval * 1000) - Wire.now()) / 1000)
                    }
                }
                return
            }
            inFlight = false
            inFlightDeferred = false
            inFlightTracking = false
            preempted = false
            flight += 1
            record("warn", "sdk.transport.send", "abandoned", code: "no_completion")
        }
        if laneNextAt > uptime() {
            if try shipTracking() { return }
            schedule(Double(laneNextAt - uptime()) / 1_000_000_000)
            return
        }
        let selection = try ledger.batch(limit: batchLimit)
        var messages = [Message]()
        var stray = Set<String>()
        for item in selection.messages {
            if item.kind == "signal", DeviceSources.carriesAdvertising(item.data) { stray.insert(item.id) } else { messages.append(item) }
        }
        if !stray.isEmpty {
            try ledger.acknowledge(stray)
            record("info", "sdk.source.advertising_id", "dropped", code: "main_endpoint_forbidden", attrs: ["count": stray.count])
        }
        let level = sendLevel
        var logs = [(id: String, message: [String: Any])]()
        if !selection.full, level != "off", uptime() >= traceNextAt, batchLimit > messages.count {
            var discarded = [String]()
            for record in try ledger.traceBatch(limit: min(100, batchLimit - messages.count)) {
                if let log = logMessage(record), let value = (log["data"] as? [String: Any])?["level"] as? String, TraceLevel.enabled(level, value) {
                    logs.append((record.id, log))
                } else { discarded.append(record.id) }
            }
            if !discarded.isEmpty {
                try ledger.traceAcknowledge(discarded)
                traceDropped += discarded.count
            }
        }
        let now = Wire.now()
        let interval = Int64(flushInterval * 1000)
        let urgent = messages.contains { $0.kind != "event" }
        let oldest = (messages.filter { $0.kind == "event" }.map(\.createdAt) + logs.compactMap { $0.message["created_at"] as? Int64 }).min()
        let full = selection.full || messages.count + logs.count >= batchLimit
        let ready = urgent || flushRequested || full || oldest.map { $0 <= now - interval || $0 > now + 60_000 } ?? false
        guard ready, !(messages.isEmpty && logs.isEmpty) else {
            if try shipTracking() { return }
            var waits = [TimeInterval]()
            if let next = try ledger.nextDelay() { waits.append(next) }
            if let oldest { waits.append(Double(oldest + interval - now) / 1000) }
            let clock = uptime()
            if trackingPending != nil, trackingNextAt > clock { waits.append(Double(trackingNextAt - clock) / 1_000_000_000) }
            if level != "off", traceNextAt > clock, (try? ledger.traceStats().count) ?? 0 > 0 { waits.append(Double(traceNextAt - clock) / 1_000_000_000) }
            if let wait = waits.min() { schedule(wait) }
            return
        }
        if !selection.full { flushRequested = false }
        try send(messages, logs, deferred: !urgent)
    }

    private func send(_ messages: [Message], _ logs: [(id: String, message: [String: Any])], deferred: Bool) throws {
        let wire = try messages.map { try $0.wire() } + logs.map(\.message)
        let payload = try Wire.encode(envelope(wire))
        let logIDs = logs.map(\.id)
        inFlight = true
        inFlightDeferred = deferred
        preempted = false
        flight += 1
        let ticket = flight
        flightAt = uptime()
        armWatchdog()
        let sentGeneration = generation
        let started = Date()
        let attempt = messages.map(\.attempts).max() ?? traceAttempts
        let compressed = gzip
        transport.send(path: "/v1/sdk/batch", data: payload, compress: compressed, permitted: permission()) { [weak self] result in
            self?.core.async { [weak self] in
                guard let self, ticket == self.flight else { return }
                self.watchdog?.cancel()
                self.inFlight = false
                let yielded = self.preempted && self.inFlightDeferred
                self.inFlightDeferred = false
                self.preempted = false
                self.settle {
                    guard self.enabled, self.allowed(), self.generation == sentGeneration else { try self.pump(); return }
                    if yielded, case .failure = result { try self.pump(); return }
                    let elapsed = Date().timeIntervalSince(started)
                    let quiet = messages.isEmpty
                    switch result {
                    case .success(let reply):
                        if !quiet, reply.status != 200 {
                            self.record((200...299).contains(reply.status) ? "debug" : "warn", "sdk.transport.send", "http_\(reply.status)", duration: elapsed,
                                        attrs: ["path": "batch", "batch": wire.count, "attempt": attempt])
                        }
                        try self.handle(messages, logIDs, reply, compressed: compressed)
                    case .failure(let error):
                        self.lastError = "network_unavailable"
                        let delay = RetryPolicy.delay(attempt: attempt)
                        try self.retry(messages, logs: !logIDs.isEmpty, delay: delay)
                        self.pause(delay, network: true)
                        if self.networkRetry.count + messages.count > 5000 { self.networkRetry.removeAll() }
                        self.networkRetry.formUnion(messages.map(\.id))
                        self.networkFailedAt = self.uptime()
                        self.traceNetworkFailure = !logIDs.isEmpty
                        if !quiet {
                            self.record("warn", "sdk.transport.send", "network_error", code: TraceSanitizer.failure(error), duration: elapsed,
                                        attrs: ["path": "batch", "batch": wire.count, "attempt": attempt, "retry_ms": Int(delay * 1000)])
                        }
                        self.schedule(delay)
                    }
                    try self.pump()
                }
            }
        }
    }

    private func pause(_ delay: TimeInterval, network: Bool = false) {
        laneNextAt = uptime() + UInt64(min(max(delay.isFinite ? delay : 0, 0), 86400) * 1_000_000_000)
        laneNetwork = network
    }

    private func retry(_ messages: [Message], logs: Bool, delay: TimeInterval) throws {
        if !messages.isEmpty { try ledger?.retry(messages, delay: delay) }
        if logs {
            traceAttempts = min(traceAttempts + 1, 1000)
            traceNextAt = uptime() + UInt64(min(max(delay.isFinite ? delay : 0, 0), 86400) * 1_000_000_000)
        }
    }

    private func shipTracking() throws -> Bool {
        guard let trackingTransport, let message = trackingPending, uptime() >= trackingNextAt else { return false }
        guard advertisingAuthorization(configuration) else {
            trackingPending = nil
            record("info", "sdk.source.advertising_id", "dropped", code: "not_authorized", attrs: ["count": 1])
            return false
        }
        let identifier = message["id"] as? String
        let payload = try Wire.encode(envelope([message]))
        inFlight = true
        inFlightTracking = true
        preempted = false
        flight += 1
        let ticket = flight
        flightAt = uptime()
        armWatchdog()
        let sentGeneration = generation
        let started = Date()
        let attempt = trackingAttempts
        let compressed = trackingGzip
        trackingTransport.send(path: "/v1/sdk/batch", data: payload, compress: compressed, permitted: permission()) { [weak self] result in
            self?.core.async { [weak self] in
                guard let self, ticket == self.flight else { return }
                self.watchdog?.cancel()
                self.inFlight = false
                self.inFlightTracking = false
                let yielded = self.preempted
                self.preempted = false
                self.settle {
                    guard self.enabled, self.allowed(), self.generation == sentGeneration else { try self.pump(); return }
                    if yielded, case .failure = result { try self.pump(); return }
                    let current = self.trackingPending?["id"] as? String == identifier
                    let elapsed = Date().timeIntervalSince(started)
                    switch result {
                    case .success(let reply):
                        if reply.status != 200 {
                            self.record((200...299).contains(reply.status) ? "debug" : "warn", "sdk.transport.send", "http_\(reply.status)", duration: elapsed,
                                        attrs: ["path": "tracking_batch", "batch": 1, "attempt": attempt])
                        }
                        self.trackingNetworkFailure = false
                        self.handleTracking(reply, identifier: identifier, current: current, compressed: compressed)
                    case .failure(let error):
                        self.trackingNetworkFailure = true
                        self.trackingAttempts = min(self.trackingAttempts + 1, 1000)
                        let delay = RetryPolicy.delay(attempt: self.trackingAttempts)
                        self.trackingNextAt = self.uptime() + UInt64(delay * 1_000_000_000)
                        self.record("warn", "sdk.transport.send", "network_error", code: TraceSanitizer.failure(error), duration: elapsed,
                                    attrs: ["path": "tracking_batch", "batch": 1, "attempt": attempt, "retry_ms": Int(delay * 1000)])
                    }
                    try self.pump()
                }
            }
        }
        return true
    }

    private func handleTracking(_ reply: Reply, identifier: String?, current: Bool, compressed: Bool) {
        let code = bounded(reply.body?["code"])
        func later(_ delay: TimeInterval) {
            trackingAttempts = min(trackingAttempts + 1, 1000)
            trackingNextAt = uptime() + UInt64(min(max(delay, 0), 86400) * 1_000_000_000)
        }
        if (200...299).contains(reply.status) {
            let acked = Set(((reply.body?["acked"] as? [Any]) ?? []).prefix(2000).compactMap { $0 as? String })
            let refused = Set(((reply.body?["rejected"] as? [Any]) ?? []).prefix(2000).compactMap { ($0 as? [String: Any])?["id"] as? String })
            if let identifier, acked.contains(identifier) || refused.contains(identifier) {
                if current { trackingPending = nil }
                trackingAttempts = 0
                trackingNextAt = 0
            } else { later(RetryPolicy.delay(attempt: trackingAttempts + 1)) }
        } else if reply.status == 400 && code == "invalid_envelope" {
            if current { trackingPending = nil }
            record("error", "sdk.transport.permanent", "dropped", code: "invalid_envelope", attrs: ["path": "tracking_batch", "count": 1])
        } else if reply.status == 415 && compressed {
            trackingGzip = false
        } else if RetryPolicy.temporary(reply.status) {
            later(RetryPolicy.delay(attempt: trackingAttempts + 1, minimum: reply.retryAfter))
        } else {
            let delay = RetryPolicy.slow(attempt: trackingAttempts)
            later(delay)
            record("warn", "sdk.transport.retry", "slow", code: "http_\(reply.status)", attrs: ["path": "tracking_batch", "retry_ms": Int(delay * 1000), "server_code": code])
        }
    }

    private func bounded(_ value: Any?) -> String? {
        guard let text = value as? String, !text.isEmpty else { return nil }
        var scalars = String.UnicodeScalarView()
        scalars.append(contentsOf: text.unicodeScalars.prefix(64))
        return String(scalars)
    }

    private func handle(_ messages: [Message], _ logs: [String], _ reply: Reply, compressed: Bool) throws {
        guard let ledger else { throw SDKError.storageUnavailable }
        let quiet = messages.isEmpty
        func note(_ level: String, _ step: String, _ outcome: String, code: String? = nil, attrs: [String: Any?] = [:]) {
            if !quiet { record(level, step, outcome, code: code, attrs: attrs) }
        }
        lastStatus = reply.status
        networkRetry.subtract(messages.map(\.id))
        laneNextAt = 0
        laneNetwork = false
        let code = bounded(reply.body?["code"])
        let attempt = messages.map(\.attempts).max() ?? traceAttempts
        let total = messages.count + logs.count
        if (200...299).contains(reply.status) {
            let sent = Set(messages.map(\.id))
            let sentLogs = Set(logs)
            let acked = Set(((reply.body?["acked"] as? [Any]) ?? []).prefix(2000).compactMap { $0 as? String })
            var refused = Set<String>()
            var reasons = [String: Int]()
            for item in ((reply.body?["rejected"] as? [Any]) ?? []).prefix(2000) {
                guard let entry = item as? [String: Any], let id = entry["id"] as? String, sent.contains(id) || sentLogs.contains(id), !refused.contains(id) else { continue }
                refused.insert(id)
                reasons[bounded(entry["code"]) ?? "unknown", default: 0] += 1
            }
            let done = acked.union(refused)
            try ledger.acknowledge(done.intersection(sent))
            let doneLogs = done.intersection(sentLogs)
            if !doneLogs.isEmpty { try ledger.traceAcknowledge(Array(doneLogs)) }
            let rejectedMessages = refused.intersection(sent).count
            if rejectedMessages > 0 { try ledger.increment("rejected", by: rejectedMessages) }
            traceDropped += refused.intersection(sentLogs).count
            for (reason, count) in reasons.sorted(by: { $0.key < $1.key }).prefix(8) {
                note("warn", "sdk.transport.ack", "message_rejected", code: reason, attrs: ["count": count])
            }
            let remaining = messages.filter { !done.contains($0.id) }
            let remainingLogs = sentLogs.subtracting(done)
            if !remaining.isEmpty || !remainingLogs.isEmpty {
                lastError = "incomplete_acknowledgement"
                let delay = RetryPolicy.delay(attempt: remaining.map(\.attempts).max() ?? traceAttempts)
                try retry(remaining, logs: !remainingLogs.isEmpty, delay: delay)
                note("warn", "sdk.transport.ack", "incomplete", attrs: ["missing": remaining.count + remainingLogs.count, "retry_ms": Int(delay * 1000)])
                schedule(delay)
            } else {
                lastError = nil
                if !logs.isEmpty {
                    traceAttempts = 0
                    traceNextAt = 0
                }
            }
            try applyAttribution(reply.body?["attribution"])
            try applyConfig(reply.body?["config"])
        } else if reply.status == 400 && code == "invalid_envelope" {
            try ledger.acknowledge(Set(messages.map(\.id)))
            if !logs.isEmpty { try ledger.traceAcknowledge(logs) }
            if !messages.isEmpty { try ledger.increment("rejected", by: messages.count) }
            traceDropped += logs.count
            lastError = "invalid_envelope"
            note("error", "sdk.transport.permanent", "dropped", code: "invalid_envelope", attrs: ["count": total])
        } else if reply.status == 413 && total > 1 {
            batchLimit = max(1, total / 2)
            try retry(messages, logs: false, delay: 0)
            note("warn", "sdk.transport.split", "batch_reduced", code: "http_413", attrs: ["limit": batchLimit])
        } else if reply.status == 415 && compressed {
            gzip = false
            try retry(messages, logs: false, delay: 0)
            note("warn", "sdk.transport.encoding", "identity", code: "http_415")
        } else if RetryPolicy.temporary(reply.status) {
            let delay = RetryPolicy.delay(attempt: attempt, minimum: reply.retryAfter)
            try retry(messages, logs: !logs.isEmpty, delay: delay)
            pause(delay)
            lastError = "http_\(reply.status)"
            note("warn", "sdk.transport.retry", "scheduled", code: "http_\(reply.status)", attrs: ["retry_ms": Int(delay * 1000), "server_code": code])
            schedule(delay)
        } else {
            let delay = RetryPolicy.slow(attempt: attempt)
            try retry(messages, logs: !logs.isEmpty, delay: delay)
            pause(delay)
            lastError = "http_\(reply.status)"
            note("warn", "sdk.transport.retry", "slow", code: "http_\(reply.status)", attrs: ["retry_ms": Int(delay * 1000), "server_code": code])
            schedule(delay)
        }
    }

    private func applyAttribution(_ value: Any?) throws {
        guard let ledger, let item = value as? [String: Any], let status = bounded(item["status"]) else { return }
        let method = bounded(item["method"])
        let reason = bounded(item["reason"])
        let previous = try ledger.value("attribution_status")
        let previousReason = try ledger.value("attribution_reason")
        if previous != status { try ledger.set("attribution_status", status) }
        if let reason, previousReason != reason { try ledger.set("attribution_reason", reason) }
        if previous != status || (reason != nil && previousReason != reason) {
            record(status == "conflict" ? "warn" : "info", "sdk.attribution", status, code: reason, attrs: ["method": method, "previous": previous])
        }
        if let method, try ledger.value("attribution_method") != method { try ledger.set("attribution_method", method) }
    }

    private func applyConfig(_ value: Any?) throws {
        guard let ledger else { return }
        let item = value as? [String: Any]
        var interval: TimeInterval = 15
        if let number = item?["flush_interval_ms"] as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(), number.doubleValue.isFinite {
            interval = min(max(number.doubleValue, 1000), 60000) / 1000
        }
        let stored = try ledger.value("flush_interval_ms")
        if interval != flushInterval || stored == nil {
            flushInterval = interval
            try ledger.set("flush_interval_ms", String(Int(interval * 1000)))
        }
        guard let item, item.keys.contains("log_level") else { return }
        let level = (item["log_level"] as? String).flatMap { TraceLevel.serverNames.contains($0) ? $0 : nil } ?? "off"
        guard level != serverLevel else { return }
        serverLevel = level
        try ledger.set("server_log_level", level)
        if level == "off" { try ledger.traceClear() }
    }

    private func schedule(_ delay: TimeInterval) {
        let bounded = min(max(0.1, delay.isFinite ? delay : 0.1), 86400)
        let now = uptime()
        let deadline = now + UInt64(bounded * 1_000_000_000)
        if let retry, !retry.isCancelled, retryDeadline > now, retryDeadline <= deadline + 1_000_000_000 { return }
        retry?.cancel()
        let work = DispatchWorkItem { [weak self] in
            self?.retryDeadline = 0
            self?.safely { try self?.pump() }
        }
        retry = work
        retryDeadline = deadline
        armedRetryTimers += 1
        core.asyncAfter(deadline: .now() + bounded, execute: work)
    }
}
