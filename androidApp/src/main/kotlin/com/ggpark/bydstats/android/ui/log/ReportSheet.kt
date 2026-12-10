package com.ggpark.bydstats.android.ui.log

import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ggpark.bydstats.android.service.AppLogger
import com.ggpark.bydstats.android.service.LogTail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale

private const val REPORT_URL = "https://geyuonggongpark-production.up.railway.app/api/reports"
private val CAR_OPTIONS = listOf("BYD Atto 3", "BYD Seal", "BYD Dolphin", "BYD Sealion 7", "기타")

/**
 * 서버가 요청 본문을 5MiB로 제한하고 초과하면 413을 돌려준다.
 * 첨부 로그는 이 크기까지만 잘라 base64(약 2MB)로 보내 한도를 넘지 않게 한다.
 */
private const val MAX_ATTACHED_LOG_BYTES = 1_500_000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportSheet(
    appVersion: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    var title by remember { mutableStateOf("") }
    var car by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var carExpanded by remember { mutableStateOf(false) }
    var isSubmitting by remember { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }
    var didSubmit by remember { mutableStateOf(false) }
    // 필수값 누락 표시는 '제출을 눌렀을 때'부터 보여 준다(입력 전부터 빨갛게 하지 않는다).
    var titleMissing by remember { mutableStateOf(false) }
    var carMissing by remember { mutableStateOf(false) }

    val recentLogs = remember {
        AppLogger.entries.value.takeLast(80).joinToString("\n") { it.formatted }
    }

    LaunchedEffect(Unit) {
        body = "앱 버전: $appVersion\n플랫폼: Android\n\n--- 최근 로그 ---\n$recentLogs"
    }

    fun fail(message: String) {
        submitError = message
        scope.launch { scrollState.animateScrollTo(0) }
    }

    fun submit() {
        if (isSubmitting) return
        val trimmedTitle = title.trim()
        titleMissing = trimmedTitle.isEmpty()
        carMissing = car.isBlank()
        if (titleMissing || carMissing) {
            fail(
                when {
                    titleMissing && carMissing -> "제목과 차종을 입력해 주세요."
                    titleMissing -> "제목을 입력해 주세요."
                    else -> "차종을 선택해 주세요."
                }
            )
            return
        }

        scope.launch {
            isSubmitting = true
            submitError = null
            val result = withContext(Dispatchers.IO) {
                // 파일 읽기·base64 인코딩은 IO 스레드에서. 로그는 최신 1.5MB까지만 첨부한다.
                val tail = AppLogger.readLogTail(MAX_ATTACHED_LOG_BYTES)
                var reportBody = body.trim().ifEmpty { "-" }
                if (tail != null && tail.truncated) {
                    reportBody += "\n\n[첨부 로그] bydstats.log 전체 ${sizeText(tail.totalBytes)} 중 " +
                        "최근 ${sizeText(tail.attachedBytes.toLong())}만 첨부했습니다."
                }
                submitReport(title = trimmedTitle, car = car, body = reportBody, log = tail)
            }
            isSubmitting = false
            when (result) {
                is SubmitResult.Success -> {
                    submitError = null
                    didSubmit = true
                }
                is SubmitResult.Failure -> fail(result.message)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("버그 제보", style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, "닫기")
                }
            }

            // 제출 실패/입력 누락 안내를 맨 위에 고정해 바로 보이게 한다.
            submitError?.let { message ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = message,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            OutlinedTextField(
                value = title,
                onValueChange = {
                    title = it
                    if (it.isNotBlank()) titleMissing = false
                },
                label = { Text("제목 (필수)") },
                singleLine = true,
                isError = titleMissing,
                supportingText = if (titleMissing) {
                    { Text("제목을 입력해 주세요") }
                } else null,
                modifier = Modifier.fillMaxWidth(),
            )

            ExposedDropdownMenuBox(
                expanded = carExpanded,
                onExpandedChange = { carExpanded = it },
            ) {
                OutlinedTextField(
                    value = car,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("차종 (필수)") },
                    isError = carMissing,
                    supportingText = if (carMissing) {
                        { Text("차종을 선택해 주세요") }
                    } else null,
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = carExpanded) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                )
                ExposedDropdownMenu(
                    expanded = carExpanded,
                    onDismissRequest = { carExpanded = false },
                ) {
                    CAR_OPTIONS.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option) },
                            onClick = {
                                car = option
                                carMissing = false
                                carExpanded = false
                            },
                        )
                    }
                }
            }

            OutlinedTextField(
                value = body,
                onValueChange = { body = it },
                label = { Text("본문") },
                minLines = 5,
                maxLines = 10,
                supportingText = {
                    Text("최근 로그가 자동으로 첨부됩니다. (최대 1.5MB, 넘으면 최신 로그만 전송)")
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                // 누르면 무엇이 빠졌는지 알려 준다. 전송 중일 때만 막는다.
                onClick = { submit() },
                enabled = !isSubmitting,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text("제출")
                }
            }
        }
    }

    if (didSubmit) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("제보 완료") },
            text = { Text("제보해 주셔서 감사합니다!") },
            confirmButton = {
                TextButton(onClick = onDismiss) { Text("확인") }
            },
        )
    }
}

