package com.rawr.camera.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Rawr 17U fork: the "dock" capture layout (Settings > Viewfinder & controls > New capture layout, in testing; mock-ups
 * of Dec 6). Every control is the same cell: a small label over a value, hairlines between cells, no fills; what is
 * selected or being set is white with a dot, the rest grey; the theme colour is left to recording and warnings.
 * Phase 1: the look of the lens line and the value cells, and the top bar as a row of option cells under the values
 * (no bar above the picture; the time code over the picture while recording). Off: the layout as before.
 */
object DockLayout {
    private const val PREFS = "rawr_dock_layout"
    private const val KEY = "on"

    private val state = mutableStateOf(false)
    val on: Boolean get() = state.value

    // The options row is on screen (CaptureLayout): a value's tape opens in it, and the lens line stays.
    private val rowState = mutableStateOf(false)
    var rowActive: Boolean
        get() = rowState.value
        set(value) { rowState.value = value }

    fun load(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        state.value = prefs.getBoolean(KEY, false)
        prefs.getStringSet("pins_photo", null)?.let { photoPins.value = it.toSet() }
        prefs.getStringSet("pins_video", null)?.let { videoPins.value = it.toSet() }
    }

    fun set(context: Context, value: Boolean) {
        state.value = value
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply()
    }

    // Fn (beside the shutter): the options that are not in the bar above the picture, in a row over its foot.
    private val fnState = mutableStateOf(false)
    var fnOpen: Boolean
        get() = fnState.value
        set(value) { fnState.value = value }

    // EDIT (in the Fn row): a tap on a cell moves it between the row above the picture and the Fn row.
    private val editState = mutableStateOf(false)
    var editing: Boolean
        get() = editState.value
        set(value) { editState.value = value }

    // The fixed options (the row above the picture), per mode; kept across launches.
    private val photoDefault = setOf("format", "timer", "flash", "look", "film", "multif")
    private val videoDefault = setOf("res", "fps", "log", "codec", "torch", "look")
    private val photoPins = mutableStateOf(photoDefault)
    private val videoPins = mutableStateOf(videoDefault)

    fun isPinned(video: Boolean, id: String): Boolean = id in (if (video) videoPins.value else photoPins.value)

    fun togglePin(context: Context, video: Boolean, id: String) {
        val pins = if (video) videoPins else photoPins
        pins.value = if (id in pins.value) pins.value - id else pins.value + id
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(if (video) "pins_video" else "pins_photo", pins.value).apply()
    }

    val Hair = Color.White.copy(alpha = .10f)
    val Idle = Color(0xFFB9BCC2)
    val Label = Color(0xFF7D8087)
}

/** A dock cell: a hairline on its left edge, a white dot at its foot while it is selected or being set. */
internal fun Modifier.dockCell(selected: Boolean): Modifier = drawBehind {
    drawLine(DockLayout.Hair, Offset(0f, 0f), Offset(0f, size.height), 1.dp.toPx())
    if (selected) drawCircle(Color.White, 1.8.dp.toPx(), Offset(size.width / 2f, size.height - 3.dp.toPx()))
}

/** The dock's row: hairlines above and below it. */
internal fun Modifier.dockRow(): Modifier = drawBehind {
    drawLine(DockLayout.Hair, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
    drawLine(DockLayout.Hair, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
}

/** Selected text in the dock's lens line: a thin white rule under it. */
internal fun Modifier.dockUnderline(selected: Boolean): Modifier = drawBehind {
    if (selected) drawLine(Color.White, Offset(0f, size.height + 1.dp.toPx()), Offset(size.width, size.height + 1.dp.toPx()), 1.5.dp.toPx())
}

/** A white dot at the foot of the box (the mode in use). */
internal fun Modifier.dockDotInside(on: Boolean): Modifier = drawBehind {
    if (on) drawCircle(Color.White, 1.8.dp.toPx(), Offset(size.width / 2f, size.height - 2.5.dp.toPx()))
}

/** A white dot just under a dock option that is on. */
internal fun Modifier.dockDot(on: Boolean): Modifier = drawBehind {
    if (on) drawCircle(Color.White, 1.8.dp.toPx(), Offset(size.width / 2f, size.height + 4.dp.toPx()))
}
