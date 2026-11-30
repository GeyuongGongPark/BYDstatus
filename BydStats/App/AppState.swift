import Foundation
import Observation
import SwiftData
@preconcurrency import ActivityKit

@MainActor
@Observable
final class AppState {

    // MARK: - 로그인 상태

    var isLoggedIn = false
    var isLoggingIn = false
    var loginError: String?

    // MARK: - 데모 모드

    var isDemoMode = false

    func enterDemoMode() {
        isDemoMode = true
        isLoggedIn = true
        selectedVin = "DEMO"
        currentStatus = .demo
    }

    func exitDemoMode() {
        isDemoMode = false
        isLoggedIn = false
        selectedVin = nil
        currentStatus = nil
        stopPolling()
    }

    // MARK: - 차량

    var vehicles: [VehicleListItem] = []
    var selectedVin: String?

    // MARK: - 서비스

    private(set) var service: BydVehicleService?

    // MARK: - 폴링

    var currentStatus: VehicleStatus?
    var isPolling = false
    var pollError: String?

    private var pollingTask: Task<Void, Never>?
    private var sessionDetector: SessionDetector?
    private var liveActivity: Activity<BydLiveActivityAttributes>?
    private var socZeroCount = 0

    // MARK: - Keychain 키

    private enum Keys {
        static let userId       = "byd.userId"
        static let signToken    = "byd.signToken"
        static let encryToken   = "byd.encryToken"
        static let username     = "byd.username"
        static let password     = "byd.password"
        static let vin          = "byd.vin"
        static let region       = "byd.region"
        static let isGuestAccount = "byd.isGuestAccount"
    }

    // MARK: - Init

    init() {
        // 앱 재시작 시 시스템에 살아있는 Activity 복원
        liveActivity = Activity<BydLiveActivityAttributes>.activities.first
        restoreSession()
    }

    // MARK: - 세션 복원

    private func restoreSession() {
        let region = KeychainHelper.load(forKey: Keys.region) ?? "KR"
        guard let svc = try? BydVehicleService(config: BydConfig.fromRegion(region)),
              let uid   = KeychainHelper.load(forKey: Keys.userId),
              let sign  = KeychainHelper.load(forKey: Keys.signToken),
              let encry = KeychainHelper.load(forKey: Keys.encryToken),
              !uid.isEmpty, !sign.isEmpty else { return }

        let username = KeychainHelper.load(forKey: Keys.username) ?? ""
        let password = KeychainHelper.load(forKey: Keys.password) ?? ""

        let wasGuest = UserDefaults.standard.bool(forKey: Keys.isGuestAccount)
        Task {
            await svc.restoreSession(userId: uid, signToken: sign, encryToken: encry,
                                     isGuestAccount: wasGuest)
            await svc.setCredentials(username: username, password: password)
        }

        service = svc
        selectedVin = KeychainHelper.load(forKey: Keys.vin)
        isLoggedIn = true
    }

    // MARK: - 로그인

    func login(username: String, password: String, region: String) async {
        isLoggingIn = true
        loginError = nil

        do {
            let svc = try BydVehicleService(config: BydConfig.fromRegion(region))
            await svc.setCredentials(username: username, password: password)
            _ = try await svc.login(username: username, password: password)

            // 로그인 성공 — 발급된 토큰을 Keychain에 저장
            if let uid   = await svc.userId,
               let sign  = await svc.signToken,
               let encry = await svc.encryToken {
                KeychainHelper.save(uid,   forKey: Keys.userId)
                KeychainHelper.save(sign,  forKey: Keys.signToken)
                KeychainHelper.save(encry, forKey: Keys.encryToken)
            }
            KeychainHelper.save(username, forKey: Keys.username)
            KeychainHelper.save(password, forKey: Keys.password)
            KeychainHelper.save(region,   forKey: Keys.region)

            service = svc
            isLoggedIn = true

            // 차량 목록 조회 (isGuestAccount 자동 감지)
            vehicles = try await svc.fetchVehicleList()
            // 게스트 계정 여부 저장 — 앱 재시작 시 복원에 사용
            UserDefaults.standard.set(await svc.isGuestAccount, forKey: Keys.isGuestAccount)

            // 차량이 1대면 자동 선택
            if selectedVin == nil, let first = vehicles.first {
                selectVin(first.vin)
            }

        } catch {
            loginError = error.localizedDescription
        }

        isLoggingIn = false
    }

    // MARK: - 차량 선택

