package com.ggpark.bydstats.android.service

import com.ggpark.bydstats.api.BydError
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import kotlin.test.assertEquals

/**
 * 실패 종류별 재시도 간격 검증 — #33(차량 무응답 1008) 제보에서 30초 무한 재시도가 확인되어 추가.
 */
class PollRetryPolicyTest {

    private val parking = 5 * 60_000L

    @Test
    fun `서버 거부(1008)는 정상 주차 간격을 그대로 지킨다`() {
        assertEquals(
            parking,
            PollRetryPolicy.delayMs(PollRetryPolicy.Failure.SERVER, parking),
        )
    }

    @Test
    fun `tbox 응답 시간 초과도 정상 간격을 지킨다`() {
        assertEquals(
            parking,
            PollRetryPolicy.delayMs(PollRetryPolicy.Failure.CONTROL_TIMEOUT, parking),
        )
    }

    @Test
    fun `네트워크 오류는 30초 후 재시도한다`() {
        assertEquals(
            PollRetryPolicy.QUICK_RETRY_MS,
            PollRetryPolicy.delayMs(PollRetryPolicy.Failure.NETWORK, parking),
        )
    }

    @Test
    fun `soc=0 데이터 미준비는 30초 후 재시도한다`() {
        assertEquals(
            PollRetryPolicy.QUICK_RETRY_MS,
            PollRetryPolicy.delayMs(PollRetryPolicy.Failure.DATA_NOT_READY, parking),
        )
    }

    @Test
    fun `성공 후에는 간격이 줄지 않는다`() {
        assertEquals(parking, PollRetryPolicy.delayMs(null, parking))
        assertEquals(60_000L, PollRetryPolicy.delayMs(null, 60_000L))
    }

    @Test
    fun `서버 오류 응답은 SERVER 실패로 분류한다`() {
        val error = BydError.ServerError("서비스 오류(1008)", "1008")
        assertEquals(PollRetryPolicy.Failure.SERVER, PollRetryPolicy.failureOf(error))
    }

    @Test
    fun `컨트롤 타임아웃은 CONTROL_TIMEOUT 실패로 분류한다`() {
        assertEquals(
            PollRetryPolicy.Failure.CONTROL_TIMEOUT,
            PollRetryPolicy.failureOf(BydError.ControlTimeout),
        )
    }

    @Test
    fun `네트워크 예외는 NETWORK 실패로 분류한다`() {
        assertEquals(
            PollRetryPolicy.Failure.NETWORK,
            PollRetryPolicy.failureOf(IOException("unexpected end of stream")),
        )
        assertEquals(
            PollRetryPolicy.Failure.NETWORK,
            PollRetryPolicy.failureOf(UnknownHostException("dilinkappoversea-kr-ali.byd.auto")),
        )
    }

    @Test
    fun `서버 오류는 거부된 엔드포인트를 함께 남긴다`() {
        val error = BydError.ServerError(
            msg = "서비스 오류(1008)",
            code = "1008",
            endpoint = "/vehicleInfo/vehicle/vehicleRealTimeRequest",
        )
        assertEquals("/vehicleInfo/vehicle/vehicleRealTimeRequest", error.endpoint)
    }
}
