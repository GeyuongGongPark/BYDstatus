import Foundation
import BackgroundTasks
import SwiftData
@preconcurrency import ActivityKit

enum BackgroundTaskManager {
    static let taskIdentifier = "com.ggpark.BydStats.refresh"

    static func scheduleNextRefresh() {
        let request = BGAppRefreshTaskRequest(identifier: taskIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    /// BydStatsApp의 `.backgroundTask(.appRefresh(...))` modifier에서 호출
    static func handleRefresh(modelContainer: ModelContainer) async {
        scheduleNextRefresh()

        // FG 폴링이 최근 10분 이내면 BG 폴링 전체 skip — API 2중 호출 및 세션 중복 방지
        let lastFg = UserDefaults.standard.object(forKey: "lastForegroundPollDate") as? Date
        if let lastFg, Date().timeIntervalSince(lastFg) < 10 * 60 { return }

        guard let region     = KeychainHelper.load(forKey: "byd.region"),
              let userId     = KeychainHelper.load(forKey: "byd.userId"),
              let signToken  = KeychainHelper.load(forKey: "byd.signToken"),
              let encryToken = KeychainHelper.load(forKey: "byd.encryToken"),
              let vin        = KeychainHelper.load(forKey: "byd.vin"),
              let username   = KeychainHelper.load(forKey: "byd.username"),
              let password   = KeychainHelper.load(forKey: "byd.password") else { return }

        guard let svc = try? BydVehicleService(config: BydConfig.fromRegion(region)) else { return }
        let wasGuest = UserDefaults.standard.bool(forKey: "byd.isGuestAccount")
        await svc.restoreSession(userId: userId, signToken: signToken, encryToken: encryToken,
                                 isGuestAccount: wasGuest)
        await svc.setCredentials(username: username, password: password)

        // UserDefaults에서 설정 읽기
        let defaults = UserDefaults.standard
        let ratePlanId  = defaults.string(forKey: "ratePlanId") ?? "kepco_low"
        let customRate  = defaults.double(forKey: "electricityRate").nonZero ?? 180.0
        let modelRaw    = defaults.string(forKey: "vehicleModel") ?? VehicleModel.atto3.rawValue
        let capacity    = VehicleModel(rawValue: modelRaw)?.batteryCapacityKwh ?? 60.48
        let plan        = ratePlan(id: ratePlanId, customRate: customRate)

        // SwiftData context를 먼저 생성 (DataPoint 조회에도 사용)
        let context = ModelContext(modelContainer)

        guard var status = try? await svc.fetchVehicleStatus(vin: vin) else { return }
        guard status.batteryPercentage > 0 else { return }

        // totalMileage == 0 보완
        if status.totalMileage == 0,
           let energy = try? await svc.fetchEnergyConsumption(vin: vin),
           energy.lifetimeMileageKm > 0 {
            status.totalMileage = energy.lifetimeMileageKm
        }

        // 주차 중: 직전 DataPoint의 SOC·충전상태로 gl=0 완속 충전 보완
        // API 추가 호출 없이 SOC delta + 이전 충전 플래그로 판단
        if !status.isDriving {
            var descriptor = FetchDescriptor<DataPoint>(
                sortBy: [SortDescriptor(\.timestamp, order: .reverse)]
            )
            descriptor.fetchLimit = 1
            if let last = try? context.fetch(descriptor).first {
                var prev = VehicleStatus()
                prev.batteryPercentage = last.batteryPercent
                prev.resolvedCharging = last.isCharging
                status = status.withChargingResolved(previous: prev, apiIsCharging: nil)
            }
        }
        // 포그라운드 폴링이 최근 5분 이내에 실행됐으면 세션 처리 skip
        // (두 SessionDetector 인스턴스가 동시에 세션을 기록하는 중복 방지)
        let lastFg = UserDefaults.standard.object(forKey: "lastForegroundPollDate") as? Date
        // 10분으로 완화: iOS background에서 pollingTask sleep이 suspend되면
        // 충전 중 2분 간격임에도 실제 경과 시간이 7분+이 될 수 있음.
        // 5분 기준이면 BGAppRefreshTask가 중복 실행돼 API 이중 호출 → timeout.
        let skipSession = lastFg.map { Date().timeIntervalSince($0) < 10 * 60 } ?? false

        if !skipSession {
            let detector = SessionDetector(
                modelContext: context,
                getRateAt: { date in plan.rate(at: date) },
                batteryCapacityKwh: capacity,
                gpsEnabled: false   // 백그라운드에서 GPS 비활성화
            )
            // fetchVehicleStatus 대기 중 FG 복귀 후 doPoll이 완료됐을 수 있으므로 재확인
            let lastFg2 = UserDefaults.standard.object(forKey: "lastForegroundPollDate") as? Date
            let skipNow = lastFg2.map { Date().timeIntervalSince($0) < 10 * 60 } ?? false
            if !skipNow {
                detector.process(status: status, at: Date())
                try? context.save()
            }
        }

        // 주행/충전이 끝난 경우 Live Activity 종료
        if !status.isDriving && !status.isCharging {
            for activity in Activity<BydLiveActivityAttributes>.activities {
                await activity.end(nil, dismissalPolicy: .immediate)
            }
        }

        // 위젯 스냅샷 업데이트
        let snapshot = WidgetSnapshot(
            batteryPercent: status.batteryPercentage,
            isCharging:     status.isCharging,
            isDriving:      status.isDriving,
            drivingRangeKm: status.drivingRange,
            instantPowerKw: status.instantPowerKw,
            monthCostKrw:   monthChargingCost(context: context),
            lastUpdated:    Date()
        )
        WidgetDataStore.save(snapshot)
    }

    private static func monthChargingCost(context: ModelContext) -> Double {
        let cal = Calendar.current
        let descriptor = FetchDescriptor<ChargingSession>()
        let all = (try? context.fetch(descriptor)) ?? []
        return all
            .filter { cal.isDate($0.startTime, equalTo: Date(), toGranularity: .month) }
            .reduce(0) { $0 + $1.estimatedCostKrw }
    }
}

private extension Double {
    var nonZero: Double? { self == 0 ? nil : self }
}
