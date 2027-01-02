package com.jellemax.detour.data

import android.content.Context
import android.util.Log
import com.jellemax.detour.notif.CircleNotifyService
import com.jellemax.detour.notif.Push
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val TAG = "ServerProbe"

/**
 * Not a screen's scope: a rider who saves a server and leaves Settings still
 * needs the answer. Main, not IO like `flagsScope`: a server save also runs on
 * main, so it can't land between the probe's "same server still?" check and the
 * writes that follow. The request itself suspends, so nothing blocks here.
 */
private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/**
 * Fire-and-forget [RoutingServer.probeCapabilities], then [Push.refresh] and
 * [CircleNotifyService.refresh], because what the server can do decides which
 * transport carries circle events. For app start and for every change of the
 * configured server, which drops what the previous one announced (#1331).
 */
fun RoutingServer.probeQuietly(context: Context) {
    val appContext = context.applicationContext
    probeScope.launch {
        runCatching { probeCapabilities() }
        // Before the line that may stop the relay in favour of push: a server
        // just switched to doesn't know this device's token yet. Registering is
        // an upsert, so the repeat at app start costs one request.
        Push.refresh(appContext)
        try {
            CircleNotifyService.refresh(appContext)
        } catch (e: IllegalStateException) {
            // Android 12+ refuses a foreground service start once the app is in
            // the background, which a slow probe can outlast. The next start retries.
            Log.w(TAG, "circle service not started", e)
        }
    }
}
