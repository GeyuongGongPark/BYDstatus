package com.ggpark.bydstats.android.service

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * BYD 게이트웨이가 JSON 대신 HTML 오류 페이지를 돌려줄 때(제보 #43·#45·#47·#48)
 * 화면·알림에 원문 예외 문구 대신 안내 문구가 나오는지 검증.
 */
class PollErrorMessageTest {

    @Test
    fun `HTML 응답을 JSON으로 파싱하다 난 오류는 안내 문구로 바꾼다`() {
        val e = assertFailsWith<SerializationException> {
            Json.parseToJsonElement("<!DOCTYPE HTML PUBLIC \"-//IETF//DTD HTML 4.01//EN\"><html><body>502</body></html>")
        }
        assertEquals("BYD 서버 응답 오류 — 잠시 후 자동으로 다시 시도합니다", pollErrorMessage(e))
    }

    @Test
    fun `그 밖의 예외는 기존처럼 원문 메시지를 보여 준다`() {
        assertEquals("오류: 연결이 끊겼습니다", pollErrorMessage(IOException("연결이 끊겼습니다")))
    }

    @Test
    fun `메시지가 없는 예외는 기본 문구를 보여 준다`() {
        assertEquals("오류: 알 수 없는 오류", pollErrorMessage(IOException()))
    }
}
