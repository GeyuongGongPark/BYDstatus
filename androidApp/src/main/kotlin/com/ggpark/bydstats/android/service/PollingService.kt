package com.ggpark.bydstats.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.ggpark.bydstats.android.BydStatsApp
import com.ggpark.bydstats.android.appDataStore
import com.ggpark.bydstats.android.data.AppDatabase
import com.ggpark.bydstats.android.data.ChargingRatePlan
import com.ggpark.bydstats.android.data.ratePlanById
import com.ggpark.bydstats.android.widget.BydStatsWidget
import com.ggpark.bydstats.android.widget.WidgetDataStore
import com.ggpark.bydstats.android.widget.WidgetSnapshot
import com.ggpark.bydstats.api.BydApiClient
import com.ggpark.bydstats.api.BydConfig
import com.ggpark.bydstats.model.VehicleStatus
import io.ktor.client.*
import io.ktor.client.engine.android.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json

private object Keys {
    val USERNAME         = stringPreferencesKey("username")
    val PASSWORD         = stringPreferencesKey("password")
    val REGION           = stringPreferencesKey("region")
    val VIN              = stringPreferencesKey("vin")
    val USER_ID          = stringPreferencesKey("user_id")
    val SIGN_TOKEN       = stringPreferencesKey("sign_token")
    val ENCRY_TOKEN      = stringPreferencesKey("encry_token")
    val RATE_PLAN_ID     = stringPreferencesKey("rate_plan_id")
    val CUSTOM_RATE      = stringPreferencesKey("custom_rate")
    val BATTERY_CAPACITY  = stringPreferencesKey("battery_capacity")
    val POLLING_INTERVAL  = stringPreferencesKey("polling_interval")
    val IS_GUEST_ACCOUNT  = stringPreferencesKey("is_guest_account")
}

