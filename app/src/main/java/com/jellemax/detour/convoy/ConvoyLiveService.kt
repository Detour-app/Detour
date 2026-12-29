package com.jellemax.detour.convoy

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jellemax.detour.MainActivity
import com.jellemax.detour.R
import com.jellemax.detour.audio.CommsAudioRoute
import com.jellemax.detour.audio.PushToTalk
import com.jellemax.detour.data.Features
import com.jellemax.detour.net.ConvoyLiveClient
import com.jellemax.detour.tracking.TripTrackingService
import com.jellemax.detour.tracking.hasLocationPermission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the convoy WebSocket connected and push-to-talk playback running
 * while a convoy is joined — independent of trip tracking, since a convoy
 * can be joined with no trip running. Borrows [TripTrackingService]'s
 * location stream via [TripTrackingService.setConvoyActive] rather than
 * opening a second GPS listener.
 */
class ConvoyLiveService : Service() {

    companion object {
        private const val EXTRA_CONVOY_ID = "convoy_id"
        private const val ACTION_STOP = "com.jellemax.detour.CONVOY_STOP"
        private const val CHANNEL_ID = "convoy_live"
        private const val NOTIFICATION_ID = 4

        // Approximate is enough to share where you are with the convoy (#500).
        private fun canStart(context: Context): Boolean = hasLocationPermission(context)

        private fun hasMicPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

        fun start(context: Context, convoyId: String) {
            if (!Features.liveRelay) return
            if (!canStart(context)) return
            ContextCompat.startForegroundService(
                context,
                Intent(context, ConvoyLiveService::class.java).putExtra(EXTRA_CONVOY_ID, convoyId),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConvoyLiveService::class.java))
        }
    }

    private var scope: CoroutineScope? = null

    /** The newest start delivered, so [stopWhenConvoyEnds] cannot swallow a later one. */
    private var latestStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        // The foreground-service type declared here must never exceed the
        // permissions actually held: since Android 14, starting foreground
        // with a type whose permission is missing throws SecurityException
        // (this crashed the app once before for location, see
        // TripTrackingService.canStart's comment — RECORD_AUDIO gets the
        // same guard here rather than being claimed unconditionally). Mic
        // permission is requested by the caller (FriendsScreen) before this
        // service is ever started, but a user can still deny/revoke it, so
        // this checks the live state rather than trusting that happened.
        // Features.pushToTalk: off means no talk button, no PTT frame ever
        // sent or played — claiming the microphone type (or setting up
        // starting PTT playback below) would misdeclare a capability this
        // build can't deliver (#154).
        val micGranted = Features.pushToTalk && hasMicPermission(this)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                    (if (micGranted) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            } else {
                0
            },
        )

        if (ConvoyLiveClient.liveUrl().isBlank()) {
            // Nothing to connect to. Refusing to proceed here (rather than
            // handing off to ConvoyLiveClient's retry loop) is what stops a
            // misconfigured server from escalating GPS to LIVE cadence and
            // running a foreground service forever with no way to notice.
            stopSelf()
            return START_NOT_STICKY
        }

        val convoyId = intent?.getStringExtra(EXTRA_CONVOY_ID)?.takeIf { it.isNotBlank() }
        if (convoyId != null) {
            // Idempotent: join() no-ops if already on this convoy, and
            // switches cleanly if a different one was passed - so a second
            // start() while already running (switching convoys) works
            // whether or not the one-time setup below has already run.
            ConvoyLiveClient.join(convoyId)
            if (scope == null) {
                val newScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
                scope = newScope
                TripTrackingService.setConvoyActive(this, true)
                stopWhenConvoyEnds(newScope)
                ConvoyAlertNotifications.watch(this, newScope)
                if (Features.pushToTalk) {
                    // Focus, MODE_IN_COMMUNICATION and the speaker route are
                    // taken per burst inside PushToTalk, not here for the
                    // whole convoy: held for the session they paused the
                    // rider's music from join to leave.
                    val route = CommsAudioRoute(getSystemService(AudioManager::class.java))
                    PushToTalk.startPlayback(newScope, route)
                }
            }
        } else if (scope == null) {
            // Names no convoy and none is live: nothing to share.
            stopSelfResult(startId)
        }
        // Not START_STICKY: a system-restarted instance with no convoy id in
        // its intent would otherwise sit foreground forever claiming to
        // share location/listen for PTT while actually doing neither.
        return START_NOT_STICKY
    }

    /**
     * Stops the service once the relay has no convoy left, however that came
     * about: a session that ended, or a membership removed elsewhere. Without
     * it the notification stays up and GPS stays at LIVE cadence for nobody.
     *
     * Launched after the join, so a null here is an ended convoy and not one
     * still to come. On the main thread, like [onStartCommand], so a start
     * cannot land between the null and the stop; [stopSelfResult] declines
     * while a newer start is still on its way, and its join carries on here.
     * A switch goes straight from one id to the next and never reads as null.
     */
    private fun stopWhenConvoyEnds(scope: CoroutineScope) {
        scope.launch(Dispatchers.Main) {
            ConvoyLiveClient.activeConvoyId.collect { if (it == null) stopSelfResult(latestStartId) }
        }
    }

    override fun onDestroy() {
        TripTrackingService.setConvoyActive(this, false)
        ConvoyLiveClient.leave()
        PushToTalk.stopTalking()
        PushToTalk.stopPlayback()
        scope?.cancel()
        scope = null
        ConvoyAlertNotifications.cancelAll(this)
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.convoy_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotification(): android.app.Notification {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, ConvoyLiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.convoy_live_title))
            .setContentText(getString(R.string.convoy_live_text))
            .setSmallIcon(R.drawable.ic_stat_detour)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.convoy_stop), stopIntent)
            .setOngoing(true)
            .build()
    }
}