private sealed interface SubmitResult {
    data object Success : SubmitResult
    data class Failure(val message: String) : SubmitResult
}

private fun submitReport(title: String, car: String, body: String, log: LogTail?): SubmitResult {
    val payload = try {
        val logData = log?.let {
            "data:text/plain;base64," + Base64.encodeToString(it.bytes, Base64.NO_WRAP)
        }
        JSONObject().apply {
            put("title", title)
            put("app", "BYD Status")
            put("platform", "Android")
            put("car", car)
            put("body", body)
            if (logData != null) {
                put("file_name", "bydstats.log")
                put("file_type", "text/plain")
                put("file_data", logData)
            }
        }
    } catch (e: Exception) {
        return SubmitResult.Failure("제보 내용을 전송 형식으로 만들지 못했습니다. (${e.message ?: e::class.simpleName})")
    }

    val conn = try {
        URL(REPORT_URL).openConnection() as HttpURLConnection
    } catch (e: Exception) {
        return SubmitResult.Failure("서버 주소가 올바르지 않습니다. (${e.message ?: e::class.simpleName})")
    }

    return try {
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.outputStream.use { it.write(payload.toString().toByteArray()) }

        val code = conn.responseCode
        when {
            // 서버는 201(생성)을 돌려주지만 200도 성공으로 처리한다.
            code == HttpURLConnection.HTTP_OK || code == HttpURLConnection.HTTP_CREATED ->
                SubmitResult.Success
            code == 413 ->
                SubmitResult.Failure("첨부한 로그가 서버 허용 크기를 넘었습니다. (HTTP 413) 잠시 후 다시 제출해 주세요.")
            else -> {
                val errorBody = (conn.errorStream ?: runCatching { conn.inputStream }.getOrNull())
                    ?.bufferedReader()
                    ?.use { it.readText() }
                val serverMessage = serverErrorMessage(errorBody)
                SubmitResult.Failure(
                    if (serverMessage != null) "제출에 실패했습니다. (HTTP $code)\n$serverMessage"
                    else "제출에 실패했습니다. (HTTP $code)"
                )
            }
        }
    } catch (e: SocketTimeoutException) {
        SubmitResult.Failure("서버 응답이 없습니다. 네트워크를 확인하고 다시 시도해 주세요. (${e.message ?: "timeout"})")
    } catch (e: IOException) {
        SubmitResult.Failure("네트워크 오류: ${e.message ?: e::class.simpleName}")
    } catch (e: Exception) {
        SubmitResult.Failure("제출 중 오류가 발생했습니다: ${e.message ?: e::class.simpleName}")
    } finally {
        conn.disconnect()
    }
}

/** 서버가 돌려준 JSON의 error/message/detail을 꺼낸다. JSON이 아니면 짧은 평문만 사용한다. */
private fun serverErrorMessage(errorBody: String?): String? {
    if (errorBody.isNullOrBlank()) return null
    val trimmed = errorBody.trim()
    runCatching {
        val json = JSONObject(trimmed)
        for (key in listOf("error", "message", "detail")) {
            json.optString(key).takeIf { it.isNotBlank() }?.let { return it }
            json.optJSONObject(key)?.optString("message")?.takeIf { it.isNotBlank() }?.let { return it }
        }
    }
    return trimmed.takeIf { it.length <= 300 && !it.startsWith("{") }
}

private fun sizeText(bytes: Long): String =
    if (bytes >= 1_048_576L) {
        String.format(Locale.US, "%.1fMB", bytes / 1_048_576.0)
    } else {
        String.format(Locale.US, "%.0fKB", bytes / 1024.0)
    }
