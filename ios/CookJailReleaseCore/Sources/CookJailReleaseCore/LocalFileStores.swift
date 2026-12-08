import Foundation

public protocol ObservationPersistence: Sendable {
    func loadObservations() -> [String: ObservationRecord]
    func saveObservations(_ records: [String: ObservationRecord])
    func loadQueueHistory() -> [QueueSample]
    func saveQueueHistory(_ samples: [QueueSample])
    func loadCachedSnapshot() -> QueueSnapshot?
    func saveCachedSnapshot(_ snapshot: QueueSnapshot)
}

public final class InMemoryObservationPersistence: ObservationPersistence, @unchecked Sendable {
    private let lock = NSLock()
    private var observations: [String: ObservationRecord] = [:]
    private var queueHistory: [QueueSample] = []
    private var cachedSnapshot: QueueSnapshot?

    public init() {}

    public func loadObservations() -> [String: ObservationRecord] {
        lock.withLock { observations }
    }

    public func saveObservations(_ records: [String: ObservationRecord]) {
        lock.withLock { observations = records }
    }

    public func loadQueueHistory() -> [QueueSample] {
        lock.withLock { queueHistory }
    }

    public func saveQueueHistory(_ samples: [QueueSample]) {
        lock.withLock { queueHistory = samples }
    }

    public func loadCachedSnapshot() -> QueueSnapshot? {
        lock.withLock { cachedSnapshot }
    }

    public func saveCachedSnapshot(_ snapshot: QueueSnapshot) {
        lock.withLock { cachedSnapshot = snapshot }
    }
}

public final class LocalFileStore: ObservationPersistence, @unchecked Sendable {
    private let baseDir: URL
    private let lock = NSLock()
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    public init(baseDir: URL) {
        self.baseDir = baseDir
        try? FileManager.default.createDirectory(at: baseDir, withIntermediateDirectories: true)
    }

    public static func defaultAppDirectory() -> URL {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return appSupport.appendingPathComponent("CookJailRelease", isDirectory: true)
    }

    public func loadObservations() -> [String: ObservationRecord] {
        readJson(fileName: "observations.json") ?? [:]
    }

    public func saveObservations(_ records: [String: ObservationRecord]) {
        writeJson(records, fileName: "observations.json")
    }

    public func loadQueueHistory() -> [QueueSample] {
        readJson(fileName: "queue_history.json") ?? []
    }

    public func saveQueueHistory(_ samples: [QueueSample]) {
        writeJson(samples, fileName: "queue_history.json")
    }

    public func loadCachedSnapshot() -> QueueSnapshot? {
        guard var snap: QueueSnapshot = readJson(fileName: "last_snapshot.json") else {
            return nil
        }
        snap.isFromOfflineCache = true
        return snap
    }

    public func saveCachedSnapshot(_ snapshot: QueueSnapshot) {
        writeJson(snapshot, fileName: "last_snapshot.json")
    }

    public func loadWatchlist() -> [WatchlistEntry] {
        readJson(fileName: "watchlist.json") ?? []
    }

    public func saveWatchlist(_ entries: [WatchlistEntry]) {
        writeJson(entries, fileName: "watchlist.json")
    }

    public func loadPreferences() -> AppPreferences {
        readJson(fileName: "preferences.json") ?? AppPreferences()
    }

    public func savePreferences(_ prefs: AppPreferences) {
        writeJson(prefs, fileName: "preferences.json")
    }

    private func readJson<T: Decodable>(fileName: String) -> T? {
        lock.withLock {
            let url = baseDir.appendingPathComponent(fileName)
            guard let data = try? Data(contentsOf: url) else { return nil }
            return try? decoder.decode(T.self, from: data)
        }
    }

    private func writeJson<T: Encodable>(_ value: T, fileName: String) {
        lock.withLock {
            let url = baseDir.appendingPathComponent(fileName)
            guard let data = try? encoder.encode(value) else { return }
            try? FileManager.default.createDirectory(at: baseDir, withIntermediateDirectories: true)
            try? data.write(to: url, options: [.atomic])
        }
    }
}
