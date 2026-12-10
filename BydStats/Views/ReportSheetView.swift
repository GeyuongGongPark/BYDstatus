import SwiftUI

private let portalURL = "https://geyuonggongpark-production.up.railway.app/api/reports"

private let carOptions = ["BYD Atto 3", "BYD Seal", "BYD Dolphin", "BYD Sealion 7", "기타"]

/// 서버가 요청 본문을 5MiB로 제한하고 초과하면 413을 돌려준다.
/// 첨부 로그는 이 크기까지만 잘라 base64(약 2MB)로 보내 한도를 넘지 않게 한다.
private let maxAttachedLogBytes = 1_500_000

/// 제보에 첨부할 로그 파일 조각.
private struct LogAttachment: Sendable {
    let dataURL: String
    /// 원본이 커서 최신 구간만 잘라 첨부했는지 여부.
    let wasTruncated: Bool
    let totalBytes: Int
    let attachedBytes: Int
}

struct ReportSheetView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(LogManager.self) private var logManager

    @State private var title = ""
    @State private var car = ""
    @State private var bodyText = ""
    @State private var isSubmitting = false
    @State private var submitError: String?
    @State private var alertTitle = ""
    @State private var alertMessage = ""
    @State private var isAlertPresented = false
    @State private var closesOnConfirm = false

    private let appVersion: String = {
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""
        let b = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? ""
        return "\(v) (\(b))"
    }()

    var body: some View {
        NavigationStack {
            Form {
                // 제출 실패/입력 누락 안내를 Form 맨 아래가 아니라 맨 위에 고정해 바로 보이게 한다.
                if let error = submitError {
                    Section {
                        Label(error, systemImage: "exclamationmark.triangle.fill")
                            .font(.callout)
                            .foregroundStyle(.red)
                    }
                }

                Section("제보 정보") {
                    TextField("제목 (필수)", text: $title)

                    Picker("차종 (필수)", selection: $car) {
                        Text("선택하세요").tag("")
                        ForEach(carOptions, id: \.self) { option in
                            Text(option).tag(option)
                        }
                    }
                }

                Section {
                    TextEditor(text: $bodyText)
                        .frame(minHeight: 120)
                        .font(.system(size: 13))
                } header: {
                    Text("본문")
                } footer: {
                    Text("최근 로그가 자동으로 첨부됩니다. (최대 1.5MB, 넘으면 최신 로그만 전송)")
                        .font(.caption)
                }
            }
            .navigationTitle("버그 제보")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("취소") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button {
                        Task { await submit() }
                    } label: {
                        if isSubmitting {
                            ProgressView().scaleEffect(0.8)
                        } else {
                            Text("제출")
                        }
                    }
                    // 입력값이 비었을 때 버튼만 말없이 비활성화하지 않는다.
                    // 누르면 무엇이 빠졌는지 alert로 알려주고, 전송 중일 때만 막는다.
                    .disabled(isSubmitting)
                }
            }
            .onAppear { prefillBody() }
        }
        .interactiveDismissDisabled(isSubmitting)
        .alert(alertTitle, isPresented: $isAlertPresented) {
            Button("확인") {
                if closesOnConfirm { dismiss() }
            }
        } message: {
            Text(alertMessage)
        }
    }

    private func prefillBody() {
        let recentLogs = logManager.entries.suffix(80)
            .map(\.formatted)
            .joined(separator: "\n")
        bodyText = "앱 버전: \(appVersion)\n플랫폼: iOS\n\n--- 최근 로그 ---\n\(recentLogs)"
    }

    private func showAlert(_ title: String, _ message: String, closesOnConfirm: Bool = false) {
        alertTitle = title
        alertMessage = message
        self.closesOnConfirm = closesOnConfirm
        isAlertPresented = true
    }

    /// 실패/입력 누락을 상단 배너와 alert로 동시에 보여 준다.
    private func fail(_ message: String, title: String = "제출 실패") {
        submitError = message
        showAlert(title, message)
    }

    private func submit() async {
        guard !isSubmitting else { return }

        let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedTitle.isEmpty else {
            return fail("제목을 입력해 주세요.", title: "입력 확인")
        }
        guard !car.isEmpty else {
            return fail("차종을 선택해 주세요.", title: "입력 확인")
        }

        isSubmitting = true
        submitError = nil
        defer { isSubmitting = false }

        // 파일 읽기와 base64 인코딩은 백그라운드에서 처리한다.
        let attachment = await Self.loadLogAttachment()

        var reportBody = bodyText.trimmingCharacters(in: .whitespacesAndNewlines)
        if reportBody.isEmpty { reportBody = "-" }
        if let attachment, attachment.wasTruncated {
            reportBody += "\n\n[첨부 로그] bydstats.log 전체 \(Self.sizeText(attachment.totalBytes)) 중 최근 \(Self.sizeText(attachment.attachedBytes))만 첨부했습니다."
        }

        var payload: [String: Any] = [
            "title":    trimmedTitle,
            "app":      "BYD Status",
            "platform": "iOS",
            "car":      car,
            "body":     reportBody,
        ]
        if let attachment {
            payload["file_name"] = "bydstats.log"
            payload["file_type"] = "text/plain"
            payload["file_data"] = attachment.dataURL
        }

        guard let url = URL(string: portalURL) else {
            return fail("서버 주소가 올바르지 않습니다.")
        }

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.timeoutInterval = 60

        do {
            req.httpBody = try JSONSerialization.data(withJSONObject: payload)
        } catch {
            return fail("제보 내용을 전송 형식으로 만들지 못했습니다. (\(error.localizedDescription))")
        }

        do {
            let (data, response) = try await URLSession.shared.data(for: req)
            guard let http = response as? HTTPURLResponse else {
                return fail("제출 결과를 확인하지 못했습니다. 잠시 후 다시 시도해 주세요.")
            }
            // 서버는 201(생성)을 돌려주지만 200도 성공으로 처리한다.
            if http.statusCode == 200 || http.statusCode == 201 {
                submitError = nil
                showAlert("제보 완료", "제보해 주셔서 감사합니다!", closesOnConfirm: true)
                return
            }
            if http.statusCode == 413 {
                return fail("첨부한 로그가 서버 허용 크기를 넘었습니다. (HTTP 413) 잠시 후 다시 제출해 주세요.")
            }
            if let serverMessage = Self.serverErrorMessage(from: data) {
                fail("제출에 실패했습니다. (HTTP \(http.statusCode))\n\(serverMessage)")
            } else {
                fail("제출에 실패했습니다. (HTTP \(http.statusCode))")
            }
        } catch {
            fail("네트워크 오류: \(error.localizedDescription)")
        }
    }

    // MARK: - 로그 첨부

    /// 최신 로그만 최대 `maxAttachedLogBytes`까지 읽어 data URL로 만든다.
    private static func loadLogAttachment() async -> LogAttachment? {
        await Task.detached(priority: .userInitiated) { () -> LogAttachment? in
            let url = LogManager.logFileURL
            guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
                  let total = (attrs[.size] as? NSNumber)?.intValue, total > 0,
                  let handle = try? FileHandle(forReadingFrom: url) else { return nil }
            defer { try? handle.close() }

            let readBytes = min(total, maxAttachedLogBytes)
            do {
                try handle.seek(toOffset: UInt64(total - readBytes))
                guard var data = try handle.readToEnd(), !data.isEmpty else { return nil }
                let truncated = readBytes < total
                if truncated, let newline = data.firstIndex(of: UInt8(ascii: "\n")) {
                    // 잘린 첫 줄은 버리고 온전한 줄부터 첨부한다.
                    let afterNewline = data.index(after: newline)
                    if afterNewline < data.endIndex {
                        data = Data(data[afterNewline...])
                    }
                }
                guard !data.isEmpty else { return nil }
                return LogAttachment(
                    dataURL: "data:text/plain;base64," + data.base64EncodedString(),
                    wasTruncated: truncated,
                    totalBytes: total,
                    attachedBytes: data.count
                )
            } catch {
                return nil
            }
        }.value
    }

    /// 서버가 돌려준 JSON의 error/message를 꺼낸다. JSON이 아니면 짧은 평문만 사용한다.
    private static func serverErrorMessage(from data: Data) -> String? {
        guard !data.isEmpty else { return nil }
        if let object = try? JSONSerialization.jsonObject(with: data),
           let dict = object as? [String: Any] {
            for key in ["error", "message", "detail"] {
                if let text = dict[key] as? String, !text.isEmpty { return text }
                if let nested = dict[key] as? [String: Any],
                   let text = nested["message"] as? String, !text.isEmpty { return text }
            }
        }
        let plain = String(decoding: data, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
        return plain.isEmpty || plain.count > 300 ? nil : plain
    }

    private static func sizeText(_ bytes: Int) -> String {
        if bytes >= 1_048_576 {
            return String(format: "%.1fMB", Double(bytes) / 1_048_576)
        }
        return String(format: "%.0fKB", Double(bytes) / 1024)
    }
}
