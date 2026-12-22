package com.example.smartcam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.MotionEvent
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

data class Setup(val front: Boolean, val best: Boolean = false, val ev: Float = 0f,
                 val zoom: Float = 1f, val mode: Int = ExtensionMode.NONE)

class MainActivity : ComponentActivity() {
    private val tuned = linkedMapOf(
        "Selfie" to Setup(true, true, -0.3f, 1f, ExtensionMode.HDR),
        "Portrait" to Setup(false, true, 0f, 2f, ExtensionMode.BOKEH),
        "Daylight" to Setup(false, true, -0.3f, 1f, ExtensionMode.HDR),
        "Night" to Setup(false, true, 0f, 1f, ExtensionMode.NIGHT))
    private var scene = "Selfie"
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private lateinit var view: PreviewView
    private lateinit var info: TextView
    private lateinit var keep: Button
    private lateinit var provider: ProcessCameraProvider
    private lateinit var extensions: ExtensionsManager
    private val prefs by lazy { getSharedPreferences("kept", MODE_PRIVATE) }
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else info.text = "Camera permission is needed. Allow it in Settings."
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        view = PreviewView(this)
        info = TextView(this).apply { setPadding(24, 16, 24, 16) }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true }
        root.addView(info)
        root.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
        fun row() = LinearLayout(this).also { root.addView(it) }
        fun LinearLayout.button(label: String, action: () -> Unit) = Button(context).also {
            it.text = label
            it.setOnClickListener { if (camera != null) action() }
            addView(it, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val scenes = row()
        tuned.keys.forEach { name -> scenes.button(name) { scene = name; showSaved() } }
        val actions = row()
        actions.button("Optimize") { apply(tuned.getValue(scene), true) }
        keep = actions.button("Keep") {
            prefs.edit().putBoolean(scene, true).apply()
            keep.isEnabled = false
            toast("Saved for $scene")
        }
        actions.button("Revert") {
            prefs.edit().remove(scene).apply()
            apply(Setup(tuned.getValue(scene).front), false)
        }
        row().button("Take photo") { shoot() }
        setContentView(root)

        view.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val point = view.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                v.performClick()
            }
            true
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start()
        else ask.launch(Manifest.permission.CAMERA)
    }

    private fun start() {
        val main = ContextCompat.getMainExecutor(this)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            val ext = ExtensionsManager.getInstanceAsync(this, provider)
            ext.addListener({ extensions = ext.get(); showSaved() }, main)
        }, main)
    }

    private fun showSaved() {
        val best = tuned.getValue(scene)
        apply(if (prefs.getBoolean(scene, false)) best else Setup(best.front), false)
    }

    private fun apply(s: Setup, pending: Boolean) {
        var selector = if (s.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            val extended = s.mode != ExtensionMode.NONE && extensions.isExtensionAvailable(selector, s.mode)
            if (extended) selector = extensions.getExtensionEnabledCameraSelector(selector, s.mode)
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
            val still = ImageCapture.Builder().setCaptureMode(
                if (s.best) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
            provider.unbindAll()
            val cam = provider.bindToLifecycle(this, selector, preview, still)
            camera = cam
            capture = still

            val exposure = cam.cameraInfo.exposureState
            var ev = 0f
            if (exposure.isExposureCompensationSupported) {
                val step = exposure.exposureCompensationStep.toFloat()
                val range = exposure.exposureCompensationRange
                val index = (s.ev / step).roundToInt().coerceIn(range.lower, range.upper)
                cam.cameraControl.setExposureCompensationIndex(index)
                ev = index * step
            }
            val limits = cam.cameraInfo.zoomState.value
            val zoom = s.zoom.coerceIn(limits?.minZoomRatio ?: 1f, limits?.maxZoomRatio ?: 1f)
            cam.cameraControl.setZoomRatio(zoom)

            val enhance = when {
                s.mode == ExtensionMode.NONE -> "off"
                extended -> "on"
                else -> "not available on this phone"
            }
            info.text = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n" +
                "$scene: ${if (s.best) "max quality" else "original"}, " +
                "exposure ${"%.1f".format(ev)} EV, zoom ${"%.1f".format(zoom)}x, enhancement $enhance"
            keep.isEnabled = pending
        } catch (e: Exception) {
            camera = null
            info.text = "Could not start camera: ${e.message}"
        }
    }

    private fun shoot() {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "SmartCam_${System.currentTimeMillis()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/SmartCam")
        }
        val options = ImageCapture.OutputFileOptions.Builder(
            contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
        capture?.takePicture(options, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) = toast("Photo saved")
                override fun onError(e: ImageCaptureException) = toast("Failed: ${e.message}")
            })
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
