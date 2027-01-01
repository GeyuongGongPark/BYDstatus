package com.ggpark.bydstats.android

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import com.ggpark.bydstats.android.service.AppLogger
import com.ggpark.bydstats.model.VehicleStatus
import kotlinx.coroutines.flow.MutableStateFlow

val Context.appDataStore by preferencesDataStore(name = "settings")

class BydStatsApp : Application() {
    /** PollingService → AppViewModel 상태 공유 채널 */
    val statusFlow = MutableStateFlow<VehicleStatus?>(null)
    val errorFlow  = MutableStateFlow<String?>(null)

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        installCrashLogger()
        AppLogger.log("앱 프로세스 시작 (v${BuildConfig.VERSION_NAME}, pid=${android.os.Process.myPid()})", "App")
    }

    /**
     * 처리되지 않은 예외로 프로세스가 죽기 전에 스택 트레이스를 로그 파일에 남긴다.
     * (앱이 ‘스스로 종료’되는 원인을 제보 로그로 추적하기 위함)
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { AppLogger.logCrash(thread.name, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
