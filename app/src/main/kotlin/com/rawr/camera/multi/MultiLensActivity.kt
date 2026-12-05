package com.rawr.camera.multi

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.rawr.camera.lofic.LoficJpegQueue
import com.rawr.camera.lofic.LoficSaver
import java.io.BufferedOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Rawr 17U fork: multi-lens camera (test). The Xiaomi 17 Ultra's logical camera 0 streams its three rear lenses at once
 * (ultra-wide, main, tele, physical cameras 3, 2 and 4): the screen shows the three side by side in a 2x2 grid (each
 * tile a whole 3:4 frame) and one press saves a DNG from every ticked lens, developed to JPEG by the Renderer like the
 * LOFIC photos. Idea from Tadi Channel (Telegram, t.me/TadiBlog/1130) and Google's android/camera-samples (multi-camera
 * sample); written here for Rawr on Camera2's Java API.
 */
@SuppressLint("MissingPermission", "SetTextI18n", "ClickableViewAccessibility")
class MultiLensActivity : Activity() {
    private class Lens(val id: String, val label: String) {
        lateinit var texture: TextureView
        lateinit var tick: TextView
        lateinit var name: TextView
        lateinit var marker: View
        lateinit var tile: FrameLayout
        /** Tap-to-focus point, normalised to the tile (portrait), or null for continuous AF over the frame. */
        var focus: Pair<Float, Float>? = null
        var characteristics: CameraCharacteristics? = null
        var previewSize: Size? = null
        var rawSize: Size? = null
        var preview: Surface? = null
        var rawReader: ImageReader? = null
        var ticked = true
        @Volatile var pending: Image? = null
        @Volatile var iso = 0
        @Volatile var exposureNs = 0L
    }

    private val lenses = PHYSICAL.map { (id, label) -> Lens(id, label) }
    private lateinit var info: TextView
    private lateinit var status: TextView
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var io: HandlerThread? = null
    private var ioHandler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewRequest: CaptureRequest? = null
    @Volatile private var deviceRotationDegrees = 0
    @Volatile private var shooting = false
    private var openAttempts = 0
    private var frames = 0
    private var framesSinceNs = 0L
    private var fps = 0.0

