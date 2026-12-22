package com.example.smartcam

import android.Manifest
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import android.app.AlertDialog
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CaptureRequest as CR
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import org.json.JSONArray
import org.json.JSONObject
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
    private var pendingAi: JSONObject? = null
    private var quality = 95
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private lateinit var previewView: PreviewView
    private lateinit var webView: WebView
    private lateinit var info: TextView
    private lateinit var keep: Button
    private lateinit var provider: ProcessCameraProvider
    private lateinit var extensions: ExtensionsManager
    private val prefs by lazy { getSharedPreferences("kept", MODE_PRIVATE) }

    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else info.text = "Camera permission is needed. Allow it in Settings."
    }

    // Camera2 parameters the AI may recommend: JSON name -> request key and supported-values characteristic.
    private val choices = mapOf(
        "whiteBalance" to (CR.CONTROL_AWB_MODE to CC.CONTROL_AWB_AVAILABLE_MODES),
        "antiBanding" to (CR.CONTROL_AE_ANTIBANDING_MODE to CC.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES),
        "edge" to (CR.EDGE_MODE to CC.EDGE_AVAILABLE_EDGE_MODES),
        "noiseReduction" to (CR.NOISE_REDUCTION_MODE to CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
        "colorEffect" to (CR.CONTROL_EFFECT_MODE to CC.CONTROL_AVAILABLE_EFFECTS),
        "opticalStabilization" to (CR.LENS_OPTICAL_STABILIZATION_MODE to CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION))

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)

        previewView = PreviewView(this)
        webView = WebView(this).apply {
            visibility = View.GONE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        info = TextView(this).apply { setPadding(24, 16, 24, 16) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        root.addView(info)
        root.addView(previewView, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))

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
        keep = actions.button("Keep") { keepPending() }
        actions.button("Import clipboard") { importClipboard() }
        row().button("Claude / Camera") { toggleClaudeAndCamera() }
        row().button("Revert") { revert() }
        row().button("Take photo") { shoot() }

        setContentView(root)
        keep.isEnabled = false

        previewView.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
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

    private fun capabilities(cam: Camera): JSONObject {
        val c = Camera2CameraInfo.from(cam.cameraInfo)
        val o = JSONObject()
        choices.forEach { (name, pair) ->
            c.getCameraCharacteristic(pair.second)?.let { o.put(name, JSONArray(it.toList())) }
        }
        val e = cam.cameraInfo.exposureState
        o.put("exposureSupported", e.isExposureCompensationSupported)
        o.put("evMin", (e.exposureCompensationRange.lower * e.exposureCompensationStep.toFloat()).toDouble())
        o.put("evMax", (e.exposureCompensationRange.upper * e.exposureCompensationStep.toFloat()).toDouble())
        cam.cameraInfo.zoomState.value?.let {
            o.put("zoomMin", it.minZoomRatio.toDouble()).put("zoomMax", it.maxZoomRatio.toDouble())
        }
        o.put("hasFlash", cam.cameraInfo.hasFlashUnit())
        return o
    }

    /** Build a user-controlled Claude prompt. No API call, page scraping, or JS injection is used. */
    private fun optimize() {
        val cam = camera ?: return
        val askedScene = scene
        val front = tuned.getValue(askedScene).front
        val caps = capabilities(cam)
        val prompt = """
            You are optimizing Android Camera2 photo settings.
            Phone: ${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}).
            Scene: $askedScene; camera: ${if (front) "front" else "back"}.
            Device capabilities (only recommend values present in these lists):
            $caps

            Recommend natural, professional photographic settings for this phone and scene.
            Do not invent Camera2 integer values. Use only supported values shown above.
            Return one JSON object (no markdown required) with these optional keys:
            ev (number, within evMin/evMax), zoom (number, within zoomMin/zoomMax),
            flash (one of off/on/auto; only on/auto if hasFlash is true), jpegQuality (integer 1-100),
            whiteBalance, antiBanding, edge, noiseReduction, colorEffect, opticalStabilization
            (integers from their corresponding supported arrays), and reason (string, max 60 words).
            Include only settings you can recommend confidently. Do not include unsupported keys or values.
        """.trimIndent()

        pendingAi = null
        keep.isEnabled = false
        val claudeUrl = Uri.parse("https://claude.ai/new")
            .buildUpon().appendQueryParameter("q", prompt).build().toString()
        showClaude()
        webView.loadUrl(claudeUrl)
        info.text = "Claude is ready with the current $askedScene camera capabilities. Review the prompt and submit it yourself. After Claude responds, copy its JSON/text and tap Import clipboard."
    }

    private fun showClaude() {
        previewView.visibility = View.GONE
        webView.visibility = View.VISIBLE
    }

    private fun showCamera() {
        webView.visibility = View.GONE
        previewView.visibility = View.VISIBLE
    }

    private fun toggleClaudeAndCamera() {
        if (webView.visibility == View.VISIBLE) showCamera() else showClaude()
    }

    /** Read clipboard only in response to the user's explicit Import clipboard tap. */
    private fun importClipboard() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        if (clip == null || clip.itemCount == 0) {
            toast("Copy Claude's response first, then tap Import clipboard")
            return
        }
        val pasted = buildString {
            for (i in 0 until clip.itemCount) {
                if (isNotEmpty()) append('\n')
                append(clip.getItemAt(i).coerceToText(this@MainActivity))
            }
        }
        val jsonText = extractJsonObject(pasted)
        if (jsonText == null) {
            showImportError("No JSON object was found in the clipboard. Copy Claude's complete response, including the JSON object.")
            return
        }
        val parsed = runCatching { JSONObject(jsonText) }.getOrElse {
            showImportError("The JSON could not be parsed: ${it.message}")
            return
        }
        val sanitized = validateRecommendation(parsed)
        if (sanitized.first.length() == 0) {
            showImportError("No valid camera settings were found. Check that the response uses the requested keys and supported values.\n\n${sanitized.second.joinToString("\n")}")
            return
        }
        review(sanitized.first, sanitized.second)
    }

    /** Extract the first balanced JSON object, ignoring braces inside quoted strings. */
    private fun extractJsonObject(source: String): String? {
        val start = source.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until source.length) {
            val ch = source[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return source.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    /** Keep only correctly typed, device-supported settings; clamp EV/zoom to this camera's limits. */
    private fun validateRecommendation(input: JSONObject): Pair<JSONObject, List<String>> {
        val cam = camera ?: return JSONObject() to listOf("Camera is not available.")
        val caps = capabilities(cam)
        val clean = JSONObject()
        val warnings = mutableListOf<String>()

        fun numeric(key: String): Double? {
            val value = input.opt(key)
            return if (value is Number) value.toDouble().takeIf { it.isFinite() } else null
        }

        val evValue = numeric("ev")
        if (evValue != null) {
            if (!caps.optBoolean("exposureSupported")) {
                warnings += "EV ignored: exposure compensation is not supported."
            } else {
                val bounded = evValue.coerceIn(caps.optDouble("evMin"), caps.optDouble("evMax"))
                if (bounded != evValue) warnings += "EV adjusted to the device-supported range."
                clean.put("ev", bounded)
            }
        } else if (input.has("ev")) {
            warnings += "EV ignored: expected a number."
        }

        val zoomValue = numeric("zoom")
        if (zoomValue != null) {
            val min = caps.optDouble("zoomMin", 1.0)
            val max = caps.optDouble("zoomMax", 1.0)
            val bounded = zoomValue.coerceIn(min, max)
            if (bounded != zoomValue) warnings += "Zoom adjusted to the device-supported range."
            clean.put("zoom", bounded)
        } else if (input.has("zoom")) {
            warnings += "Zoom ignored: expected a number."
        }

        if (input.has("flash")) {
            val flash = input.optString("flash", "").lowercase()
            when (flash) {
                "off" -> clean.put("flash", "off")
                "on", "auto" -> if (caps.optBoolean("hasFlash")) clean.put("flash", flash)
                    else warnings += "Flash '$flash' ignored: this camera has no flash."
                else -> warnings += "Flash ignored: expected off, on, or auto."
            }
        }

        if (input.has("jpegQuality")) {
            val q = numeric("jpegQuality")
            if (q != null && q % 1.0 == 0.0 && q in 1.0..100.0) clean.put("jpegQuality", q.toInt())
            else warnings += "JPEG quality ignored: expected an integer from 1 to 100."
        }

        choices.forEach { (name, pair) ->
            if (input.has(name)) {
                val raw = input.opt(name)
                val value = (raw as? Number)?.toInt()
                val supported = Camera2CameraInfo.from(cam.cameraInfo).getCameraCharacteristic(pair.second)
                if (value == null) warnings += "$name ignored: expected an integer."
                else if (supported?.contains(value) == true) clean.put(name, value)
                else warnings += "$name ignored: $value is not supported by this camera."
            }
        }

        input.optString("reason", "").takeIf { it.isNotBlank() }?.let {
            clean.put("reason", it.take(400))
        }
        return clean to warnings
    }

    private fun review(ai: JSONObject, warnings: List<String>) {
        pendingAi = ai
        keep.isEnabled = true
        val labels = listOf(
            "ev" to "Exposure compensation (EV)", "zoom" to "Zoom", "flash" to "Flash",
            "jpegQuality" to "JPEG quality", "whiteBalance" to "White balance",
            "antiBanding" to "Anti-banding", "edge" to "Edge processing",
            "noiseReduction" to "Noise reduction", "colorEffect" to "Color effect",
            "opticalStabilization" to "Optical stabilization")
        val details = labels.filter { ai.has(it.first) }.joinToString("\n") {
            "${it.second}: ${ai.get(it.first)}"
        }
        val reason = ai.optString("reason", "No explanation provided.")
        val warningText = if (warnings.isEmpty()) "" else "\n\nValidation notes:\n• " + warnings.joinToString("\n• ")
        AlertDialog.Builder(this)
            .setTitle("Claude recommendations – $scene")
            .setMessage("$details\n\nReason: $reason$warningText\n\nSettings will be applied only when you tap Keep.")
            .setPositiveButton("Keep") { _, _ -> keepPending() }
            .setNegativeButton("Cancel") { _, _ -> pendingAi = null; keep.isEnabled = false; showSaved() }
            .show()
    }

    private fun keepPending() {
        val ai = pendingAi ?: run {
            toast("Import a Claude recommendation first")
            return
        }
        // Merge with the last saved recommendation so omitted fields retain their previous values.
        val merged = prefs.getString("ai_$scene", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        ai.keys().forEach { key -> merged.put(key, ai.get(key)) }

        val base = tuned.getValue(scene)
        val setup = base.copy(
            ev = if (merged.has("ev")) merged.optDouble("ev").toFloat() else base.ev,
            zoom = if (merged.has("zoom")) merged.optDouble("zoom").toFloat() else base.zoom)
        apply(setup, true)
        applyExtras(merged)
        prefs.edit().putString("ai_$scene", merged.toString()).apply()
        pendingAi = null
        keep.isEnabled = false
        showCamera()
        toast("Settings applied and saved for $scene")
    }

    private fun applyExtras(ai: JSONObject) {
        val cam = camera ?: return
        val info2 = Camera2CameraInfo.from(cam.cameraInfo)
        val options = CaptureRequestOptions.Builder()
        choices.forEach { (name, pair) ->
            if (ai.has(name)) {
                val value = ai.optInt(name, -1)
                if (info2.getCameraCharacteristic(pair.second)?.contains(value) == true)
                    options.setCaptureRequestOption(pair.first, value)
            }
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build())
        if (ai.has("flash")) {
            capture?.flashMode = when (ai.optString("flash")) {
                "on" -> ImageCapture.FLASH_MODE_ON
                "auto" -> ImageCapture.FLASH_MODE_AUTO
                else -> ImageCapture.FLASH_MODE_OFF
            }
        }
        if (ai.has("jpegQuality")) quality = ai.optInt("jpegQuality", quality).coerceIn(1, 100)
    }

    private fun revert() {
        prefs.edit().remove("ai_$scene").apply()
        pendingAi = null
        keep.isEnabled = false
        showSaved()
        toast("Restored default settings for $scene")
    }

    private fun showSaved() {
        pendingAi = null
        if (::keep.isInitialized) keep.isEnabled = false
        val saved = prefs.getString("ai_$scene", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val best = tuned.getValue(scene)
        if (saved == null) apply(Setup(best.front), false) else {
            apply(best.copy(
                ev = if (saved.has("ev")) saved.optDouble("ev").toFloat() else best.ev,
                zoom = if (saved.has("zoom")) saved.optDouble("zoom").toFloat() else best.zoom), false)
            applyExtras(saved)
        }
    }

    private fun apply(s: Setup, pending: Boolean) {
        var selector = if (s.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            val extended = s.mode != ExtensionMode.NONE && extensions.isExtensionAvailable(selector, s.mode)
            if (extended) selector = extensions.getExtensionEnabledCameraSelector(selector, s.mode)
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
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
            if (::keep.isInitialized && !pending) keep.isEnabled = false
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

    private fun showImportError(message: String) {
        AlertDialog.Builder(this).setTitle("Could not import Claude response")
            .setMessage(message).setPositiveButton("OK", null).show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
