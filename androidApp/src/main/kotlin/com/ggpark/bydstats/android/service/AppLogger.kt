package com.ggpark.bydstats.android.service

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class LogEntry(
    val timestamp: Long = System.currentTimeMillis(),
    val tag: String,
    val message: String,
    val rawLine: String? = null,
) {
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
    val formatted: String get() = rawLine ?: "[${fmt.format(Date(timestamp))}] [$tag] $message"
}

object AppLogger {
    private const val MAX_ENTRIES = 500
    private const val LOG_FILE_NAME = "bydstats.log"

    /**
     * 파일 기록은 전용 단일 스레드에서 한 줄씩 순서대로 처리한다.
     * (로그는 서비스·UI 여러 스레드에서 불리므로, IO 풀에 그냥 던지면 append와 로테이션이
     *  겹쳐 줄이 섞이거나 유실될 수 있다.)
     */
    private val writeDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bydstats-log-writer").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(writeDispatcher)

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    @Volatile
    private var writer: LogFileWriter? = null

    fun init(context: Context) {
        if (writer != null) return
        val file = File(context.filesDir, LOG_FILE_NAME)
        writer = LogFileWriter(file)
        // 크래시 후 재시작 시 파일에서 이전 로그 복원
        val tail = writer?.readTail()
        if (tail != null) {
            val saved = String(tail.bytes, Charsets.UTF_8)
                .lines()
                .filter { it.isNotBlank() }
                .takeLast(MAX_ENTRIES)
                .map { LogEntry(tag = "", message = "", rawLine = it) }
            if (saved.isNotEmpty()) _entries.value = saved
        }
    }

    fun log(message: String, tag: String = "App") {
        val entry = LogEntry(tag = tag, message = message)
        // 여러 서비스 스레드가 동시에 기록하므로 원자적으로 갱신한다.
        _entries.update { (it + entry).takeLast(MAX_ENTRIES) }
        android.util.Log.d(tag, message)
        val target = writer ?: return
        val line = entry.formatted + "\n"
        scope.launch { target.append(line) }
    }

    /**
     * 처리되지 않은 예외(크래시)를 파일에 즉시 기록한다.
     * 프로세스가 곧 죽으므로 비동기 큐가 아니라 호출 스레드에서 바로 append 한다.
     */
    fun logCrash(threadName: String?, throwable: Throwable) {
        val entry = LogEntry(
            tag = "FATAL",
            message = "uncaught exception (thread=${threadName ?: "?"}): ${throwable.javaClass.name}: ${throwable.message}\n" +
                throwable.stackTraceToString(),
        )
        _entries.update { (it + entry).takeLast(MAX_ENTRIES) }
        android.util.Log.e("FATAL", entry.message)
        writer?.append(entry.formatted + "\n")
    }

    fun clear() {
        _entries.value = emptyList()
        val target = writer ?: return
        scope.launch { target.clear() }
    }

    /**
     * 제보에 첨부할 최신 로그 조각. 파일 읽기가 일어나므로 IO 스레드에서 호출한다.
     * 상한([LogFileWriter.MAX_BYTES]) 덕분에 보통은 전체가 들어오고,
     * 그보다 큰 파일이면 최신 [maxBytes]만 잘라 돌려준다.
     */
    internal fun readLogTail(maxBytes: Long = LogFileWriter.MAX_BYTES): LogTail? =
        writer?.readTail(maxBytes)
}
