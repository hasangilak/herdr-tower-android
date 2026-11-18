package dev.herdertower.phone.data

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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.herdertower.phone.MainActivity
import dev.herdertower.phone.R
import dev.herdertower.phone.tower
import dev.herdertower.phone.voice.VoiceService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps the tower connection open with the app in the background, as the
 * voice mode does: a foreground service with a quiet, ongoing notification.
 * Android cuts a background app's sockets a few seconds after it leaves the
 * screen (Android 15 on); a foreground service keeps them, so the panel's
 * feed stays open (and the decisions notify the moment they come) for as
 * long as this runs. It runs while paired, the setting on, the phone not the
 * voice (its own service does it then) and the Mac not offline (the phone
 * stopped trying, so nothing is held open).
 */
class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running = false
    private var last: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        channel(this)
        val app = tower
        if (!promote(app.session.towerName.value, VoiceService.describe(app.session.link.value))) {
            // Not allowed now (a restart by the system with the app in the background): the app starts it when it next opens.
            stopSelf()
            return
        }
        running = true
        app.session.setHeld(true)
        scope.launch {
            combine(app.session.credentials, app.session.voiceOn, app.session.offline, app.session.stayConnected, app.session.link) { c, v, off, stay, link ->
                wanted(c != null, v, off, stay, link)
            }.distinctUntilChanged().collect { if (!it) stopSelf() }
        }
        scope.launch {
            combine(app.session.link, app.session.towerName) { link, name -> name to VoiceService.describe(link) }
                .distinctUntilChanged()
                .collect { (name, line) ->
                    if (line == last) return@collect
                    last = line
                    runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, build(name, line)) }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) return START_NOT_STICKY
        if (intent?.action == ACTION_TURN_OFF) tower.session.setStayConnected(false)
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (running) tower.session.setHeld(false)
        running = false
        super.onDestroy()
    }

    /** Into the foreground; false when Android doesn't allow it now. */
    private fun promote(name: String, line: String): Boolean = try {
        @android.annotation.SuppressLint("InlinedApi") // the type is only passed from 34 on
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION, build(name, line), type)
        last = line
        true
    } catch (e: RuntimeException) {
        Log.i(TAG, "can't start: ${e.javaClass.simpleName}")
        false
    }

    private fun build(name: String, line: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val off = PendingIntent.getService(this, 1, Intent(this, LinkService::class.java).setAction(ACTION_TURN_OFF), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tower)
            .setContentTitle(title(name))
            .setContentText(line)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Turn off", off)
            .build()
    }

    companion object {
        private const val TAG = "LinkService"
        private const val CHANNEL = "connection"
        /** The voice service's is 1, the decisions' are their own. */
        private const val NOTIFICATION = 7
        const val ACTION_TURN_OFF = "dev.herdertower.phone.STAY_CONNECTED_OFF"

        /**
         * Whether the service should run: paired, the setting on, the phone
         * not the voice (the voice service holds the stream then), the Mac not
         * offline, and the pairing still good (revoked, or another
         * certificate: nothing to hold open until the phone pairs again).
         */
        fun wanted(paired: Boolean, voice: Boolean, offline: Boolean, stayConnected: Boolean, link: Link): Boolean =
            paired && stayConnected && !voice && !offline && link !is Link.Revoked && link !is Link.CertificateChanged && link != Link.Unpaired

        /** The notification's title: "Tower · <the Mac's name>", or "Tower". */
        fun title(name: String): String = name.trim().takeIf { it.isNotEmpty() }?.let { "Tower · $it" } ?: "Tower"

        /** Call while the app is on screen: Android only lets a foreground service start then. */
        fun start(c: Context) {
            runCatching { ContextCompat.startForegroundService(c, Intent(c, LinkService::class.java)) }
                .onFailure { Log.i(TAG, "can't start: ${it.javaClass.simpleName}") }
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, LinkService::class.java))
        }

        private fun channel(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Tower connection", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Shown while the app keeps its connection to the tower open in the background"
                    setShowBadge(false)
                })
            }
        }
    }
}
