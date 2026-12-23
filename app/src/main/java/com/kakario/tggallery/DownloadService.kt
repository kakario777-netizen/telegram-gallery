package com.kakario.tggallery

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 앱을 내려두거나 화면을 꺼도 다운로드가 이어지게 하는 알림 서비스 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = notification()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, n)
        } catch (e: Exception) {
            Diag.log("다운로드 알림 서비스 시작 실패 ${e.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == CANCEL) Downloader.cancelAll()
        if (lock == null) {
            lock = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tggallery:download")
                .apply { setReferenceCounted(false); acquire(6 * 3600_000L) }
        }
        if (job == null) job = scope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            while (Downloader.active) { nm.notify(ID, notification()); delay(1000) }
            job = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // 안드로이드 15부터 하루 6시간 제한에 걸리면 호출됨
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    override fun onDestroy() {
        scope.cancel()
        lock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("dl", "다운로드", NotificationManager.IMPORTANCE_LOW))
        val es = Downloader.entries.value
        val left = es.count { it.st == Downloader.St.WAIT || it.st == Downloader.St.RUN }
        val run = es.firstOrNull { it.st == Downloader.St.RUN }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1, Intent(this, DownloadService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "dl")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("다운로드 중 · ${left}개 남음")
            .setContentText(run?.let { "${it.percent}% · ${fmtSize(it.done)} / ${fmtSize(it.total)}" } ?: "준비 중")
            .setProgress(100, run?.percent ?: 0, run == null)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "모두 취소", cancel).build())
            .build()
    }

    companion object {
        private const val ID = 7
        private const val CANCEL = "cancel"
        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, DownloadService::class.java)) }
                .onFailure { Diag.log("다운로드 서비스를 켜지 못함 ${it.javaClass.simpleName}") }
        }
    }
}