class PollingService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var dataCollector: DataCollector? = null
    private var collectingJob: Job? = null

    // MARK: - Companion

    companion object {
        private const val ACTION_START    = "com.ggpark.bydstats.START"
        private const val ACTION_RESTART  = "com.ggpark.bydstats.RESTART"
        private const val ACTION_STOP     = "com.ggpark.bydstats.STOP"
        private const val ACTION_POLL_NOW = "com.ggpark.bydstats.POLL_NOW"
        private const val CHANNEL_ID    = "byd_polling"
        private const val NOTIF_ID      = 1001

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, PollingService::class.java).apply { action = ACTION_START }
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, PollingService::class.java).apply { action = ACTION_STOP }
            )
        }

        fun restart(context: Context) {
            // 설정 변경 등 의도적 재시작 → ACTION_RESTART (중복 방지 guard 우회)
            ContextCompat.startForegroundService(
                context,
                Intent(context, PollingService::class.java).apply { action = ACTION_RESTART }
            )
        }

        fun pollNow(context: Context) {
            try {
                context.startService(
                    Intent(context, PollingService::class.java).apply { action = ACTION_POLL_NOW }
                )
            } catch (e: Exception) {
                // Android 8+ 백그라운드 서비스 시작 제한(FCM 우선순위 강등 등) — 크래시 대신 기록만 남긴다.
                AppLogger.log("pollNow 시작 불가: ${e::class.simpleName} ${e.message}", "PollingService")
            }
        }
    }

    // MARK: - Lifecycle

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // intent == null: START_STICKY 재시작 → ACTION_START로 처리
        when (intent?.action ?: ACTION_START) {
            ACTION_START -> {
                startForeground(NOTIF_ID, buildNotification(null, null))
                if (collectingJob?.isActive == true) return START_STICKY
                startCollecting()
            }
            ACTION_RESTART -> {
                // 설정 변경 등 의도적 재시작 — startCollecting() 내에서 순차 재시작
                startForeground(NOTIF_ID, buildNotification(null, null))
                startCollecting()
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_POLL_NOW -> {
                if (collectingJob?.isActive == true && dataCollector != null) {
                    dataCollector?.let { scope.launch { it.pollOnce() } }
                } else {
                    // 프로세스가 백그라운드에서 종료된 뒤 silent push로 깨어난 경우(dataCollector == null):
                    // 아무 것도 하지 않으면 사용자가 앱을 열 때까지 '꺼짐' 상태로 남으므로
                    // 포그라운드로 다시 올리고 수집을 재개한다.
                    reviveFromBackground()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        collectingJob?.cancel()
        dataCollector?.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // MARK: - 백그라운드 재기동

    /**
     * FCM silent push로 깨어났지만 서비스가 수집 중이 아닐 때(프로세스가 새로 뜬 경우 등)
     * 포그라운드로 다시 승격하고 폴링을 재개한다.
     */
    private fun reviveFromBackground() {
        try {
            val notification = buildNotification(null, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ 백그라운드에서는 location(while-in-use 권한) 타입까지 승격하면
                // SecurityException이 날 수 있어 dataSync 타입만으로 포그라운드에 올린다.
                ServiceCompat.startForeground(
                    this, NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
            startCollecting()
        } catch (e: Exception) {
            AppLogger.log("pollNow 재기동 실패: ${e::class.simpleName} ${e.message}", "PollingService")
        }
    }

    // MARK: - 폴링 시작

    private fun startCollecting() {
        val prevJob = collectingJob
        collectingJob = scope.launch {
            // 이전 job이 완전히 종료될 때까지 대기 — 동시 다중 DataCollector 방지
            prevJob?.cancelAndJoin()
            dataCollector?.stop()
            dataCollector = null
            AppLogger.log("PollingService 시작", "PollingService")
            // DataStore에서 설정 로드
            val prefs = applicationContext.appDataStore.data.first()
            val username    = prefs[Keys.USERNAME]  ?: run { AppLogger.log("username 없음 — 중단", "PollingService"); return@launch }
            val password    = prefs[Keys.PASSWORD]  ?: run { AppLogger.log("password 없음 — 중단", "PollingService"); return@launch }
            val vin         = prefs[Keys.VIN]       ?: run { AppLogger.log("VIN 없음 — 중단", "PollingService"); return@launch }
            val region      = prefs[Keys.REGION]    ?: "KR"
            val userId      = prefs[Keys.USER_ID]   ?: ""
            val signToken   = prefs[Keys.SIGN_TOKEN] ?: ""
            val encryToken  = prefs[Keys.ENCRY_TOKEN] ?: ""
            val isGuest     = prefs[Keys.IS_GUEST_ACCOUNT]?.toBooleanStrictOrNull() ?: false
            val ratePlanId  = prefs[Keys.RATE_PLAN_ID] ?: "kepco_low"
            val customRate  = prefs[Keys.CUSTOM_RATE]?.toDoubleOrNull() ?: 180.0
            val capacity    = prefs[Keys.BATTERY_CAPACITY]?.toDoubleOrNull() ?: 60.48
            val intervalMin = prefs[Keys.POLLING_INTERVAL]?.toIntOrNull() ?: 5

            // ApiClient 초기화
            val config = BydConfig.fromRegion(region)
            val tableData = assets.open("bangcle_tables.bin").readBytes()
            val httpClient = HttpClient(Android) {
                engine { connectTimeout = 120_000; socketTimeout = 120_000 }
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            }
            val apiClient = BydApiClient(config, tableData, httpClient).also { client ->
                client.setCredentials(username, password)
                if (userId.isNotEmpty() && signToken.isNotEmpty()) {
                    client.restoreSession(userId, signToken, encryToken, isGuest)
                }
                client.onSessionUpdated = { uid, sign, encry ->
                    scope.launch {
                        applicationContext.appDataStore.edit { p ->
                            p[Keys.USER_ID]    = uid
                            p[Keys.SIGN_TOKEN]  = sign
                            p[Keys.ENCRY_TOKEN] = encry
                        }
                    }
                }
                client.onSessionExpired = {
                    (application as BydStatsApp).errorFlow.value = "세션 만료 — 재로그인 필요"
                }
            }

            // DataCollector 시작
            val db = AppDatabase.getInstance(applicationContext)
            val app = application as BydStatsApp
            val collector = DataCollector(
                apiClient             = apiClient,
                db                    = db,
                getElectricityRateAt  = { ts -> ratePlanById(ratePlanId, customRate).rateAt(ts) },
                getBatteryCapacityKwh = { capacity },
                getParkingIntervalMs  = { intervalMin * 60_000L },
                locationTracker       = LocationTracker(applicationContext),
            )
            dataCollector = collector
            AppLogger.log("DataCollector 시작: vin=$vin region=$region interval=${intervalMin}min", "PollingService")
            collector.start(vin)

            // 상태 구독 → Application flow + 알림 + 위젯 갱신
            combine(collector.currentStatus, collector.error) { s, e -> s to e }
                .collect { (status, err) ->
                    app.statusFlow.value = status
                    app.errorFlow.value  = err
                    updateNotification(status, err)
                    status?.let { saveWidget(it) }
                }
        }
    }

    // MARK: - 알림

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "차량 모니터링",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "BYD 차량 실시간 상태 모니터링" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(status: VehicleStatus?, error: String?): Notification {
        val title = when {
            status != null -> "BYD Stats · ${status.batteryPercentage}%"
            else           -> "BYD Stats"
        }
        val body = when {
            error  != null      -> "오류: $error"
            status == null      -> "연결 중…"
            status.isCharging   -> "충전 중 · ${status.drivingRange.toInt()} km"
            status.isDriving    -> "주행 중 · ${status.drivingRange.toInt()} km"
            else                -> "주차 중 · ${status.drivingRange.toInt()} km 남음"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(status: VehicleStatus?, error: String?) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(status, error))
    }

    // MARK: - 위젯

    private suspend fun saveWidget(s: VehicleStatus) {
        WidgetDataStore.save(
            applicationContext,
            WidgetSnapshot(
                batteryPercent = s.batteryPercentage,
                isCharging     = s.isCharging,
                isDriving      = s.isDriving,
                drivingRangeKm = s.drivingRange,
                instantPowerKw = s.instantPowerKw,
                lastUpdated    = System.currentTimeMillis(),
            ),
        )
        val manager = GlanceAppWidgetManager(applicationContext)
        manager.getGlanceIds(BydStatsWidget::class.java)
            .forEach { BydStatsWidget().update(applicationContext, it) }
    }
}
