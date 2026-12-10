import Foundation
import SwiftData

/// 한 프로세스 안에는 SessionDetector가 여러 개 만들어진다.
/// (포그라운드 폴링, BGAppRefreshTask, silent push → BackgroundTaskManager.handleRefresh)
/// 인스턴스마다 activeSession을 따로 들고 있어서, 같은 주행/충전을 두 인스턴스가
/// 각자 "세션 없음"으로 보고 세션을 두 개 만들었다 — 제보 #25/#20/#19.
/// 그래서 "열린 세션 확인 → 생성 → 저장" 구간을 이 락으로 직렬화한다.
private final class SessionCreateLock: @unchecked Sendable {
    static let driving  = SessionCreateLock()
    static let charging = SessionCreateLock()

    private let lock = NSLock()

    func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }
}

final class SessionDetector {
    // 주행은 최대 12시간, 충전은 최대 24시간까지 복원
    // (1시간 기준은 장거리 주행/완속 충전 세션을 BGAppRefreshTask가 force-end하는 버그를 유발)
    private static let maxDrivingDuration: TimeInterval  = 12 * 3600
    private static let maxChargingDuration: TimeInterval = 24 * 3600

    private var activeChargingSession: ChargingSession?
    private var activeDrivingSession: DrivingSession?

    private let modelContext: ModelContext
    private let getRateAt: (Date) -> Double
    private let batteryCapacityKwh: Double
    private let locationTracker: LocationTracker?

    init(modelContext: ModelContext, getRateAt: @escaping (Date) -> Double, batteryCapacityKwh: Double, gpsEnabled: Bool = true) {
        self.modelContext = modelContext
        self.getRateAt = getRateAt
        self.batteryCapacityKwh = batteryCapacityKwh
        self.locationTracker = gpsEnabled ? LocationTracker() : nil
        recoverOrphanSessions()
    }

    /// 앱 재시작 시 endTime == nil인 미완료 세션을 복원하거나 강제 종료
    private func recoverOrphanSessions() {
        let now = Date()

        // 주행 세션 — 가장 최근 세션만 이어서 추적하고, 나머지(중복·만료)는 정리한다.
        // (이전에는 orphan이 여러 개면 마지막 하나만 activeDrivingSession이 되어,
        //  나머지는 endTime == nil인 채로 남아 중복 기록으로 보였다)
        let drivingDesc = FetchDescriptor<DrivingSession>(
            predicate: #Predicate { $0.endTime == nil },
            sortBy: [SortDescriptor(\.startTime, order: .forward)]
        )
        if let orphans = try? modelContext.fetch(drivingDesc) {
            for (index, session) in orphans.enumerated() {
                let isLatest = index == orphans.count - 1
                if isLatest, now.timeIntervalSince(session.startTime) < Self.maxDrivingDuration {
                    activeDrivingSession = session   // 최근 세션: 계속 추적
                    LogManager.log("recover: driving session restored startSoc=\(session.startSoc) elapsed=\(Int(now.timeIntervalSince(session.startTime)/60))min", tag: "SessionDetector")
                } else {
                    closeOrphanDriving(session, now: now)
                }
            }
        }

        // 충전 세션
        let chargingDesc = FetchDescriptor<ChargingSession>(
            predicate: #Predicate { $0.endTime == nil },
            sortBy: [SortDescriptor(\.startTime, order: .forward)]
        )
        if let orphans = try? modelContext.fetch(chargingDesc) {
            for (index, session) in orphans.enumerated() {
                let isLatest = index == orphans.count - 1
                if isLatest, now.timeIntervalSince(session.startTime) < Self.maxChargingDuration {
                    activeChargingSession = session
                    LogManager.log("recover: charging session restored startSoc=\(session.startSoc) elapsed=\(Int(now.timeIntervalSince(session.startTime)/60))min", tag: "SessionDetector")
                } else {
                    closeOrphanCharging(session, now: now)
                }
            }
        }
    }

