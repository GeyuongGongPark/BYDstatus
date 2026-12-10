package com.ggpark.bydstats.android.service

import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 로그 파일 상한/로테이션/잘라 읽기 검증. (안드로이드 API를 쓰지 않아 JVM 단위 테스트로 돈다)
 */
class LogFileWriterTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("bydstats-log-test").toFile()
        file = File(dir, "bydstats.log")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun line(i: Int): String =
        "[12-10 10:00:00.000] [Test] line $i ${"x".repeat(40)}"

    // ─── 기본 쓰기/읽기 ───────────────────────────────────────────────────────

    @Test
    fun `append writes lines in order and readTail returns whole file when under limit`() {
        val writer = LogFileWriter(file, maxBytes = 512 * 1024, keepBytes = 256 * 1024)

        (1..10).forEach { writer.append(line(it) + "\n") }

        val tail = writer.readTail(512 * 1024L)
        assertNotNull(tail)
        assertTrue(!tail.truncated)
        assertEquals(file.length(), tail.totalBytes)
        val text = String(tail.bytes, Charsets.UTF_8)
        assertEquals((1..10).map { line(it) }, text.trimEnd('\n').lines())
    }

    @Test
    fun `readTail returns null when there is no file`() {
        val writer = LogFileWriter(file)
        assertEquals(null, writer.readTail())
    }

    // ─── 로테이션 ─────────────────────────────────────────────────────────────

    @Test
    fun `file never grows past the limit and keeps the newest lines`() {
        val maxBytes = 2_000L
        val keepBytes = 600L
        val writer = LogFileWriter(file, maxBytes = maxBytes, keepBytes = keepBytes)

        (1..300).forEach { writer.append(line(it) + "\n") }

        assertTrue(file.length() <= maxBytes, "파일 크기 ${file.length()} > $maxBytes")
        val text = file.readText()
        assertTrue(text.contains("rotated"), "로테이션 마커가 있어야 한다")
        assertTrue(text.trimEnd('\n').endsWith(line(300)), "마지막 줄이 남아 있어야 한다")
        // 로테이션으로 잘린 첫 줄이 섞이지 않아야 한다(모든 줄이 온전한 형식).
        text.trimEnd('\n').lines().forEach { row ->
            assertTrue(
                row.startsWith("[Log] rotated") || row.matches(Regex("""\[12-10 .*] \[Test] line \d+ x{40}""")),
                "온전하지 않은 줄: $row",
            )
        }
    }

    @Test
    fun `rotation drops the oldest lines`() {
        val maxBytes = 2_000L
        val keepBytes = 600L
        val writer = LogFileWriter(file, maxBytes = maxBytes, keepBytes = keepBytes)

        (1..300).forEach { writer.append(line(it) + "\n") }

        val kept = file.readText()
        assertTrue(!kept.contains(line(1) + "\n"), "가장 오래된 줄은 남지 않아야 한다")
        assertTrue(kept.contains(line(300)), "최신 줄은 남아야 한다")
        // 로테이션 뒤 남는 양은 keepBytes(+마커) 수준이어야 한다.
        assertTrue(file.length() <= maxBytes)
    }

    // ─── 잘라 읽기 ────────────────────────────────────────────────────────────

    @Test
    fun `readTail drops the partial first line when the file is bigger than the limit`() {
        val writer = LogFileWriter(file, maxBytes = 512 * 1024, keepBytes = 256 * 1024)
        (1..10).forEach { writer.append(line(it) + "\n") }
        val total = file.length()

        val tail = writer.readTail(120)
        assertNotNull(tail)
        assertTrue(tail.truncated)
        assertEquals(total, tail.totalBytes)
        assertTrue(tail.attachedBytes <= 120)

        val rows = String(tail.bytes, Charsets.UTF_8).trimEnd('\n').lines()
        assertTrue(rows.isNotEmpty())
        // 첫 줄은 잘린 조각이 아니라 온전한 줄이어야 한다.
        assertTrue(rows.first().matches(Regex("""\[12-10 .*] \[Test] line \d+ x{40}""")), "첫 줄: ${rows.first()}")
        assertTrue(rows.last().endsWith(line(10)))
    }

    // ─── 스레드 안전성 ────────────────────────────────────────────────────────

    @Test
    fun `concurrent appends do not interleave or lose lines`() {
        val writer = LogFileWriter(file, maxBytes = 8L * 1024 * 1024, keepBytes = 4L * 1024 * 1024)
        val threads = 8
        val perThread = 150
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)

        repeat(threads) { t ->
            pool.execute {
                start.await()
                try {
                    repeat(perThread) { i -> writer.append(line(t * 1_000 + i) + "\n") }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(60, TimeUnit.SECONDS), "작업이 끝나지 않음")
        pool.shutdown()

        val rows = file.readText().trimEnd('\n').lines()
        assertEquals(threads * perThread, rows.size, "줄이 유실되거나 섞임")
        rows.forEach { row ->
            assertTrue(row.matches(Regex("""\[12-10 .*] \[Test] line \d+ x{40}""")), "섞인 줄: $row")
        }
        // 같은 줄이 중복 기록되지 않아야 한다.
        assertEquals(threads * perThread, rows.map { it.substringAfter("line ").substringBefore(" ") }.toSet().size)
    }

    @Test
    fun `clear removes the file and later appends start a new one`() {
        val writer = LogFileWriter(file, maxBytes = 512 * 1024, keepBytes = 256 * 1024)
        writer.append(line(1) + "\n")
        assertTrue(file.exists())

        writer.clear()
        assertTrue(!file.exists())

        writer.append(line(2) + "\n")
        val tail = writer.readTail()
        assertNotNull(tail)
        assertEquals("${line(2)}\n", String(tail.bytes, Charsets.UTF_8))
    }
}
