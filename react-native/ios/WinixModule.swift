import Foundation
import React

@objc(WinixModule)
final class WinixModule: NSObject {
    @objc static func requiresMainQueueSetup() -> Bool { false }

    @objc(initialize:resolver:rejecter:)
    func initialize(_ options: [String: Any], resolve: RCTPromiseResolveBlock, reject: RCTPromiseRejectBlock) {
        func address(_ key: String) -> URL?? {
            guard let raw = options[key], !(raw is NSNull) else { return .some(nil) }
            guard let text = raw as? String, let url = URL(string: text) else { return nil }
            return .some(url)
        }
        guard let appID = options["appId"] as? String, let development = address("developmentEndpoint"), let developmentTracking = address("developmentTrackingEndpoint") else {
            reject("WINIX_CONFIG", "Invalid configuration", nil)
            return
        }
        resolve(Winix.initialize(WinixConfiguration(appID: appID, developmentEndpoint: development,
            environment: options["environment"] as? String ?? "production",
            collectionEnabled: options["collectionEnabled"] as? Bool ?? true,
            collectDeviceSignals: options["collectDeviceSignals"] as? Bool ?? false,
            collectAdvertisingID: options["collectAdvertisingId"] as? Bool ?? false,
            allowLocalHTTP: options["allowLocalHttp"] as? Bool ?? false,
            diagnosticsLevel: options["diagnosticsLevel"] as? String ?? "auto",
            remoteDiagnostics: options["remoteDiagnostics"] as? Bool ?? true,
            localLogs: options["localLogs"] as? Bool ?? false,
            developmentTrackingEndpoint: developmentTracking)))
    }

    @objc(track:properties:resolver:rejecter:)
    func track(_ name: String, properties: [String: Any], resolve: @escaping RCTPromiseResolveBlock, reject: RCTPromiseRejectBlock) {
        Winix.track(name, properties: properties) { result in
            var value: [String: Any] = ["accepted": result.accepted]
            if let id = result.eventID { value["eventId"] = id }
            if let reason = result.reason { value["reason"] = reason }
            resolve(value)
        }
    }

    @objc(handleLink:resolver:rejecter:)
    func handleLink(_ raw: String, resolve: RCTPromiseResolveBlock, reject: RCTPromiseRejectBlock) { resolve(URL(string: raw).map(Winix.handleLink) ?? false) }
    @objc(flush:rejecter:)
    func flush(_ resolve: RCTPromiseResolveBlock, reject: RCTPromiseRejectBlock) { Winix.flush(); resolve(nil) }
    @objc(setCollectionEnabled:resolver:rejecter:)
    func setCollectionEnabled(_ enabled: Bool, resolve: RCTPromiseResolveBlock, reject: RCTPromiseRejectBlock) { Winix.setCollectionEnabled(enabled); resolve(nil) }
    @objc(deleteLocalData:rejecter:)
    func deleteLocalData(_ resolve: RCTPromiseResolveBlock, reject: RCTPromiseRejectBlock) { Winix.deleteLocalData(); resolve(nil) }
    @objc(diagnostics:rejecter:)
    func diagnostics(_ resolve: @escaping RCTPromiseResolveBlock, reject: RCTPromiseRejectBlock) {
        Winix.diagnostics { item in
            var value: [String: Any] = ["enabled": item.enabled, "queued": item.queued, "queueBytes": item.queueBytes, "rejected": item.rejected, "expired": item.expired, "sources": item.sources]
            value["installationId"] = item.installationID
            value["lastHttpStatus"] = item.lastHTTPStatus
            value["lastError"] = item.lastError
            value["attributionStatus"] = item.attributionStatus
            value["attributionMethod"] = item.attributionMethod
            value["diagnosticsQueued"] = item.diagnosticsQueued
            value["diagnosticsDropped"] = item.diagnosticsDropped
            value["diagnosticsRemote"] = item.diagnosticsRemote
            resolve(value)
        }
    }
}
