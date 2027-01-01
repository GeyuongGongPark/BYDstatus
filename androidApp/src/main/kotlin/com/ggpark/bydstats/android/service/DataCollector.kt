package com.ggpark.bydstats.android.service

import android.util.Log
import com.ggpark.bydstats.android.data.AppDatabase
import com.ggpark.bydstats.android.service.AppLogger
import com.ggpark.bydstats.api.BydApiClient
import com.ggpark.bydstats.api.BydError
import com.ggpark.bydstats.model.VehicleStatus
import com.ggpark.bydstats.model.withChargingResolved
import com.ggpark.bydstats.model.withDrivingResolved
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerializationException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "DataCollector"
private const val FAILURE_LOG_EVERY = 10

class DataCollector(
    private val apiClient: BydApiClient,
    private val db: AppDatabase,
    private val getElectricityRateAt: (Long) -> Double,
    private val getBatteryCapacityKwh: () -> Double,
    private val getParkingIntervalMs: () -> Long,
    private val locationTracker: LocationTracker? = null,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollingJob: Job? = null
    private var detector: SessionDetector? = null

    private val _currentStatus = MutableStateFlow<VehicleStatus?>(null)
    val currentStatus: StateFlow<VehicleStatus?> = _currentStatus

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private var socZeroCount = 0
    private val isPolling = AtomicBoolean(false)

    /** 직전 폴링 실패 종류 — 다음 폴링 간격을 정한다. 성공하면 null. */
    private var lastFailure: PollRetryPolicy.Failure? = null
    /** 같은 실패가 연속으로 몇 번 났는지 (로그 스로틀용) */
    private var failureCount = 0

    private var vin: String? = null

    fun start(vin: String) {
        this.vin = vin
        detector = SessionDetector(db, getElectricityRateAt, getBatteryCapacityKwh())
        scope.launch {
            detector?.recover()   // recover 완료 후 폴링 시작 (race condition 방지)
            scheduleNextPoll()
        }
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        scope.cancel()
    }

    /** FCM silent push 수신 시 즉시 1회 폴링. 일시 오류로 실패하면 다음 정규 주기를 기다리지 않고 30초 뒤로 재예약한다. */
    suspend fun pollOnce() {
        val ran = doPoll()
        if (ran && lastFailure != null) rescheduleAfterQuickPollFailure()
    }

    private fun normalIntervalMs(): Long {
        val status = _currentStatus.value
        return when {
            status?.isDriving == true  -> 60_000L
            status?.isCharging == true -> 120_000L
            else                        -> getParkingIntervalMs()
        }
    }

    private fun scheduleNextPoll() {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            doPoll()
            // 네트워크성 장애만 30초 후 재시도, 서버 거부(1008 등)는 정상 간격 유지
            delay(PollRetryPolicy.delayMs(lastFailure, normalIntervalMs()))
            if (isActive) scheduleNextPoll()
        }
    }

    /**
     * push로 즉시 폴링했는데 일시 오류로 실패한 경우, 이미 예약된 정규 주기(예: 주차 5분)를
     * 기다리지 않고 30초 재시도 정책으로 다음 폴링을 앞당긴다.
     */
    private fun rescheduleAfterQuickPollFailure() {
        if (pollingJob?.isActive != true) return
        pollingJob?.cancel()
        pollingJob = scope.launch {
            delay(PollRetryPolicy.delayMs(lastFailure, normalIntervalMs()))
            if (isActive) scheduleNextPoll()
        }
    }

    /**
     * 실패를 기록하고 다음 폴링 간격을 결정한다.
     * 같은 실패가 반복되면 로그는 1회차와 10회마다만 남긴다 — 30초마다 쌓이는 동일 오류가
     * 로그(256KB 보관)를 한 줄로 채워 제보 로그를 쓸모없게 만들던 문제를 막는다.
     */
    private fun recordFailure(failure: PollRetryPolicy.Failure, message: String) {
        lastFailure = failure
        failureCount += 1
        if (failureCount == 1 || failureCount % FAILURE_LOG_EVERY == 0) {
            val suffix = if (failureCount > 1) " (연속 ${failureCount}회)" else ""
            AppLogger.log(message + suffix, TAG)
        }
    }

    private fun clearFailure() {
        lastFailure = null
        failureCount = 0
    }

    private suspend fun doPoll(): Boolean {
        if (!isPolling.compareAndSet(false, true)) return false
        val v = vin ?: run { isPolling.set(false); return false }
        try {
            var status = apiClient.fetchVehicleStatus(v)

            // soc=0은 API 준비 미완료로 간주 — 상태 불확실하므로 GPS/세션 처리 없이 건너뜀
            if (status.batteryPercentage == 0) {
                Log.d(TAG, "poll skip: soc=0")
                AppLogger.log("poll skip: soc=0", TAG)
                lastFailure = PollRetryPolicy.Failure.DATA_NOT_READY
                socZeroCount++
                if (socZeroCount >= 3) {
                    _error.value = "차량이 응답하지 않습니다. 절전 모드이거나 통신 상태가 좋지 않을 수 있습니다."
                } else if (_currentStatus.value == null) {
                    _error.value = "차량 데이터 준비 중…"
                }
                return true
            }
            socZeroCount = 0

            // 회생제동 보정: withChargingResolved 이전에 isDriving 재판정
            status = status.withDrivingResolved(_currentStatus.value)

            // gl=0 야간 완속 대비: 주차 중이면 chargingState API로 충전 여부 보완
            var apiCharging: Boolean? = null
            if (!status.isDriving) {
                try {
                    apiCharging = apiClient.fetchChargingStatus(v).isCharging
                } catch (e: Exception) {
                    Log.w(TAG, "chargingStatus 조회 실패: ${e.message}")
                    AppLogger.log("chargingStatus error: ${e::class.simpleName} ${e.message}", TAG)
                }
            }
            status = status.withChargingResolved(_currentStatus.value, apiCharging)

            // totalMileage == 0이면 Energy API로 ODO 보완
            val wasOrIsDriving = (_currentStatus.value?.isDriving == true) || status.isDriving
            if (wasOrIsDriving && status.totalMileage == 0.0) {
                try {
                    val energy = apiClient.fetchEnergyConsumption(v)
                    if (energy.lifetimeMileageKm > 0) {
                        status = status.copy(totalMileage = energy.lifetimeMileageKm)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Energy API fallback 실패: ${e.message}")
                }
            }

            // GPS 트래킹 제어: 주행 시작/종료 감지
            val prevDriving = _currentStatus.value?.isDriving == true
            val nowDriving = status.isDriving
            val pollMsg = "poll ok: soc=${status.batteryPercentage} isCharging=${status.isCharging} gl=${status.instantPowerW} apiCharging=$apiCharging isDriving=$nowDriving powerGear=${status.powerGear} speed=${status.speed} prevDriving=$prevDriving"
            Log.d(TAG, pollMsg)
            AppLogger.log(pollMsg, TAG)
            val gpsDistanceKm: Double = when {
                nowDriving && !prevDriving -> {
                    locationTracker?.startTracking()
                    0.0
                }
                !nowDriving && prevDriving -> {
                    locationTracker?.stopTracking() ?: 0.0
                }
                else -> 0.0
            }

            _currentStatus.value = status
            _error.value = null
            clearFailure()
            detector?.process(status, System.currentTimeMillis(), gpsDistanceKm)

        } catch (e: BydError.ControlTimeout) {
            Log.w(TAG, "차량 응답 시간 초과")
            recordFailure(PollRetryPolicy.Failure.CONTROL_TIMEOUT, "poll error: ControlTimeout")
            _error.value = "차량이 응답하지 않습니다 (절전 모드일 수 있음)"
        } catch (e: BydError.ServerError) {
            Log.w(TAG, "서버 오류 ${e.code}: ${e.msg}")
            val endpoint = e.endpoint?.let { " endpoint=$it" }.orEmpty()
            recordFailure(
                PollRetryPolicy.Failure.SERVER,
                "poll error: ServerError code=${e.code} msg=${e.msg}$endpoint",
            )
            _error.value = when (e.code) {
                "1008" -> "차량이 응답하지 않습니다 (절전 모드일 수 있음)"
                else   -> "서버 오류: ${e.msg}"
            }
        } catch (e: UnknownHostException) {
            Log.w(TAG, "DNS 조회 실패: ${e.message}")
            recordFailure(PollRetryPolicy.Failure.NETWORK, "poll error: DNS 실패 ${e.message}")
            _error.value = "네트워크 오류: 서버에 연결할 수 없습니다"
        } catch (e: Exception) {
            Log.e(TAG, "폴링 실패: ${e.message}")
            recordFailure(
                PollRetryPolicy.failureOf(e),
                "poll error: ${e::class.simpleName} ${e.message}",
            )
            _error.value = pollErrorMessage(e)
        } finally {
            isPolling.set(false)
        }
        return true
    }
}

/**
 * 화면·알림에 보여 줄 폴링 오류 문구.
 * BYD 게이트웨이가 JSON 대신 HTML 오류 페이지를 돌려주는 등 응답 형식 오류는
 * 직렬화 라이브러리의 원문 예외 문구 대신 안내 문구로 바꾼다(로그에는 원문이 남는다).
 */
internal fun pollErrorMessage(e: Exception): String =
    if (e is SerializationException) {
        "BYD 서버 응답 오류 — 잠시 후 자동으로 다시 시도합니다"
    } else {
        "오류: ${e.message ?: "알 수 없는 오류"}"
    }
