package com.rawr.camera.video

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.matchParentSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * Rawr 17U fork: the front camera box on the video viewfinder (FrontPip). Off: a small FRONT button in the corner.
 * On: the front camera live, 3:4, in the top right corner (where the recording draws it), with an x to turn it off.
 * Neither changes while recording.
 */
@Composable
fun FrontPipOverlay(locked: Boolean, accent: Color, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    remember { FrontPip.load(context) }
    if (!FrontPip.enabled) {
        if (locked) return
        Box(
            modifier.size(46.dp).clip(CircleShape).background(Color(0x99000000))
                .clickable { FrontPip.setEnabled(context, true) }
                .semantics { contentDescription = "Front camera picture-in-picture. Tap to turn on." },
            contentAlignment = Alignment.Center
        ) {
            Text("FRONT", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
        }
        return
    }
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    LifecycleResumeEffect(texture) {
        val session = texture?.let { FrontPip.Session(context, it).also { s -> s.open() } }
        onPauseOrDispose { session?.close() }
    }
    Box(
        modifier.width(104.dp).aspectRatio(3f / 4f).clip(RoundedCornerShape(10.dp)).background(Color.Black)
            .border(1.5.dp, accent, RoundedCornerShape(10.dp))
            .semantics { contentDescription = "Front camera, recorded in the video's top right corner" }
    ) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { texture = st }
                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            texture = null
                            return true
                        }
                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
            },
            modifier = Modifier.matchParentSize()
        )
        FrontPip.problem.value?.let { message ->
            Text(message, color = Color.White, fontSize = 9.sp, modifier = Modifier.align(Alignment.Center).padding(6.dp))
        }
        if (!locked) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(4.dp).size(22.dp).clip(CircleShape)
                    .background(Color(0xAA000000)).clickable { FrontPip.setEnabled(context, false) }
                    .semantics { contentDescription = "Turn the front camera box off" },
                contentAlignment = Alignment.Center
            ) {
                Text("×", color = Color.White, fontSize = 13.sp)
            }
        }
    }
}
