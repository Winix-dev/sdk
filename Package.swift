// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "WinixSDK",
    platforms: [.iOS(.v15), .macOS(.v12)],
    products: [.library(name: "WinixSDK", targets: ["WinixSDK"])],
    targets: [
        .systemLibrary(name: "CSQLite", path: "ios/Sources/CSQLite"),
        .target(name: "WinixSDK", dependencies: ["CSQLite"], path: "ios/Sources/WinixSDK", resources: [.process("PrivacyInfo.xcprivacy")]),
    ],
    swiftLanguageVersions: [.v5]
)
