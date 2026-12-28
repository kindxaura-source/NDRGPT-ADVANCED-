package com.vansh.freemind.vision.camera

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import java.util.Locale
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** Camera Vision: on-device OCR, object, face, scene-label and QR/barcode analysis. */
class NDRGPTVisionActivity : AppCompatActivity() {
    private var visionTts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private lateinit var preview: PreviewView
    private lateinit var result: TextView
    private var capture: ImageCapture? = null
    private var mode = "scene"

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else result.text = "Camera permission is required to use Vision."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(com.vansh.freemind.R.layout.activity_ndrgpt_vision)
        preview = findViewById(com.vansh.freemind.R.id.visionPreview)
        result = findViewById(com.vansh.freemind.R.id.visionResult)
        initVisionVoice()
        findViewById<TextView>(com.vansh.freemind.R.id.visionClose).setOnClickListener { finish() }
        bindMode(com.vansh.freemind.R.id.visionText, "ocr")
        bindMode(com.vansh.freemind.R.id.visionObjects, "objects")
        bindMode(com.vansh.freemind.R.id.visionFaces, "faces")
        bindMode(com.vansh.freemind.R.id.visionScene, "scene")
        bindMode(com.vansh.freemind.R.id.visionQr, "barcode")
        findViewById<TextView>(com.vansh.freemind.R.id.visionCapture).setOnClickListener { analyze() }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun bindMode(id: Int, value: String) {
        findViewById<TextView>(id).setOnClickListener {
            mode = value
            result.text = "Vision mode: ${value.uppercase()}. Point the camera and tap Capture."
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val previewUseCase = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                capture = imageCapture
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, imageCapture)
            } catch (e: Exception) {
                result.text = "Camera could not start: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze() {
        val imageCapture = capture ?: run { result.text = "Camera is starting. Try again in a moment."; return }
        result.text = "Analyzing camera frame…"
        imageCapture.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            @ExperimentalGetImage
            override fun onCaptureSuccess(image: androidx.camera.core.ImageProxy) {
                lifecycleScope.launch {
                    try {
                        val media = image.image ?: run { result.text = "Camera frame unavailable."; return@launch }
                        val input = InputImage.fromMediaImage(media, image.imageInfo.rotationDegrees)
                        val answer = withContext(Dispatchers.Default) {
                            when (mode) {
                                "ocr" -> recognizeText(input)
                                "objects" -> detectObjects(input)
                                "faces" -> detectFaces(input)
                                "barcode" -> scanCodes(input)
                                else -> listOf(labelScene(input), detectObjects(input), detectFaces(input), scanCodes(input), recognizeText(input))
                                    .filter { it.isNotBlank() && !it.startsWith("No ") && !it.startsWith("I couldn't") }
                                    .joinToString("\n")
                                    .ifBlank { "No clear text, objects, faces or codes were detected in this frame." }
                            }
                        }
                        result.text = answer
                        speakVisionResult(answer)
                    } catch (e: Exception) {
                        result.text = "Vision analysis failed: ${e.message ?: "unknown error"}"
                    } finally {
                        image.close()
                    }
                }
            }
            override fun onError(exception: ImageCaptureException) {
                result.text = "Capture failed: ${exception.message}"
            }
        })
    }

    private suspend fun recognizeText(image: InputImage): String = suspendCancellableCoroutine { c ->
        val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        client.process(image).addOnSuccessListener { v ->
            client.close()
            c.resume(v.text.trim().ifBlank { "No readable text found." })
        }.addOnFailureListener { e -> client.close(); c.resume("Text recognition failed: ${e.message}") }
    }

    private suspend fun detectObjects(image: InputImage): String = suspendCancellableCoroutine { c ->
        val options = ObjectDetectorOptions.Builder().setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
            .enableMultipleObjects().enableClassification().build()
        val client = ObjectDetection.getClient(options)
        client.process(image).addOnSuccessListener { found ->
            client.close()
            val labels = found.mapNotNull { it.labels.maxByOrNull { label -> label.confidence }?.text }.distinct()
            c.resume(if (found.isEmpty()) "No distinct objects detected." else "Objects: ${labels.ifEmpty { listOf("${found.size} object(s)") }.joinToString(", ")}.")
        }.addOnFailureListener { e -> client.close(); c.resume("Object detection failed: ${e.message}") }
    }

    private suspend fun detectFaces(image: InputImage): String = suspendCancellableCoroutine { c ->
        val options = FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST).enableTracking().build()
        val client = FaceDetection.getClient(options)
        client.process(image).addOnSuccessListener { faces ->
            client.close()
            c.resume(if (faces.isEmpty()) "No face detected." else "Detected ${faces.size} face(s). Face detection does not identify who a person is.")
        }.addOnFailureListener { e -> client.close(); c.resume("Face detection failed: ${e.message}") }
    }

    private suspend fun labelScene(image: InputImage): String = suspendCancellableCoroutine { c ->
        val client = ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
        client.process(image).addOnSuccessListener { labels ->
            client.close()
            c.resume(if (labels.isEmpty()) "No clear scene labels found." else "Scene: " + labels.sortedByDescending { it.confidence }.take(5).joinToString(", ") { it.text })
        }.addOnFailureListener { e -> client.close(); c.resume("Scene labeling failed: ${e.message}") }
    }

    private suspend fun scanCodes(image: InputImage): String = suspendCancellableCoroutine { c ->
        val client = BarcodeScanning.getClient()
        client.process(image).addOnSuccessListener { codes ->
            client.close()
            c.resume(if (codes.isEmpty()) "No QR or barcode found." else "Codes: " + codes.joinToString("; ") { it.rawValue ?: "Unreadable code" })
        }.addOnFailureListener { e -> client.close(); c.resume("Code scan failed: ${e.message}") }
    }

    private fun initVisionVoice() {
        visionTts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                applySelectedVoiceLanguage()
                pendingSpeech?.let { speakVisionResult(it) }
                pendingSpeech = null
            }
        }
    }

    private fun selectedLocale(): Locale {
        val selected = try {
            com.vansh.freemind.FreeMindApp.instance.preferences.language
        } catch (_: Exception) { "Auto" }
        val value = selected.lowercase(Locale.ROOT)
        val tag = when {
            value.contains("beng") || value.contains("বাংলা") -> "bn-IN"
            value.contains("hindi") || value.contains("हिन्दी") -> "hi-IN"
            value.contains("spanish") -> "es-ES"
            value.contains("french") -> "fr-FR"
            value.contains("german") -> "de-DE"
            value.contains("japanese") -> "ja-JP"
            value.contains("chinese") -> "zh-CN"
            value.contains("arabic") -> "ar"
            value.contains("portuguese") -> "pt-BR"
            value.contains("english") -> "en-IN"
            else -> return resources.configuration.locales[0] ?: Locale.getDefault()
        }
        return Locale.forLanguageTag(tag)
    }

    private fun applySelectedVoiceLanguage() {
        val engine = visionTts ?: return
        try {
            val status = engine.setLanguage(selectedLocale())
            if (status == TextToSpeech.LANG_MISSING_DATA || status == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.getDefault())
            }
            engine.setSpeechRate(0.96f)
            engine.setPitch(1.0f)
        } catch (_: Exception) {
            try { engine.setLanguage(Locale.getDefault()) } catch (_: Exception) {}
        }
    }

    private fun speakVisionResult(text: String) {
        if (!ttsReady) {
            pendingSpeech = text
            return
        }
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return
        applySelectedVoiceLanguage()
        visionTts?.speak(clean.take(1800), TextToSpeech.QUEUE_FLUSH, null, "ndr-vision-result")
    }

    override fun onDestroy() {
        try {
            visionTts?.stop()
            visionTts?.shutdown()
        } catch (_: Exception) {}
        visionTts = null
        super.onDestroy()
    }
}
