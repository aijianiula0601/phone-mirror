// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "PhoneMirror",
    platforms: [.macOS(.v14)],
    targets: [
        .executableTarget(
            name: "PhoneMirror",
            swiftSettings: [
                .swiftLanguageMode(.v5)
            ]
        )
    ]
)