    /// 미종료 상태로 남은 주행 세션 정리 — 마지막 실제 주행 DataPoint 시각으로 종료
    private func closeOrphanDriving(_ session: DrivingSession, now: Date) {
        var endTime = now
        if let point = lastDrivingPoint(after: session.startTime),
           point.timestamp.timeIntervalSince(session.startTime) > 60 {
            endTime = point.timestamp
            session.endSoc = point.batteryPercent
        }
        session.endTime = endTime
        LogManager.log("recover: driving session force-ended startSoc=\(session.startSoc) elapsed=\(Int(now.timeIntervalSince(session.startTime)/60))min", tag: "SessionDetector")
    }

    /// 미종료 상태로 남은 충전 세션 정리 — 마지막 실제 충전 DataPoint 시각으로 종료
    private func closeOrphanCharging(_ session: ChargingSession, now: Date) {
        var endTime = now
        if let point = lastChargingPoint(after: session.startTime),
           point.timestamp.timeIntervalSince(session.startTime) > 60 {
            endTime = point.timestamp
            session.endSoc = point.batteryPercent
        }
        session.endTime = endTime
        let socDelta = Double(max(0, session.endSoc - session.startSoc))
        session.energyKwh = socDelta * batteryCapacityKwh / 100.0
        session.durationMinutes = Int(endTime.timeIntervalSince(session.startTime) / 60)
        session.estimatedCostKrw = session.energyKwh * getRateAt(session.startTime)
        LogManager.log("recover: charging session force-ended startSoc=\(session.startSoc) endSoc=\(session.endSoc) elapsed=\(Int(now.timeIntervalSince(session.startTime)/60))min", tag: "SessionDetector")
    }

    func process(status: VehicleStatus, at timestamp: Date) {
        // 데이터 포인트 저장
        let point = DataPoint(
            timestamp: timestamp,
            batteryPercent: status.batteryPercentage,
            isCharging: status.isCharging,
            isDriving: status.isDriving,
            chargingPowerKw: status.isCharging ? status.instantPowerKw : nil,
            hvacOn: status.isClimateOn,
            drivingRangeKm: status.drivingRange > 0 ? status.drivingRange : nil
        )
        modelContext.insert(point)

        handleChargingSession(status: status, timestamp: timestamp)
        handleDrivingSession(status: status, timestamp: timestamp)
    }

    private func handleChargingSession(status: VehicleStatus, timestamp: Date) {
        if status.isCharging {
            if activeChargingSession == nil {
                activeChargingSession = beginChargingSession(status: status, timestamp: timestamp)
            }
            activeChargingSession?.endSoc = status.batteryPercentage
        } else if let session = activeChargingSession {
            // 다른 인스턴스가 이미 종료한 세션이면 중복 종료하지 않는다
            guard session.endTime == nil else {
                LogManager.log("charging session already ended by another detector — skip", tag: "SessionDetector")
                activeChargingSession = nil
                return
            }
            // BGAppRefresh 시점이 아닌 마지막 실제 isCharging=true DataPoint의 시간/SOC로 종료
            // (앱 suspended 중 충전이 끝나면 recover 후 현재 시간으로 잘못 기록되는 버그 방지)
            let lastChargingDp = lastChargingPoint(after: session.startTime)
            let hasIntermediateChargePoints = lastChargingDp.map {
                $0.timestamp.timeIntervalSince(session.startTime) > 60
            } ?? false
            let actualEndTime = hasIntermediateChargePoints ? lastChargingDp!.timestamp : timestamp
            let actualEndSoc  = hasIntermediateChargePoints ? lastChargingDp!.batteryPercent : status.batteryPercentage

            session.endTime = actualEndTime
            session.endSoc = actualEndSoc
            let socDelta = Double(max(0, session.endSoc - session.startSoc))
            session.energyKwh = socDelta * batteryCapacityKwh / 100.0
            session.durationMinutes = Int(actualEndTime.timeIntervalSince(session.startTime) / 60)
            // 충전 시작 시간 기준 시간대 요금 적용
            session.estimatedCostKrw = session.energyKwh * getRateAt(session.startTime)
            LogManager.log("charging session ended: startSoc=\(session.startSoc) endSoc=\(session.endSoc) energy=\(String(format: "%.2f", session.energyKwh))kWh duration=\(session.durationMinutes)min actualEnd=\(actualEndTime)", tag: "SessionDetector")
            activeChargingSession = nil
        }
    }

