package com.ggpark.bydstats.android.service

import com.ggpark.bydstats.api.BydError

/**
 * 폴링 실패 종류별 다음 폴링 대기 시간.
 *
 * - [Failure.NETWORK]처럼 곧 풀리는 일시 장애는 30초 뒤 바로 재시도한다(Doze·소켓 끊김 대응).
 * - [Failure.SERVER]는 BYD 서버가 응답 코드로 거부한 경우다(1008 = 차량 절전·무응답 포함).
 *   차량 상태가 바뀌기 전에는 30초마다 재시도해도 성공하지 않고, 오히려 tbox 웨이크 요청만
 *   반복되어 배터리·서버 부하가 커진다. 그래서 정상 폴링 간격을 그대로 지킨다.
 * - [Failure.CONTROL_TIMEOUT]도 차량이 응답하지 않는 상태라 마찬가지로 정상 간격을 지킨다.
 */
internal object PollRetryPolicy {

    /** 일시 장애 시 재시도 간격 */
    const val QUICK_RETRY_MS = 30_000L

    enum class Failure {
        /** IOException, UnknownHostException, 응답 파싱 실패 등 일시 장애 */
        NETWORK,

        /** BYD 서버가 응답 코드로 거부 (1008 차량 절전·무응답 등) */
        SERVER,

        /** 요청은 전달됐으나 tbox 결과가 제한 시간 안에 오지 않음 */
        CONTROL_TIMEOUT,

        /** 응답은 왔으나 데이터 미준비(soc=0) — 곧 채워지므로 빠르게 재시도 */
        DATA_NOT_READY,
    }

    fun failureOf(error: Throwable): Failure = when (error) {
        is BydError.ServerError -> Failure.SERVER
        is BydError.ControlTimeout -> Failure.CONTROL_TIMEOUT
        else -> Failure.NETWORK
    }

    /**
     * @param failure 직전 폴링 실패 종류 (성공했으면 null)
     * @param normalIntervalMs 성공 시 적용하는 폴링 간격
     */
    fun delayMs(failure: Failure?, normalIntervalMs: Long): Long = when (failure) {
        Failure.NETWORK, Failure.DATA_NOT_READY -> QUICK_RETRY_MS
        Failure.SERVER, Failure.CONTROL_TIMEOUT, null -> normalIntervalMs
    }
}
