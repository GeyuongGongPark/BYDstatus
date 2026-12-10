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
) {
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
    val formatted: String get() = "[${fmt.format(Date(timestamp))}] [$tag] $message"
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
        writer = LogFileWriter(File(context.filesDir, LOG_FILE_NAME))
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