    private val postureListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                if (angle == ORIENTATION_UNKNOWN) return
                val rotation = com.rawr.camera.ui.physicalAngleToDisplayRotation(angle)
                if (rotation != deviceRotationDegrees) {
                    deviceRotationDegrees = rotation
                    turnOverlays(rotation)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val width = resources.displayMetrics.widthPixels
        val tileWidth = width / 2
        val tileHeight = tileWidth * 4 / 3
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.addView(TextView(this).apply {
            text = "MULTI  0.6x · 1x · 3.2x"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, dp(40), 0, dp(12))
        })
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(LinearLayout(this), LinearLayout(this))
        rows.forEach { grid.addView(it, LinearLayout.LayoutParams(width, tileHeight)) }
        // Grid order as the mockups: 0.6x and 1x on top, 3.2x and the readout below.
        lenses.forEachIndexed { index, lens ->
            lens.tile = FrameLayout(this)
            lens.texture = TextureView(this)
            lens.tile.addView(lens.texture, FrameLayout.LayoutParams(tileWidth, tileHeight))
            lens.name = TextView(this).apply {
                text = lens.label
                setTextColor(Color.WHITE)
                setBackgroundColor(0x99000000.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(6), dp(1), dp(6), dp(1))
            }
            lens.marker = View(this).apply {
                background = GradientDrawable().apply { setStroke(dp(2), 0xFFF2C14E.toInt()) }
                visibility = View.GONE
            }
            lens.tile.addView(lens.marker, FrameLayout.LayoutParams(dp(56), dp(56)))
            lens.tile.addView(lens.name, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(dp(6), dp(6), 0, 0)
            })
            lens.tick = TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
            }
            lens.tile.addView(lens.tick, FrameLayout.LayoutParams(dp(22), dp(22)).apply {
                gravity = Gravity.TOP or Gravity.END
                setMargins(0, dp(6), dp(6), 0)
            })
            // The tick ticks or unticks the lens (only ticked lenses are saved); a tap elsewhere on the tile focuses and
            // meters that lens there, a long press goes back to continuous AF over the whole frame.
            lens.tick.setOnClickListener {
                if (lenses.count { it.ticked } > 1 || !lens.ticked) lens.ticked = !lens.ticked
                showTicks()
            }
            lens.tile.setOnTouchListener { v, event ->
                if (event.action == android.view.MotionEvent.ACTION_DOWN) {
                    lens.focus = (event.x / v.width).coerceIn(0f, 1f) to (event.y / v.height).coerceIn(0f, 1f)
                }
                false
            }
            lens.tile.setOnClickListener { lens.focus?.let { focusAt(lens, it) } }
            lens.tile.setOnLongClickListener {
                lens.focus = null
                lens.marker.visibility = View.GONE
                applyFocus(lens, trigger = false)
                true
            }
            rows[index / 2].addView(lens.tile, LinearLayout.LayoutParams(tileWidth, tileHeight))
        }
        info = TextView(this).apply {
            setTextColor(0xFFCCCCCC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF111111.toInt())
        }
        rows[1].addView(info, LinearLayout.LayoutParams(tileWidth, tileHeight))
        root.addView(grid)
        val shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFEEEEEE.toInt())
                setStroke(dp(4), Color.WHITE)
            }
            setOnClickListener { shoot() }
            contentDescription = "Shutter"
        }
        root.addView(FrameLayout(this).apply {
            addView(shutter, FrameLayout.LayoutParams(dp(76), dp(76)).apply { gravity = Gravity.CENTER })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)))
        status = TextView(this).apply {
            setTextColor(0xFFAAAAAA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            text = "One press saves a DNG from each ticked lens. Tap a tile to focus it, the tick to leave it out"
        }
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        showTicks()
        lenses.forEach { lens ->
            lens.texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openWhenReady()
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (postureListener.canDetectOrientation()) postureListener.enable()
        if (thread == null) {
            thread = HandlerThread("multi-camera").also { it.start(); handler = Handler(it.looper) }
            io = HandlerThread("multi-io").also { it.start(); ioHandler = Handler(it.looper) }
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else openWhenReady()
    }

    override fun onPause() {
        postureListener.disable()
        closeCamera()
        thread?.quitSafely()
        io?.quitSafely()
        thread = null
        handler = null
        io = null
        ioHandler = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) openWhenReady()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** The labels, ticks and readout stay upright when the phone is held sideways (the screen itself stays portrait). */
    private fun turnOverlays(rotation: Int) {
        val degrees = when (rotation) {
            90 -> 90f
            180 -> 180f
            270 -> -90f
            else -> 0f
        }
        runOnUiThread {
            val views = lenses.flatMap { listOf(it.name, it.tick) } + info
            views.forEach { it.animate().rotation(degrees).setDuration(200).start() }
        }
    }

    /** Tap on a tile: the marker there, then AF and AE metered on that point of that lens. */
    private fun focusAt(lens: Lens, point: Pair<Float, Float>) {
        val size = dp(56)
        lens.marker.translationX = point.first * lens.tile.width - size / 2f
        lens.marker.translationY = point.second * lens.tile.height - size / 2f
        lens.marker.visibility = View.VISIBLE
        applyFocus(lens, trigger = true)
    }

    /**
     * The tile is the sensor's frame turned upright (sensor orientation 90): a point at (x, y) on the tile is at
     * (y, 1 - x) on the sensor. The regions and the AF trigger go to that physical camera only where the HAL takes
     * them per physical camera (REQUEST_AVAILABLE_PHYSICAL_CAMERA_REQUEST_KEYS); otherwise to the whole request.
     */
    private fun applyFocus(lens: Lens, trigger: Boolean) {
        val s = session ?: return
        val device = camera ?: return
        val h = handler ?: return
        try {
            val logical = getSystemService(CameraManager::class.java).getCameraCharacteristics(LOGICAL)
            val physicalKeys = logical.availablePhysicalCameraRequestKeys.orEmpty().map { it.name }.toSet()
            val perLens = CaptureRequest.CONTROL_AF_REGIONS.name in physicalKeys
            val builder = if (perLens) device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW, lenses.map { it.id }.toSet())
            else device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            lenses.forEach { l -> l.preview?.let { builder.addTarget(it) } }
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            for (l in lenses) {
                val point = l.focus ?: continue
                val array = l.characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: continue
                val sx = (point.second * array.width()).toInt()
                val sy = ((1f - point.first) * array.height()).toInt()
                val half = array.width() / 16
                val rect = android.hardware.camera2.params.MeteringRectangle(
                    (sx - half).coerceIn(0, array.width() - 2 * half), (sy - half).coerceIn(0, array.height() - 2 * half),
                    2 * half, 2 * half, android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX - 1)
                if (perLens) {
                    builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO, l.id)
                    builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect), l.id)
                    if (CaptureRequest.CONTROL_AE_REGIONS.name in physicalKeys)
                        builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect), l.id)
                } else if (l === lens) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                }
            }
            val repeating = builder.build()
            previewRequest = repeating
            s.setRepeatingRequest(repeating, readout, h)
            if (trigger && lens.focus != null) {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                if (perLens && CaptureRequest.CONTROL_AF_TRIGGER.name in physicalKeys)
                    builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START, lens.id)
                s.capture(builder.build(), null, h)
            }
            Log.i(TAG, "MULTI_FOCUS lens=${lens.id} point=${lens.focus} perLens=$perLens trigger=$trigger " +
                "physicalKeys=${physicalKeys.size}")
        } catch (e: Exception) {
            Log.w(TAG, "focus", e)
            message("Focus failed: ${e.message}")
        }
    }

    private fun showTicks() {
        lenses.forEach { lens ->
            lens.tick.text = if (lens.ticked) "✓" else ""
            lens.tick.background = GradientDrawable().apply {
                cornerRadius = dp(4).toFloat()
                setColor(if (lens.ticked) 0xFFC62828.toInt() else 0xFF444444.toInt())
            }
        }
    }

    private fun message(text: String) {
        Log.i(TAG, text)
        runOnUiThread { status.text = text }
    }

    private fun openWhenReady() {
        val h = handler ?: return
        if (camera != null || lenses.any { !it.texture.isAvailable }) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(CameraManager::class.java)
        try {
            val logical = manager.getCameraCharacteristics(LOGICAL)
            val physical = logical.physicalCameraIds
            if (!lenses.all { it.id in physical }) {
                message("This phone's camera $LOGICAL has no lenses ${lenses.joinToString { it.id }}")
                return
            }
            for (lens in lenses) {
                val c = manager.getCameraCharacteristics(lens.id)
                lens.characteristics = c
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: error("no stream map for ${lens.id}")
                lens.rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                // Viewfinder: the largest 4:3 preview size up to 1440 wide (three of them stream at once).
                lens.previewSize = map.getOutputSizes(SurfaceTexture::class.java)
                    ?.filter { it.width <= 1440 && it.width * 3 == it.height * 4 }
                    ?.maxByOrNull { it.width.toLong() * it.height }
                    ?: Size(1280, 960)
            }
            manager.openCamera(LOGICAL, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    openAttempts = 0
                    createSession(device)
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    camera = null
                    message("Camera disconnected")
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    camera = null
                    // Opened from the main camera's lens bar, its camera is still closing (in use / too many
                    // cameras): try again for a few seconds.
                    if ((error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                            error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE) && retryOpen()) return
                    message("Camera error $error")
                }
            }, h)
        } catch (e: android.hardware.camera2.CameraAccessException) {
            if (retryOpen()) return
            Log.w(TAG, "open", e)
            message("Open failed: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "open", e)
            message("Open failed: ${e.message}")
        }
    }

    /** Another open in 300 ms, up to 10 times; false once they are used up. */
    private fun retryOpen(): Boolean {
        val h = handler ?: return false
        if (++openAttempts > 10) return false
        Log.i(TAG, "MULTI_OPEN_RETRY attempt=$openAttempts")
        message("Waiting for the camera...")
        h.postDelayed({ openWhenReady() }, 300)
        return true
    }

    private fun createSession(device: CameraDevice) {
        val h = handler ?: return
        try {
            val outputs = mutableListOf<OutputConfiguration>()
            for (lens in lenses) {
                val size = lens.previewSize ?: continue
                val st = lens.texture.surfaceTexture ?: continue
                st.setDefaultBufferSize(size.width, size.height)
                val preview = Surface(st)
                lens.preview = preview
                outputs += OutputConfiguration(preview).apply { setPhysicalCameraId(lens.id) }
                val raw = lens.rawSize ?: continue
                val reader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 2)
                reader.setOnImageAvailableListener({ r ->
                    r.acquireNextImage()?.let { image -> lens.pending?.close(); lens.pending = image }
                }, h)
                lens.rawReader = reader
                outputs += OutputConfiguration(reader.surface).apply { setPhysicalCameraId(lens.id) }
            }
            val executor = Executor { h.post(it) }
            device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        startPreview(device, s)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) = message("The camera refused the three-lens session")
                }))
        } catch (e: Exception) {
            Log.w(TAG, "session", e)
            message("Session failed: ${e.message}")
        }
    }

    private fun startPreview(device: CameraDevice, s: CameraCaptureSession) {
        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            lenses.forEach { lens -> lens.preview?.let { addTarget(it) } }
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }.build()
        previewRequest = request
        framesSinceNs = System.nanoTime()
        s.setRepeatingRequest(request, readout, handler)
        message("${lenses.size} lenses live")
        Log.i(TAG, "MULTI_LIVE " + lenses.joinToString(" ") { "${it.id}:preview=${it.previewSize}:raw=${it.rawSize}" })
    }

    /** Per-lens ISO and shutter from the physical results, and the frame rate, in the fourth tile. */
    private val readout = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            val physical = result.physicalCameraTotalResults
            for (lens in lenses) {
                val p = physical[lens.id] ?: continue
                p.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lens.iso = it }
                p.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lens.exposureNs = it }
            }
            frames++
            val now = System.nanoTime()
            if (now - framesSinceNs >= 1_000_000_000L) {
                fps = frames * 1e9 / (now - framesSinceNs)
                frames = 0
                framesSinceNs = now
                val text = lenses.joinToString("\n") { lens ->
                    val shutter = if (lens.exposureNs > 0) "1/${(1e9 / lens.exposureNs).toInt()}" else "-"
                    "${lens.label}  ISO ${lens.iso}  $shutter"
                } + "\n\n${"%.1f".format(Locale.US, fps)} fps"
                runOnUiThread { info.text = text }
            }
        }
    }

    private fun shoot() {
        val s = session ?: return
        val device = camera ?: return
        val h = handler ?: return
        if (shooting) return
        val chosen = lenses.filter { it.ticked && it.rawReader != null }
        if (chosen.isEmpty()) return
        shooting = true
        message("Taking ${chosen.size} DNG...")
        chosen.forEach { it.pending?.close(); it.pending = null }
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                lenses.forEach { lens -> lens.preview?.let { addTarget(it) } }
                chosen.forEach { lens -> lens.rawReader?.let { addTarget(it.surface) } }
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build()
            val rotation = deviceRotationDegrees
            s.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s2: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    waitForImages(chosen, result, rotation, System.nanoTime())
                }
                override fun onCaptureFailed(s2: CameraCaptureSession, r: CaptureRequest,
                                             failure: android.hardware.camera2.CaptureFailure) {
                    shooting = false
                    message("Capture failed (${failure.reason})")
                }
            }, h)
        } catch (e: Exception) {
            shooting = false
            Log.w(TAG, "shoot", e)
            message("Capture failed: ${e.message}")
        }
    }

    /** The RAW images arrive on their own readers, about when the result does: wait up to 2 s for all of them. */
    private fun waitForImages(chosen: List<Lens>, result: TotalCaptureResult, rotation: Int, sinceNs: Long) {
        val h = handler ?: return
        if (chosen.any { it.pending == null } && System.nanoTime() - sinceNs < 2_000_000_000L) {
            h.postDelayed({ waitForImages(chosen, result, rotation, sinceNs) }, 10)
            return
        }
        val taken = chosen.mapNotNull { lens -> lens.pending?.let { image -> lens.pending = null; lens to image } }
        val missing = chosen.size - taken.size
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        (ioHandler ?: h).post {
            val saved = mutableListOf<Pair<android.net.Uri, String>>()
            for ((lens, image) in taken) {
                try {
                    saved += save(lens, image, result, rotation, stamp)
                } catch (e: Exception) {
                    Log.w(TAG, "save ${lens.id}", e)
                } finally {
                    image.close()
                }
            }
            shooting = false
            // The three JPEGs go to the Renderer in one batch, so they all come even if Rawr is left meanwhile.
            if (saved.isNotEmpty()) LoficJpegQueue.addAll(this, saved)
            message("Saved ${saved.size} DNG" + (if (missing > 0) " ($missing lens(es) sent no RAW)" else "") +
                (if (saved.isNotEmpty()) ". " + LoficJpegQueue.userHint(this) else ""))
            Log.i(TAG, "MULTI_SAVED " + saved.joinToString(" ") { it.second } + " missing=$missing")
        }
    }

    private fun save(lens: Lens, image: Image, result: TotalCaptureResult, rotation: Int,
                     stamp: String): Pair<android.net.Uri, String> {
        val c = lens.characteristics ?: error("no characteristics")
        val physical = result.physicalCameraTotalResults[lens.id] ?: error("no result for ${lens.id}")
        val name = "RAWR_${stamp}_MULTI_${lens.label.replace(".", "")}.dng"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: error("MediaStore insert failed")
        try {
            DngCreator(c, physical).use { dng ->
                // The TIFF orientation values are the EXIF ones (1, 3, 6, 8).
                dng.setOrientation(LoficSaver.tiffOrientation(c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, rotation))
                contentResolver.openOutputStream(uri)?.use { out ->
                    BufferedOutputStream(out, 1 shl 20).use { dng.writeImage(it, image) }
                } ?: error("no output stream")
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        return uri to name
    }

    private fun closeCamera() {
        try { session?.close() } catch (ignored: Exception) {}
        session = null
        try { camera?.close() } catch (ignored: Exception) {}
        camera = null
        for (lens in lenses) {
            lens.pending?.close()
            lens.pending = null
            lens.rawReader?.close()
            lens.rawReader = null
            lens.preview?.release()
            lens.preview = null
        }
        shooting = false
    }

    private companion object {
        const val TAG = "RawrMulti"
        const val LOGICAL = "0"
        // Xiaomi 17 Ultra: the logical camera 0's physical cameras, in grid order.
        val PHYSICAL = listOf("3" to "0.6x", "2" to "1x", "4" to "3.2x")
    }
}