    private func handleDrivingSession(status: VehicleStatus, timestamp: Date) {
        LogManager.log("handleDriving: isDriving=\(status.isDriving) activeSession=\(activeDrivingSession != nil) odo=\(status.totalMileage)", tag: "SessionDetector")
        if status.isDriving {
            if activeDrivingSession == nil {
                activeDrivingSession = beginDrivingSession(status: status, timestamp: timestamp)
                if activeDrivingSession != nil { locationTracker?.startTracking() }
            }
            activeDrivingSession?.endSoc = status.batteryPercentage
        } else if let session = activeDrivingSession {
            // 다른 인스턴스가 이미 종료한 세션이면 중복 종료하지 않는다
            guard session.endTime == nil else {
                LogManager.log("driving session already ended by another detector — skip", tag: "SessionDetector")
                _ = locationTracker?.stopTracking()
                activeDrivingSession = nil
                return
            }

            let gpsDistanceKm = locationTracker?.stopTracking() ?? 0

            // BGAppRefresh 시점이 아닌 마지막 실제 isDriving=true DataPoint의 시간/SOC로 종료
            // (앱 suspended 중 주행이 끝나면 recover 후 현재 시간으로 잘못 기록되는 버그 방지)
            let lastDrivingDp = lastDrivingPoint(after: session.startTime)
            // 중간 DataPoint가 없는 경우(BGAppRefreshTask 미실행 등) lastDrivingDp가
            // 세션 시작 DataPoint 하나뿐 → endSoc=startSoc 오류 방지
            let hasIntermediatePoints = lastDrivingDp.map {
                $0.timestamp.timeIntervalSince(session.startTime) > 60
            } ?? false
            let actualEndTime = hasIntermediatePoints ? lastDrivingDp!.timestamp : timestamp
            let actualEndSoc  = hasIntermediatePoints ? lastDrivingDp!.batteryPercent : status.batteryPercentage

            // duration은 현재 폴링 시각 기준으로 계산 — actualEndTime 기준으로 하면
            // lastDrivingPoint가 startTime과 동일할 때 duration=0이 되어 세션이 삭제됨
            let duration = timestamp.timeIntervalSince(session.startTime)
            LogManager.log("driving ended: durationMs=\(Int(duration * 1000)) gpsKm=\(String(format: "%.2f", gpsDistanceKm)) odo=\(status.totalMileage) actualEnd=\(actualEndTime)", tag: "SessionDetector")

            // 2분 미만이면 의미 없는 세션으로 간주하고 삭제
            guard duration >= 120 else {
                LogManager.log("driving session discarded: too short (\(Int(duration * 1000))ms < 120s)", tag: "SessionDetector")
                modelContext.delete(session)
                activeDrivingSession = nil
                return
            }

            session.endTime = actualEndTime
            session.endSoc  = actualEndSoc

            // SOC 기반 소비 계산
            let socDelta = Double(max(0, session.startSoc - session.endSoc))
            session.energyKwh = socDelta * batteryCapacityKwh / 100.0

            // 1순위: ODO(Energy API) 기반 거리
            if status.totalMileage > 0 { session.endOdometer = status.totalMileage }
            if let startOdo = session.startOdometer,
               let endOdo = session.endOdometer,
               endOdo > startOdo {
                let dist = endOdo - startOdo
                session.distanceKm = dist
                if session.energyKwh > 0 { session.efficiencyKmPerKwh = dist / session.energyKwh }
            }

            // 2순위: GPS 거리 (ODO 없을 때)
            if session.distanceKm == nil && gpsDistanceKm > 0.1 {
                session.distanceKm = gpsDistanceKm
                if session.energyKwh > 0 { session.efficiencyKmPerKwh = gpsDistanceKm / session.energyKwh }
            }

            LogManager.log("driving session ended: startSoc=\(session.startSoc) endSoc=\(session.endSoc) energy=\(String(format: "%.2f", session.energyKwh))kWh dist=\(session.distanceKm.map { String(format: "%.1f", $0) } ?? "nil")km", tag: "SessionDetector")
            activeDrivingSession = nil
        }
    }

