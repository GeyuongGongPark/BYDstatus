import Foundation

struct LogEntry: Identifiable, Sendable {
    let id = UUID()
    let timestamp: Date
    let tag: String
    let message: String

    private static let formatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "MM-dd HH:mm:ss.SSS"
        return f
    }()

    var formatted: String {
        "[\(Self.formatter.string(from: timestamp))] [\(Self.tag)] \(message)"
    }
}

/// 로그 파일 쓰기와 로테이션만 전담하는 쓰기기.
///
/// MainActor에서 호출되지만 실제 파일 I/O는 전용 직렬 큐에서 순서대로 처리한다.
/// (기존에는 로그 한 줄마다 `Task.detached`가 생겨 서로 경합했고, 쓰기 순서가 뒤바뀌거나
///  같은 파일에 동시에 seek/write 하면서 라인이 유실될 수 있었다.)
/// `cachedSize` 같은 가변 상태는 이 큐 안에서만 읽고 쓴다.
private final class LogFileWriter: @unchecked Sendable {
    static let shared = LogFileWriter()

    /// 파일이 이 크기를 넘으면 로테이션한다.
    private static let maxBytes = 512 * 1024
    /// 로테이션 후 남길 최신 로그 크기.
    private static let keepBytes = 256 * 1024

    private let queue = DispatchQueue(label: "com.ggpark.BydStats.log-writer", qos: .utility)

    /// 마지막으로 확인한 파일 크기 캐시. 큐 안에서만 접근한다.
    private var cachedSize: Int?

    private init() {}

    /// 로그 한 줄을 파일 끝에 덧붙인다. 호출한 쪽은 기다리지 않는다.
    func append(_ line: String, to url: URL) {
        guard let data = line.data(using: .utf8) else { return }
        queue.async { [self] in
            write(data, to: url)
        }
    }

    /// 로그 파일을 지운다. 진행 중인 쓰기 뒤에 순서대로 실행된다.
    func removeFile(at url: URL) {
        queue.async { [self] in
            try? FileManager.default.removeItem(at: url)
            cachedSize = nil
        }
    }

    // MARK: - 큐 안에서만 호출

    private func write(_ data: Data, to url: URL) {
        var size = cachedSize ?? Self.fileSize(of: url) ?? 0

        if size + data.count > Self.maxBytes {
            size = rotate(url)
        }

        guard FileManager.default.fileExists(atPath: url.path) else {
            if (try? data.write(to: url, options: .atomic)) != nil {
                cachedSize = data.count
            }
            return
        }

        guard let handle = try? FileHandle(forWritingTo: url) else { return }
        defer { try? handle.close() }
        do {
            try handle.seekToEnd()
            try handle.write(contentsOf: data)
            cachedSize = size + data.count
        } catch {
            // 다음 기록에서 실제 크기를 다시 읽도록 캐시를 비운다.
            cachedSize = nil
        }
    }

    /// 최신 `keepBytes`만 남기고 파일을 다시 쓴다. 남은 크기를 반환한다.
    @discardableResult
    private func rotate(_ url: URL) -> Int {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return 0 }
        var kept: Data?
        do {
            let total = Int(try handle.seekToEnd())
            let keep = min(Self.keepBytes, total)
            try handle.seek(toOffset: UInt64(total - keep))
            if var tail = try handle.readToEnd(), !tail.isEmpty {
                // 잘린 첫 줄은 온전하지 않으므로 버려서 로그가 줄 경계에서 다시 시작하게 한다.
                if keep < total, let newline = tail.firstIndex(of: UInt8(ascii: "\n")) {
                    let afterNewline = tail.index(after: newline)
                    if afterNewline < tail.endIndex {
                        tail = Data(tail[afterNewline...])
                    }
                }
                kept = tail
            }
        } catch {
            kept = nil
        }
        try? handle.close()

        guard let kept else { return Self.fileSize(of: url) ?? 0 }

        let marker = "[Log] rotated: kept the last \(Self.keepBytes / 1024)KB (limit \(Self.maxBytes / 1024)KB)\n"
        var rotated = Data(marker.utf8)
        rotated.append(kept)
        guard (try? rotated.write(to: url, options: .atomic)) != nil else {
            return Self.fileSize(of: url) ?? 0
        }
        return rotated.count
    }

    private static func fileSize(of url: URL) -> Int? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path) else { return nil }
        return (attrs[.size] as? NSNumber)?.intValue
    }
}

@MainActor
@Observable
final class LogManager {
    static let shared = LogManager()

    nonisolated(unsafe) static let logFileURL: URL = {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("bydstats.log")
    }()

    private(set) var entries: [LogEntry] = []

    private init() {}

    /// SessionDetector 등 non-MainActor 컨텍스트에서 호출할 때 사용
    nonisolated static func log(_ message: String, tag: String = "App") {
        Task { @MainActor in
            LogManager.shared.add(message, tag: tag)
        }
    }

    func add(_ message: String, tag: String = "App") {
        let entry = LogEntry(timestamp: Date(), tag: tag, message: message)
        entries.append(entry)
        if entries.count > 500 { entries.removeFirst(entries.count - 500) }
        LogFileWriter.shared.append(entry.formatted + "\n", to: Self.logFileURL)
    }

    func clear() {
        entries.removeAll()
        LogFileWriter.shared.removeFile(at: Self.logFileURL)
    }
}