    func selectVin(_ vin: String) {
        // VIN 변경 시 기존 폴링 중단 (startPolling 중복 방지 guard 우회)
        stopPolling()
        selectedVin = vin
        KeychainHelper.save(vin, forKey: Keys.vin)
    }

    // MARK: - 로그아웃

    func logout() {
        stopPolling()
        service = nil
        isLoggedIn = false
        vehicles = []
        selectedVin = nil
        loginError = nil
        currentStatus = nil

        KeychainHelper.delete(forKey: Keys.userId)
        KeychainHelper.delete(forKey: Keys.signToken)
        KeychainHelper.delete(forKey: Keys.encryToken)
        KeychainHelper.delete(forKey: Keys.username)
        KeychainHelper.delete(forKey: Keys.password)
        KeychainHelper.delete(forKey: Keys.vin)
        UserDefaults.standard.removeObject(forKey: Keys.isGuestAccount)
    }

    // MARK: - 폴링

    func startPolling(modelContext: ModelContext, pollingInterval: Int = 5,
                      getRateAt: @escaping (Date) -> Double,
                      batteryCapacityKwh: Double, gpsEnabled: Bool = true) {
        guard let svc = service, let vin = selectedVin else { return }
        // 이미 폴링 중이면 중복 시작 방지 (앱 foreground 복귀 시 재호출 대응)
        guard pollingTask == nil else { return }

        // 포그라운드 폴링 시작 시 BGAppRefreshTask도 함께 스케줄링 (최초 등록 보장)
        BackgroundTaskManager.scheduleNextRefresh()

        // SessionDetector는 세션 컨텍스트 유지를 위해 재사용
        if sessionDetector == nil {
            sessionDetector = SessionDetector(modelContext: modelContext,
                                              getRateAt: getRateAt,
                                              batteryCapacityKwh: batteryCapacityKwh,
                                              gpsEnabled: gpsEnabled)
        }
        pollingTask = Task {
            defer { pollingTask = nil }
            // 세션 복원 경로에서 isGuestAccount가 아직 false일 수 있으므로
            // 첫 폴링 전에 fetchVehicleList로 확정 후 UserDefaults에 저장
            if await !svc.isGuestAccount {
                if let vList = try? await svc.fetchVehicleList() {
                    vehicles = vList
                    UserDefaults.standard.set(await svc.isGuestAccount, forKey: Keys.isGuestAccount)
                }
            }
            // 시작 즉시 1회 폴링
            await doPoll(service: svc, vin: vin, modelContext: modelContext)
            while !Task.isCancelled {
                let interval = adaptiveInterval(defaultMinutes: pollingInterval)
                try? await Task.sleep(for: .seconds(interval))
                guard !Task.isCancelled else { break }
                await doPoll(service: svc, vin: vin, modelContext: modelContext)
            }
        }
    }

    private func adaptiveInterval(defaultMinutes: Int) -> TimeInterval {
        guard let status = currentStatus else { return TimeInterval(defaultMinutes * 60) }
        if status.isDriving  { return 60  }  // 주행 중: 1분
        if status.isCharging { return 120 }  // 충전 중: 2분
        return TimeInterval(defaultMinutes * 60)
    }

    func stopPolling() {
        pollingTask?.cancel()
        pollingTask = nil
        sessionDetector = nil
        isPolling = false
    }

    func pollNow(modelContext: ModelContext) async {
        guard let svc = service, let vin = selectedVin else { return }
        await doPoll(service: svc, vin: vin, modelContext: modelContext)
    }

