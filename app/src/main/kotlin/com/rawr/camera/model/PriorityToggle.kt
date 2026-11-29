package com.rawr.camera.model

import kotlin.math.abs
import kotlin.math.ln

/**
 * Rawr 17U fork (asked for by iG0Lka): one tap switches between ISO priority (I, static scenes) and shutter priority
 * (S, motion), each entered with its own saved value. Where the switch is drawn: nowhere (OFF), as a button in the top bar,
 * or as an "S"/"I" tab on the fixed exposure cell. Photo mode only.
 */
enum class PriorityToggleStyle(val id: String, val label: String) {
    OFF("off", "Off"),
    TOP_BAR("top_bar", "Top bar"),
    EXPOSURE_CELL("exposure_cell", "Exposure cell");

    fun next(): PriorityToggleStyle = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromId(id: String?): PriorityToggleStyle = entries.firstOrNull { it.id == id } ?: OFF
    }
}

object PriorityTogglePresets {
    const val DEFAULT_ISO = 50
    const val DEFAULT_SHUTTER_NS = 1_000_000L  // 1/1000 s
    // Third stops (iG0Lka asked for 1/320): the usual marked values, from a menu in Settings.
    val isoValues = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500,
        3200, 4000, 5000, 6400)
    val shutterDenominators = listOf(8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320,
        250, 200, 160, 125, 100, 80, 60, 50, 40, 30)
    val shutterValuesNs = shutterDenominators.map { 1_000_000_000L / it }

    fun nextIso(value: Int): Int = isoValues[(isoValues.indexOfNearest(value.toDouble()) { it.toDouble() } + 1) % isoValues.size]
    fun nextShutter(ns: Long): Long =
        shutterValuesNs[(shutterValuesNs.indexOfNearest(ns.toDouble()) { it.toDouble() } + 1) % shutterValuesNs.size]

    fun isoLabel(value: Int): String = "ISO $value"
    fun shutterLabel(ns: Long): String = ExposureFormat.formatShutterNs(ns)

    /** The entry of [values] nearest to [target] on a log scale (exposure steps); null when empty. */
    fun <K, V : Number> nearest(values: Map<K, V>, target: Double): Map.Entry<K, V>? =
        values.entries.filter { it.value.toDouble() > 0.0 }.minByOrNull { abs(ln(it.value.toDouble() / target)) }

    private inline fun <T> List<T>.indexOfNearest(target: Double, value: (T) -> Double): Int =
        indices.minByOrNull { abs(ln(value(this[it]) / target.coerceAtLeast(1e-9))) } ?: 0
}
