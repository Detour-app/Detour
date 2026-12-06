package com.jellemax.detour.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The bundled night style (#1157): served from assets, and its ground matches the quiet Logbook map. */
class NightMapStyleTest {
    private val url = openFreeMapStyleUrl(darkTheme = true)
    private val style = File("src/main/assets/" + url.removePrefix("asset://")).readText()

    @Test
    fun nightStyleIsTheBundledAssetAndDayStaysHosted() {
        assertTrue(url.startsWith("asset://"))
        assertTrue(openFreeMapStyleUrl(darkTheme = false).startsWith("https://"))
    }

    @Test
    fun offlineRegionsGetAHostedStyleInBothThemes() {
        for (dark in listOf(true, false)) {
            assertTrue(openFreeMapHostedStyleUrl(dark).startsWith("https://"))
        }
    }

    /** MapLibre skips a missing layer id silently, so the quiet map depends on these staying. */
    @Test
    fun keepsTheLayersTheQuietMapRecolours() {
        for (id in listOf("background", "water", "highway_minor", "highway_major_inner", "place_town")) {
            assertTrue(id, Regex("\"id\": \"$id\"").containsMatchIn(style))
        }
    }

    @Test
    fun groundIsGraphiteAndLandMatchesTheQuietMap() {
        val ground = Regex("\"background-color\": \"(#[0-9A-F]{6})\"").find(style)?.groupValues?.get(1)
        assertEquals(QuietRole.Land.color(dark = true), ground)
    }
}