    private func doPoll(service: BydVehicleService, vin: String, modelContext: ModelContext) async {
        guard !isPolling else { return }  // 재진입 방지 — 동시 doPoll로 인한 세션 중복 생성 방어
        isPolling = true
        defer { isPolling = false }
        do {
            var status = try await service.fetchVehicleStatus(vin: vin)
            // 주행 중이거나 직전 폴링에서 주행 중이었을 때 totalMileage == 0이면
            // Energy API의 lifetimeMileageKm으로 ODO 보완
            let wasOrIsDriving = (currentStatus?.isDriving ?? false) || status.isDriving
            if wasOrIsDriving && status.totalMileage == 0 {
                if let energy = try? await service.fetchEnergyConsumption(vin: vin),
                   energy.lifetimeMileageKm > 0 {
                    status.totalMileage = energy.lifetimeMileageKm
                }
            }

            // soc=0은 API 미준비로 간주 — Live Activity 포함 UI 반영 및 세션 기록 건너뜀
            guard status.batteryPercentage > 0 else {
                socZeroCount += 1
                if socZeroCount >= 3 {
                    pollError = "차량이 응답하지 않습니다. 절전 모드이거나 통신 상태가 좋지 않을 수 있습니다."
                }
                return
            }
            socZeroCount = 0

            // 회생제동 보정: withChargingResolved 이전에 isDriving 재판정
            status = status.withDrivingResolved(previous: currentStatus)

            // 주차 중: chargingState API로 gl=0 완속 충전 보완
            var apiIsCharging: Bool? = nil
            if !status.isDriving {
                apiIsCharging = try? await service.fetchChargingStatus(vin: vin).isCharging
            }
            status = status.withChargingResolved(previous: currentStatus, apiIsCharging: apiIsCharging)

            // Live Activity 상태 관리
            await updateLiveActivity(prev: currentStatus, next: status)

            currentStatus = status
            pollError = nil
            UserDefaults.standard.set(Date(), forKey: "lastForegroundPollDate")
            sessionDetector?.process(status: status, at: Date())
            try? modelContext.save()
            saveWidgetSnapshot(status: status, modelContext: modelContext)
        } catch {
            pollError = error.localizedDescription
        }
    }

    // MARK: - Live Activity

    private func liveActivityState(from status: VehicleStatus) -> BydLiveActivityAttributes.ContentState {
        BydLiveActivityAttributes.ContentState(
            batteryPercent: status.batteryPercentage,
            instantPowerKw: abs(status.instantPowerKw),
            drivingRangeKm: status.drivingRange
        )
    }

    private func updateLiveActivity(prev: VehicleStatus?, next: VehicleStatus) async {
        let wasCharging = prev?.isCharging ?? false
        let wasDriving  = prev?.isDriving  ?? false
        let nowCharging = next.isCharging
        let nowDriving  = next.isDriving
        let state = liveActivityState(from: next)

        // 주행 시작
        if !wasDriving && nowDriving {
            await endLiveActivity()
            try? await Task.sleep(for: .milliseconds(300))
            await startLiveActivity(type: .driving, startSoc: next.batteryPercentage, state: state)
        }
        // 충전 시작
        else if !wasCharging && nowCharging {
            await endLiveActivity()
            try? await Task.sleep(for: .milliseconds(300))
            await startLiveActivity(type: .charging, startSoc: next.batteryPercentage, state: state)
        }
        // 세션 진행 중 — 업데이트
        else if (nowDriving || nowCharging) && liveActivity != nil {
            await liveActivity?.update(.init(state: state, staleDate: nil))
        }
        // 주행/충전 종료
        else if (!nowDriving && !nowCharging) && (wasDriving || wasCharging) {
            await endLiveActivity()
        }
    }

    private func startLiveActivity(type: BydLiveActivityAttributes.SessionType,
                                   startSoc: Int,
                                   state: BydLiveActivityAttributes.ContentState) async {
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { return }
        let attrs = BydLiveActivityAttributes(
            sessionType: type,
            startSoc: startSoc,
            sessionStartDate: Date()
        )
        do {
            liveActivity = try Activity.request(
                attributes: attrs,
                content: .init(state: state, staleDate: nil),
                pushType: nil
            )
        } catch {
            print("[LiveActivity] start failed: \(error)")
        }
    }

    private func endLiveActivity() async {
        guard let activity = liveActivity else { return }
        await activity.end(.init(state: activity.content.state, staleDate: nil),
                           dismissalPolicy: .default)
        liveActivity = nil
    }

    private func saveWidgetSnapshot(status: VehicleStatus, modelContext: ModelContext) {
        // 이번 달 충전 비용 합산
        let cal = Calendar.current
        let descriptor = FetchDescriptor<ChargingSession>()
        let allSessions = (try? modelContext.fetch(descriptor)) ?? []
        let monthCost = allSessions
            .filter { cal.isDate($0.startTime, equalTo: Date(), toGranularity: .month) }
            .reduce(0) { $0 + $1.estimatedCostKrw }

        let snapshot = WidgetSnapshot(
            batteryPercent:  status.batteryPercentage,
            isCharging:      status.isCharging,
            isDriving:       status.isDriving,
            drivingRangeKm:  status.drivingRange,
            instantPowerKw:  status.instantPowerKw,
            monthCostKrw:    monthCost,
            lastUpdated:     Date()
        )
        WidgetDataStore.save(snapshot)
    }
}
