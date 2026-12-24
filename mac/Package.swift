// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "PhoneMirror",
    platforms: [.macOS(.v14)],
    targets: [
        .executableTarget(
            name: "PhoneMirror",
            exclude: ["Audio/README.md"],
            swiftSettings: [
                .swiftLanguageMode(.v5)
            ]
        ),
        .testTarget(
            name: "PhoneMirrorTests",
            dependencies: ["PhoneMirror"],
            path: "Tests",
            exclude: ["README.md"],
            swiftSettings: [.swiftLanguageMode(.v5)]
        )
    ]
)
