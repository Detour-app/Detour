package com.jellemax.detour.data

import android.content.Context
import android.net.Uri
import com.jellemax.detour.BuildConfig
import org.json.JSONObject

/**
 * Export/import of the server configuration to a file the user picks through
 * the system file picker.
 *
 * Everything here otherwise lives in app-private preferences (wiped on
 * uninstall) or is baked into the APK at build time from local.properties
 * (absent from a release APK built by CI). A config file the user keeps
 * outside the app survives a reinstall without any of it going near the repo.
 *
 * The session is deliberately *not* in it. Refresh tokens are single-use — the
 * realm invalidates the whole session when one is presented twice — so a file
 * that carried one and was imported onto a second device would break both. The
 * new device signs in through the browser instead, which is the one thing that
 * is not tedious about doing it that way.
 */
object ConfigFile {

    const val SUGGESTED_NAME = "detour-config.json"
    const val MIME_TYPE = "application/json"

    /** The effective config, so exporting from a locally built APK captures
     *  the baked-in defaults that a CI-built APK will not have. Not the Play
     *  build's: that address only does routing, and importing it would make it
     *  the rider's server for everything. */
    fun export(context: Context, uri: Uri) {
        val playDefault = BuildConfig.BUILD_TYPE == "release" && RoutingServer.loadCustom() == null
        val json = JSONObject()
            .put("routingUrl", if (playDefault) "" else RoutingServer.load().url)
        context.contentResolver.openOutputStream(uri, "wt")?.use {
            it.write(json.toString(2).toByteArray())
        } ?: throw java.io.IOException("Could not open $uri for writing")
    }

    /** Applies every field the file carries. Blank routing URL clears the
     *  custom server rather than saving an unusable one; one that is not an
     *  address is refused, the same rule Settings → Save applies (#437). */
    fun import(context: Context, uri: Uri) {
        val text = context.contentResolver.openInputStream(uri)?.use {
            it.bufferedReader().readText()
        } ?: throw java.io.IOException("Could not open $uri for reading")
        val json = JSONObject(text)

        val routingUrl = json.optString("routingUrl").trim()
        if (routingUrl.isBlank()) {
            RoutingServer.clearCustom()
        } else {
            val config = ServerConfig(url = routingUrl, enabled = true)
            // Not IOException: failureText reads that as "check your connection".
            require(config.invalidAddress == null) { "routingUrl is not an address: $routingUrl" }
            RoutingServer.save(config)
        }
    }
}
