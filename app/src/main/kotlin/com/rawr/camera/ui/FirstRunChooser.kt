package com.rawr.camera.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Rawr 17U fork: the first start's choice of capture screen (Paulo, Dec 8, mock-up B). The real capture screen runs
 * under a card that names it: its buttons work, a swipe on the card (or its arrows) steps through Studio, Minimal and
 * Original, the dots pick the colour, and "Use this" keeps both. Shown once, also after updating from a
 * version without it; Settings > Display & Control > Layout changes it later.
 */
@Composable
internal fun FirstRunChooser() {
    if (DockLayout.setupDone) return
    val context = LocalContext.current
    val haptics = LocalCaptureHaptics.current
    val accent = CapturePalette.color(ThemeColor.Accent)
    // Studio, Minimal, Original: the arrows and a swipe step through them, round.
    fun step(by: Int) {
        haptics.selection()
        DockLayout.setStyle(context, (DockLayout.style + by + 3) % 3)
    }
    Box(Modifier.fillMaxSize().padding(horizontal = 28.dp), contentAlignment = Alignment.Center) {
        var drag by remember { mutableFloatStateOf(0f) }
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier
                .widthIn(max = 340.dp)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = .78f), shape)
                .border(.5.dp, Color.White.copy(alpha = .16f), shape)
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (kotlin.math.abs(drag) > 48.dp.toPx()) step(if (drag < 0) 1 else -1)
                            drag = 0f
                        },
                        onDragCancel = { drag = 0f },
                        onHorizontalDrag = { change, amount ->
                            change.consume()
                            drag += amount
                        }
                    )
                }
                .padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("CHOOSE YOUR CAPTURE SCREEN", color = Color(0xFFA6A6A6), fontSize = 10.sp, letterSpacing = 1.2.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                Text("‹", color = Color.White, fontSize = 26.sp, modifier = Modifier.clickable { step(-1) }.padding(horizontal = 8.dp))
                Text(DockLayout.styleName, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Medium)
                Text("›", color = Color.White, fontSize = 26.sp, modifier = Modifier.clickable { step(1) }.padding(horizontal = 8.dp))
            }
            Text(
                when (DockLayout.style) {
                    0 -> "Options above the picture, values and lenses below, Fn for the rest."
                    1 -> "More picture, less around it: the values in one slim line, the options in a drawer (tap the handle above the picture)."
                    else -> "Rawr's screen before these: values by the shutter, sliders on the picture."
                },
                color = Color(0xFFCFCFCF), fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center
            )
            Text("Try it: the buttons work. Swipe here for the others.", color = Color(0xFF8E8E8E), fontSize = 11.sp,
                textAlign = TextAlign.Center)
            if (DockLayout.on) Text("Arrange its buttons any time: Fn > EDIT.", color = Color(0xFF8E8E8E), fontSize = 11.sp,
                textAlign = TextAlign.Center)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0, 1, 2).forEach { page ->
                    Box(Modifier.size(7.dp).background(if (DockLayout.style == page) accent else Color(0xFF555555), CircleShape))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                ThemePreset.entries.filter { it != ThemePreset.Custom }.forEach { preset ->
                    val selected = CapturePalette.preset == preset
                    Box(
                        Modifier
                            .size(if (selected) 24.dp else 20.dp)
                            .background(Color(preset.accent), CircleShape)
                            .border(if (selected) 2.dp else .5.dp, if (selected) Color.White else Color(0xFF444444), CircleShape)
                            .clickable {
                                haptics.selection()
                                CapturePalette.selectPreset(preset)
                            }
                    )
                }
            }
            Text(CapturePalette.preset.label, color = Color(0xFFA6A6A6), fontSize = 11.sp, letterSpacing = 1.sp)
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(accent, RoundedCornerShape(20.dp))
                    .clickable {
                        haptics.selection()
                        DockLayout.finishSetup(context)
                    }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Use this", color = DockLayout.OnAccent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
            Text("Change it any time in Settings > Display & Control > Layout", color = Color(0xFF8E8E8E),
                fontSize = 10.sp, textAlign = TextAlign.Center)
        }
    }
}

/**
 * Rawr 17U fork: while EDIT is on, what each gesture does (Paulo, Dec 8), at the top of the picture. It takes
 * no touches, so the keys under it still work.
 */
@Composable
internal fun EditHint() {
    if (!DockLayout.on || !DockLayout.editing) return
    // Centred in the room left between the row above the picture and the Fn row (iG0Lka_ru, Dec 9: centred on the
    // whole screen it covered the keys where the rows under the picture sit over it; Paulo: keep it in the middle of
    // what is free). Without those rows (Original, the Minimal drawer shut) the screen's middle.
    var originY by androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val top = DockLayout.optionsBottomPx
    val bottom = DockLayout.fnTopPx
    androidx.compose.ui.layout.Layout(
        modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp)
            .onGloballyPositioned { originY = it.boundsInRoot().top },
        content = { EditHintCard() }
    ) { measurables, constraints ->
        val card = measurables.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val h = constraints.maxHeight
        val freeTop = ((top ?: originY) - originY).coerceIn(0f, h.toFloat())
        val freeBottom = ((bottom ?: (originY + h)) - originY).coerceIn(freeTop, h.toFloat())
        val y = (freeTop + (freeBottom - freeTop - card.height) / 2f).coerceAtLeast(freeTop).toInt()
        layout(constraints.maxWidth, h) { card.place((constraints.maxWidth - card.width) / 2, y) }
    }
}

@Composable
private fun EditHintCard() {
    run {
        val shape = RoundedCornerShape(14.dp)
        Column(
            Modifier
                .widthIn(max = 320.dp)
                .background(Color.Black.copy(alpha = .72f), shape)
                .border(.5.dp, Color.White.copy(alpha = .14f), shape)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("ARRANGE THE SCREEN", color = Color(0xFFA6A6A6), fontSize = 10.sp, letterSpacing = 1.2.sp)
            listOf(
                "Tap a key" to "move it between the row above the picture and Fn",
                "Hold and drag" to "change its place in its row",
                "−  /  +" to "hide it / show it again (options, values, lenses)",
                "RESET" to "this mode as it came",
                "DONE" to "finish; Photo, Video and NIGHT each keep their own"
            ).forEach { (what, does) ->
                Row {
                    Text(what, color = DockLayout.AccentText, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.widthIn(min = 92.dp))
                    Text(does, color = Color(0xFFDADADA), fontSize = 12.sp, lineHeight = 15.sp)
                }
            }
        }
    }
}
