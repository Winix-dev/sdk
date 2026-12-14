import Foundation
#if canImport(UIKit)
import UIKit
#endif
#if canImport(AdSupport)
import AdSupport
import AppTrackingTransparency
#endif
#if canImport(Network)
import Network
#endif
#if canImport(Security)
import Security
import LocalAuthentication
#endif

final class DeviceSources {
    private let configuration: WinixConfiguration
    private let emit: (String, [String: Any]) -> Void
    private let status: (String, String) -> Void
    private let lock = NSLock()
    private var stopped = false
    #if canImport(Network)
    private var monitor: NWPathMonitor?
    #endif

    init(configuration: WinixConfiguration, emit: @escaping (String, [String: Any]) -> Void, status: @escaping (String, String) -> Void) {
        self.configuration = configuration
        self.emit = emit
        self.status = status
    }

    func cancel() {
        lock.lock()
        stopped = true
        #if canImport(Network)
        let currentMonitor = monitor
        #endif
        lock.unlock()
        #if canImport(Network)
        currentMonitor?.cancel()
        #endif
    }

    private func send(_ kind: String, _ data: [String: Any]) {
        lock.lock()
        let active = !stopped
        lock.unlock()
        if active { emit(kind, data); status(kind, "available") }
    }

    func collect(isNewInstallation: Bool, history: Bool = true) {
        #if canImport(UIKit)
        if configuration.collectDeviceSignals && configuration.environment == "development" {
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                var system = utsname()
                uname(&system)
                let model = withUnsafeBytes(of: &system.machine) { bytes -> String in
                    String(decoding: bytes.prefix { $0 != 0 }, as: UTF8.self)
                }
                let screen = UIScreen.main
                self.send("device", [
                    "model": model, "os_version": UIDevice.current.systemVersion,
                    "os_build": Self.systemBuild(), "languages": Locale.preferredLanguages,
                    "region": Locale.current.regionCode ?? "unknown", "timezone": TimeZone.current.identifier,
                    "screen_width": Int(screen.nativeBounds.width), "screen_height": Int(screen.nativeBounds.height),
                    "density": screen.nativeScale, "network_type": "unknown",
                ])
                self.networkType()
            }
        } else { status("device", configuration.collectDeviceSignals ? "development_only" : "disabled") }
        #else
        status("device", "unsupported_platform")
        #endif
        advertisingID()
        if history { marker(isNewInstallation: isNewInstallation) } else { status("reinstallation", "history_deletion_pending") }
        status("app_transaction", "host_evidence_required")
    }

    private func advertisingID() {
        guard configuration.collectAdvertisingID else { status("advertising_id", "disabled"); return }
        guard configuration.trackingEndpoint != nil else { status("advertising_id", "tracking_endpoint_not_configured"); return }
        #if canImport(AdSupport)
        guard #available(iOS 14, *), ATTrackingManager.trackingAuthorizationStatus == .authorized else {
            status("advertising_id", "not_authorized")
            return
        }
        let value = ASIdentifierManager.shared().advertisingIdentifier.uuidString.lowercased()
        guard value != "00000000-0000-0000-0000-000000000000" else { status("advertising_id", "unavailable"); return }
        send("advertising_id", ["value": value, "type": "idfa"])
        #else
        status("advertising_id", "unsupported_platform")
        #endif
    }

    static func advertisingAuthorized(_ configuration: WinixConfiguration) -> Bool {
        guard configuration.collectAdvertisingID else { return false }
        #if canImport(AdSupport) && os(iOS)
        if #available(iOS 14, *) { return ATTrackingManager.trackingAuthorizationStatus == .authorized }
        return false
        #else
        return false
        #endif
    }

    static func carriesAdvertising(_ data: Data) -> Bool {
        guard let body = try? Wire.decode(data) else { return false }
        return Wire.isAdvertising(body)
    }

    func refreshAdvertisingID() {
        lock.lock()
        let active = !stopped
        lock.unlock()
        if active { advertisingID() }
    }

    static func deleteMarker(configuration: WinixConfiguration) -> Bool {
        #if canImport(Security) && os(iOS)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "app.winix.sdk.history",
            kSecAttrAccount as String: configuration.appID + ":" + configuration.environment,
        ]
        let result = SecItemDelete(query as CFDictionary)
        return result == errSecSuccess || result == errSecItemNotFound
        #else
        return true
        #endif
    }

    private func marker(isNewInstallation: Bool) {
        #if canImport(Security) && os(iOS)
        let authentication = LAContext()
        authentication.interactionNotAllowed = true
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "app.winix.sdk.history",
            kSecAttrAccount as String: configuration.appID + ":" + configuration.environment,
            kSecUseAuthenticationContext as String: authentication,
        ]
        let result = SecItemCopyMatching(query as CFDictionary, nil)
        if result == errSecSuccess {
            send("reinstallation", ["prior_marker_present": true, "local_installation_is_new": isNewInstallation])
        } else if result == errSecItemNotFound {
            var insertion = query
            insertion.removeValue(forKey: kSecUseAuthenticationContext as String)
            insertion[kSecValueData as String] = Data(Wire.id().utf8)
            insertion[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            let saved = SecItemAdd(insertion as CFDictionary, nil)
            if saved == errSecSuccess { send("reinstallation", ["prior_marker_present": false, "local_installation_is_new": isNewInstallation]) }
            else { status("reinstallation", keychainState(saved)) }
        } else { status("reinstallation", keychainState(result)) }
        #else
        status("reinstallation", "unsupported_platform")
        #endif
    }

    #if canImport(Security) && os(iOS)
    private func keychainState(_ value: OSStatus) -> String {
        if value == errSecMissingEntitlement { return "missing_entitlement" }
        if value == errSecInteractionNotAllowed { return "device_locked_or_interaction_disallowed" }
        return "unavailable"
    }
    #endif

    #if canImport(UIKit) && canImport(Network)
    private func networkType() {
        let monitor = NWPathMonitor()
        lock.lock()
        guard !stopped else { lock.unlock(); return }
        self.monitor = monitor
        lock.unlock()
        monitor.pathUpdateHandler = { [weak self, weak monitor] path in
            let type = path.usesInterfaceType(.wifi) ? "wifi" : path.usesInterfaceType(.cellular) ? "cellular" : path.usesInterfaceType(.wiredEthernet) ? "ethernet" : "unknown"
            self?.send("device", ["network_type": type])
            monitor?.cancel()
        }
        monitor.start(queue: DispatchQueue(label: "app.winix.sdk.network-source", qos: .utility))
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 3) { [weak monitor] in monitor?.cancel() }
    }
    #endif

    #if canImport(UIKit)
    private static func systemBuild() -> String {
        var length = 0
        guard sysctlbyname("kern.osversion", nil, &length, nil, 0) == 0, length > 0, length < 256 else { return "unknown" }
        var bytes = [CChar](repeating: 0, count: length)
        guard sysctlbyname("kern.osversion", &bytes, &length, nil, 0) == 0 else { return "unknown" }
        return String(cString: bytes)
    }
    #endif
}
