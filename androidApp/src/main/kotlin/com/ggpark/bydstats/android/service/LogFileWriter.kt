package com.ggpark.bydstats.android.service

import java.io.File
import java.io.RandomAccessFile

/**
 * 제보에 첨부할 로그 파일 조각.
 */
internal data class LogTail(
    /** base64 인코딩 전 원본 바이트. */
    val bytes: ByteArray,
    /** 파일이 커서 최신 구간만 잘라 냈는지 여부. */
    val truncated: Boolean,
    /** 파일 전체 크기(바이트). */
    val totalBytes: Long,
) {
    val attachedBytes: Int get() = bytes.size
}

/**
 * 로그 파일 쓰기·로테이션·읽기만 전담한다.
 *
 * - `bydstats.log`가 [maxBytes]를 넘으면 최신 [keepBytes]만 남기고 다시 쓴다.
 * - 잘린 첫 줄은 버려서 파일이 항상 줄 경계에서 시작하게 한다.
 * - 모든 공개 메서드는 같은 락으로 직렬화되므로, 여러 스레드가 동시에 기록/조회해도
 *   줄이 섞이거나 읽는 도중 파일이 바뀌지 않는다.
 * - 안드로이드 API를 쓰지 않아 JVM 단위 테스트로 검증할 수 있다.
 */
internal class LogFileWriter(
    private val file: File,
    private val maxBytes: Long = MAX_BYTES,
    private val keepBytes: Long = KEEP_BYTES,
) {
    private val lock = Any()

    /** 로그 한 줄을 파일 끝에 덧붙인다. 파일이 상한을 넘으면 먼저 로테이션한다. */
    fun append(line: String) = synchronized(lock) {
        val data = line.toByteArray(Charsets.UTF_8)
        runCatching {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            if (file.exists() && file.length() + data.size > maxBytes) rotate()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(raf.length())
                raf.write(data)
            }
        }
        Unit
    }

    /** 파일을 지운다. 이후 append는 새 파일로 시작한다. */
    fun clear() = synchronized(lock) {
        runCatching { file.delete() }
        Unit
    }

    /**
     * 최신 [maxBytes]만 읽는다. 원본이 더 크면 [LogTail.truncated]가 true이고,
     * 잘린 첫 줄은 버려 온전한 줄부터 시작한다. 읽을 내용이 없으면 null.
     */
    fun readTail(maxBytes: Long = MAX_BYTES): LogTail? = synchronized(lock) {
        runCatching { readTailLocked(maxBytes) }.getOrNull()?.takeIf { it.bytes.isNotEmpty() }
    }

    // ─── 락 안에서만 호출 ───────────────────────────────────────────────────

    private fun readTailLocked(maxBytes: Long): LogTail? {
        if (!file.exists()) return null
        val total = file.length()
        if (total <= 0L) return null

        val start = maxOf(0L, total - maxBytes)
        val truncated = start > 0L
        val buffer = ByteArray((total - start).toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(buffer)
        }

        var bytes = buffer
        if (truncated && buffer.isNotEmpty()) {
            // 잘린 첫 줄은 온전하지 않으므로 버린다.
            val newline = buffer.indexOf(NEWLINE)
            if (newline >= 0) {
                bytes = buffer.copyOfRange(newline + 1, buffer.size)
            }
        }
        return LogTail(bytes = bytes, truncated = truncated, totalBytes = total)
    }

    /** 최신 [keepBytes]만 남기고 파일을 다시 쓴다. */
    private fun rotate() {
        val kept = readTailLocked(keepBytes) ?: return
        val marker = "[Log] rotated: kept the last ${keepBytes / 1024}KB (limit ${maxBytes / 1024}KB)\n"
        val tmp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            tmp.outputStream().use { out ->
                out.write(marker.toByteArray(Charsets.UTF_8))
                out.write(kept.bytes)
            }
            // rename은 POSIX에서 기존 파일을 대체한다. 실패하면 지우고 한 번 더 시도한다.
            if (!tmp.renameTo(file) && (!file.delete() || !tmp.renameTo(file))) {
                tmp.delete()
            }
        }.onFailure { tmp.delete() }
    }

    companion object {
        /** 이 크기를 넘으면 로테이션한다. */
        const val MAX_BYTES: Long = 512L * 1024
        /** 로테이션 후 남길 최신 로그 크기. */
        const val KEEP_BYTES: Long = 256L * 1024

        private val NEWLINE = '\n'.code.toByte()
    }
}
