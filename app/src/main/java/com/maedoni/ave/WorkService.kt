package com.maedoni.ave

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** 지금 하고 있는 무거운 작업 (알림에 표시) */
data class WorkStatus(val title: String, val percent: Int)

/**
 * 분석·만들기가 돌아가는 동안 앱을 내려도(화면 꺼도) 멈추지 않게 하는 포그라운드 서비스.
 * 알림 문구에는 영상 내용을 쓰지 않는다.
 */
class WorkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val n = build(current.value ?: WorkStatus("준비 중", 0))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ave:work").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        }
        if (job == null) {
            job = scope.launch {
                current.collect { s ->
                    if (s == null) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(s))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun build(s: WorkStatus): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Ave · ${s.title}")
            .setContentText("${s.percent}%")
            .setProgress(100, s.percent, false)
            .setOngoing(false) // 안드로이드 13+: 스와이프로 지울 수 있음 (작업은 계속됨)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "work"
        private const val NOTIF_ID = 1
        val current = MutableStateFlow<WorkStatus?>(null)

        private fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "작업 진행", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }

        fun begin(ctx: Context, title: String) {
            current.value = WorkStatus(title, 0)
            ContextCompat.startForegroundService(ctx, Intent(ctx, WorkService::class.java))
        }

        fun update(title: String, percent: Int) {
            val now = current.value ?: return // 이미 끝났거나 취소된 작업이면 알림을 되살리지 않음
            if (now.percent != percent || now.title != title) {
                current.value = WorkStatus(title, percent)
            }
        }

        fun end() {
            current.value = null
        }
    }
}
