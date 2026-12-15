package io.saipocket.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Keeps the process alive while a reply runs, and calls the user back when a tool needs approval. */
class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private val engine get() = (application as SaiApp).engine
    private val manager get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel(WORK, "Agent at work", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(ASK, "Approval needed", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = working("Working…")
        if (Build.VERSION.SDK_INT >= 34) startForeground(WORK_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(WORK_ID, notification)
        if (intent?.action == STOP) engine.stop()
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SaiPocket:reply").apply { acquire(MAX_WAKE_MS) }
            scope.launch {
                engine.state.map { Triple(it.running, it.status, it.pending) }.distinctUntilChanged().collect { (running, status, pending) ->
                    if (!running) {
                        stopSelf()
                        return@collect
                    }
                    manager.notify(WORK_ID, working(status))
                    if (pending != null) manager.notify(ASK_ID, base(ASK).setContentTitle("SaiPocket wants to run ${pending.tool}")
                        .setContentText("Tap to look and decide").setAutoCancel(true).build())
                    else manager.cancel(ASK_ID)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        manager.cancel(ASK_ID)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun base(channel: String) = Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_notify).setContentIntent(
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    )

    private fun working(status: String): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, AgentService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return base(WORK).setContentTitle("SaiPocket").setContentText(status).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
    }

    companion object {
        private const val WORK = "work"
        private const val ASK = "ask"
        private const val WORK_ID = 1
        private const val ASK_ID = 2
        private const val STOP = "stop"
        private const val MAX_WAKE_MS = 2 * 60 * 60 * 1000L

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, AgentService::class.java)) }
        }
    }
}
