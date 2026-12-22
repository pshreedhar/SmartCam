package com.example.smartcam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.MotionEvent
import android.widget.*
import android.app.AlertDialog
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CaptureRequest as CR
import android.text.InputType
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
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
    private var busy = false
    private var pendingAi: JSONObject? = null
    private var quality = 95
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
        actions.button("Optimize") { optimize() }
        keep = actions.button("Keep") { save(pendingAi) }
        actions.button("Revert") { revert() }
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

    // Camera2 parameters the AI may set: JSON name -> (request key, list of supported values)
    private val choices = mapOf(
        "whiteBalance" to (CR.CONTROL_AWB_MODE to CC.CONTROL_AWB_AVAILABLE_MODES),
        "antiBanding" to (CR.CONTROL_AE_ANTIBANDING_MODE to CC.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES),
        "edge" to (CR.EDGE_MODE to CC.EDGE_AVAILABLE_EDGE_MODES),
        "noiseReduction" to (CR.NOISE_REDUCTION_MODE to CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
        "colorEffect" to (CR.CONTROL_EFFECT_MODE to CC.CONTROL_AVAILABLE_EFFECTS),
        "opticalStabilization" to (CR.LENS_OPTICAL_STABILIZATION_MODE to CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION))

    private fun capabilities(cam: Camera): JSONObject {
        val c = Camera2CameraInfo.from(cam.cameraInfo)
        val o = JSONObject()
        choices.forEach { (name, pair) ->
            c.getCameraCharacteristic(pair.second)?.let { o.put(name, org.json.JSONArray(it.toList())) }
        }
        val e = cam.cameraInfo.exposureState
        o.put("evMin", (e.exposureCompensationRange.lower * e.exposureCompensationStep.toFloat()).toDouble())
        o.put("evMax", (e.exposureCompensationRange.upper * e.exposureCompensationStep.toFloat()).toDouble())
        cam.cameraInfo.zoomState.value?.let {
            o.put("zoomMin", it.minZoomRatio.toDouble()).put("zoomMax", it.maxZoomRatio.toDouble())
        }
        o.put("hasFlash", cam.cameraInfo.hasFlashUnit())
        return o
    }

    private fun askKey() {
        val box = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle("Gemini API key").setView(box)
            .setPositiveButton("Save") { _, _ -> prefs.edit().putString("gemini_key", box.text.toString().trim()).apply() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun optimize() {
        val cam = camera ?: return
        val key = prefs.getString("gemini_key", "").orEmpty()
        if (key.isEmpty()) return askKey()
        if (busy) return
        busy = true
        toast("Asking AI...")
        val asked = scene
        val front = tuned.getValue(asked).front
        val prompt = "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}. " +
            "Scene: $asked, ${if (front) "front" else "back"} camera. Capabilities (Android Camera2 values): " +
            "${capabilities(cam)}. Recommend natural, professional photo settings using only supported values. " +
            "Reply with JSON only, with keys: ev, zoom, flash (off/on/auto), jpegQuality (1-100), " +
            "${choices.keys.joinToString()} (integers), and reason (under 60 words)."
        thread {
            val result = runCatching {
                val body = JSONObject()
                    .put("contents", org.json.JSONArray().put(
                        JSONObject().put("role", "user").put("parts",
                            org.json.JSONArray().put(JSONObject().put("text", prompt)))))
                    .put("generationConfig", JSONObject()
                        .put("temperature", 0.2)
                        .put("maxOutputTokens", 1200)
                        .put("responseMimeType", "application/json"))
                val http = URL(
                    "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent"
                ).openConnection() as HttpURLConnection
                http.requestMethod = "POST"
                http.connectTimeout = 15000
                http.readTimeout = 60000
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                http.setRequestProperty("x-goog-api-key", key)
                http.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val responseCode = http.responseCode
                val responseText = (if (responseCode in 200..299) http.inputStream else http.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (responseCode !in 200..299)
                    error("Gemini HTTP $responseCode: $responseText")
                val candidate = JSONObject(responseText).getJSONArray("candidates").getJSONObject(0)
                val parts = candidate.getJSONObject("content").getJSONArray("parts")
                val generatedText = (0 until parts.length()).map { parts.getJSONObject(it) }
                    .filter { it.has("text") }.joinToString("") { it.getString("text") }
                val start = generatedText.indexOf('{')
                val end = generatedText.lastIndexOf('}')
                if (start < 0 || end <= start) error("Gemini returned no valid JSON: $generatedText")
                JSONObject(generatedText.substring(start, end + 1))
            }
            runOnUiThread {
                busy = false
                if (isDestroyed || scene != asked) return@runOnUiThread
                result.onSuccess { review(it) }.onFailure {
                    AlertDialog.Builder(this).setTitle("AI request failed").setMessage(it.message)
                        .setPositiveButton("OK", null).setNeutralButton("Change key") { _, _ -> askKey() }.show()
                }
            }
        }
    }

    private fun review(ai: JSONObject) {
        val base = tuned.getValue(scene)
        apply(base.copy(ev = ai.optDouble("ev", 0.0).toFloat(), zoom = ai.optDouble("zoom", 1.0).toFloat()), true)
        applyExtras(ai)
        val list = ai.keys().asSequence().joinToString("\n") { "$it: ${ai.get(it)}" }
        AlertDialog.Builder(this).setTitle("AI settings for $scene").setMessage(list)
            .setPositiveButton("Keep") { _, _ -> save(ai) }
            .setNegativeButton("Revert") { _, _ -> revert() }
            .setNeutralButton("Preview", null).show()
        pendingAi = ai
    }

    private fun applyExtras(ai: JSONObject) {
        val cam = camera ?: return
        val info2 = Camera2CameraInfo.from(cam.cameraInfo)
        val options = CaptureRequestOptions.Builder()
        choices.forEach { (name, pair) ->
            val value = ai.optInt(name, -1)
            if (info2.getCameraCharacteristic(pair.second)?.contains(value) == true)
                options.setCaptureRequestOption(pair.first, value)
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build())
        capture?.flashMode = when (ai.optString("flash")) {
            "on" -> ImageCapture.FLASH_MODE_ON
            "auto" -> ImageCapture.FLASH_MODE_AUTO
            else -> ImageCapture.FLASH_MODE_OFF
        }
        quality = ai.optInt("jpegQuality", 95).coerceIn(1, 100)
    }

    private fun save(ai: JSONObject?) {
        if (ai == null) return
        prefs.edit().putString("ai_$scene", ai.toString()).apply()
        keep.isEnabled = false
        toast("Saved for $scene")
    }

    private fun revert() {
        prefs.edit().remove("ai_$scene").apply()
        pendingAi = null
        apply(Setup(tuned.getValue(scene).front), false)
    }

    private fun showSaved() {
        pendingAi = null
        val saved = prefs.getString("ai_$scene", null)?.let { JSONObject(it) }
        val best = tuned.getValue(scene)
        if (saved == null) apply(Setup(best.front), false) else {
            apply(best.copy(ev = saved.optDouble("ev", 0.0).toFloat(), zoom = saved.optDouble("zoom", 1.0).toFloat()), false)
            applyExtras(saved)
        }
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
            Camera2CameraControl.from(cam.cameraControl).clearCaptureRequestOptions()
            quality = 95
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
        // JPEG quality chosen by the AI
        camera?.let {
            Camera2CameraControl.from(it.cameraControl).addCaptureRequestOptions(
                CaptureRequestOptions.Builder().setCaptureRequestOption(CR.JPEG_QUALITY, quality.toByte()).build())
        }
        capture?.takePicture(options, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) = toast("Photo saved")
                override fun onError(e: ImageCaptureException) = toast("Failed: ${e.message}")
            })
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
