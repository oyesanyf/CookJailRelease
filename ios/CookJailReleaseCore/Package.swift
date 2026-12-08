// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "CookJailReleaseCore",
    platforms: [
        .iOS(.v16),
        .macOS(.v13)
    ],
    products: [
        .library(
            name: "CookJailReleaseCore",
            targets: ["CookJailReleaseCore"]
        )
    ],
    targets: [
        .target(
            name: "CookJailReleaseCore",
            path: "Sources/CookJailReleaseCore"
        ),
        .testTarget(
            name: "CookJailReleaseCoreTests",
            dependencies: ["CookJailReleaseCore"],
            path: "Tests/CookJailReleaseCoreTests"
        )
    ]
)