    /// 주행 세션 시작. 이미 열려 있는 세션이 있으면 새로 만들지 않고 그 세션을 이어받는다.
    /// (다른 인스턴스가 먼저 만든 세션을 늦게 시작한 인스턴스가 모르고 하나 더 만들던 문제)
    private func beginDrivingSession(status: VehicleStatus, timestamp: Date) -> DrivingSession? {
        SessionCreateLock.driving.withLock { () -> DrivingSession? in
            if let existing = latestOpenDrivingSession() {
                if timestamp.timeIntervalSince(existing.startTime) < Self.maxDrivingDuration {
                    LogManager.log("driving session adopted: startSoc=\(existing.startSoc) start=\(existing.startTime)", tag: "SessionDetector")
                    return existing
                }
                // 12시간 넘게 미종료로 남은 세션은 정리하고 새로 시작
                closeOrphanDriving(existing, now: timestamp)
            }

            let session = DrivingSession(startTime: timestamp, startSoc: status.batteryPercentage)
            if status.totalMileage > 0 { session.startOdometer = status.totalMileage }
            modelContext.insert(session)
            // 다른 SessionDetector의 컨텍스트가 곧바로 볼 수 있도록 시작 즉시 저장
            try? modelContext.save()
            LogManager.log("driving session started: startSoc=\(status.batteryPercentage) odo=\(status.totalMileage)", tag: "SessionDetector")
            return session
        }
    }

    /// 충전 세션 시작. beginDrivingSession과 같은 이유로 열려 있는 세션을 우선 이어받는다.
    private func beginChargingSession(status: VehicleStatus, timestamp: Date) -> ChargingSession? {
        SessionCreateLock.charging.withLock { () -> ChargingSession? in
            if let existing = latestOpenChargingSession() {
                if timestamp.timeIntervalSince(existing.startTime) < Self.maxChargingDuration {
                    LogManager.log("charging session adopted: startSoc=\(existing.startSoc) start=\(existing.startTime)", tag: "SessionDetector")
                    return existing
                }
                closeOrphanCharging(existing, now: timestamp)
            }

            let session = ChargingSession(startTime: timestamp, startSoc: status.batteryPercentage)
            modelContext.insert(session)
            try? modelContext.save()
            LogManager.log("charging session started: startSoc=\(status.batteryPercentage)", tag: "SessionDetector")
            return session
        }
    }

    /// 아직 종료되지 않은 주행 세션 — 가장 최근 것
    private func latestOpenDrivingSession() -> DrivingSession? {
        var descriptor = FetchDescriptor<DrivingSession>(
            predicate: #Predicate { $0.endTime == nil },
            sortBy: [SortDescriptor(\.startTime, order: .reverse)]
        )
        descriptor.fetchLimit = 1
        return (try? modelContext.fetch(descriptor))?.first
    }

    /// 아직 종료되지 않은 충전 세션 — 가장 최근 것
    private func latestOpenChargingSession() -> ChargingSession? {
        var descriptor = FetchDescriptor<ChargingSession>(
            predicate: #Predicate { $0.endTime == nil },
            sortBy: [SortDescriptor(\.startTime, order: .reverse)]
        )
        descriptor.fetchLimit = 1
        return (try? modelContext.fetch(descriptor))?.first
    }

    /// 세션 시작 이후의 마지막 isDriving=true DataPoint를 조회 (endTime 보정용)
    private func lastDrivingPoint(after startTime: Date) -> DataPoint? {
        var descriptor = FetchDescriptor<DataPoint>(
            predicate: #Predicate { $0.isDriving && $0.timestamp >= startTime },
            sortBy: [SortDescriptor(\.timestamp, order: .reverse)]
        )
        descriptor.fetchLimit = 1
        return (try? modelContext.fetch(descriptor))?.first
    }

    /// 세션 시작 이후의 마지막 isCharging=true DataPoint를 조회 (endTime 보정용)
    private func lastChargingPoint(after startTime: Date) -> DataPoint? {
        var descriptor = FetchDescriptor<DataPoint>(
            predicate: #Predicate { $0.isCharging && $0.timestamp >= startTime },
            sortBy: [SortDescriptor(\.timestamp, order: .reverse)]
        )
        descriptor.fetchLimit = 1
        return (try? modelContext.fetch(descriptor))?.first
    }
}
