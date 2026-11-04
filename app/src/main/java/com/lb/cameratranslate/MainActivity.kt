package com.lb.cameratranslate

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.lb.cameratranslate.camera.FrameResult
import com.lb.cameratranslate.camera.TextAnalyzer
import com.lb.cameratranslate.databinding.ActivityMainBinding
import com.lb.cameratranslate.overlay.OverlayMapper
import com.lb.cameratranslate.overlay.OverlayView
import com.lb.cameratranslate.translate.Languages
import com.lb.cameratranslate.translate.TranslationEngine
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/**
 * Schermata unica dell'app.
 *
 * Pipeline: CameraX → [TextAnalyzer] (OCR, ~3 volte al secondo) → [TranslationEngine] (con cache)
 * → [OverlayView] (testo tradotto disegnato sopra l'originale).
 *
 * Le coordinate dei blocchi arrivano nello spazio del buffer immagine; per portarle sullo schermo si usa
 * buffer → sensore (inversa di `ImageInfo.sensorToBufferTransformMatrix`) → view (`PreviewView.sensorToViewTransform`).
 * In questo modo rotazione, scala e crop dell'anteprima sono gestiti da CameraX e non a mano.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var analysisExecutor: ExecutorService
    private lateinit var analyzer: TextAnalyzer
    private lateinit var engine: TranslationEngine

    private var sourceLanguage: String = Languages.AUTO
    private var targetLanguage: String = Languages.defaultTarget()
    private var detectedLanguage: String? = null

    private var lastFrame: FrameResult? = null
    private var lastBufferToView: Matrix? = null
    private var lastNonEmptyAt = 0L
    private var previousItems: Map<String, OverlayView.Item> = emptyMap()
    private val inFlight = HashSet<String>()
    private var frozen = false

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showStatus(getString(R.string.status_permission_denied))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        analysisExecutor = Executors.newSingleThreadExecutor()
        analyzer = TextAnalyzer(onResult = ::onFrame)
        engine = TranslationEngine { src, dst, downloading ->
            if (downloading) {
                showStatus(getString(R.string.status_downloading, Languages.displayName(src), Languages.displayName(dst)))
            } else {
                hideStatus()
            }
        }

        setupLanguageSelectors()
        binding.freezeButton.setOnClickListener { setFrozen(!frozen) }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        analyzer.close()
        engine.close()
        analysisExecutor.shutdown()
    }

    // ---------------------------------------------------------------- Fotocamera

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()

                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = binding.previewView.surfaceProvider
                }

                val analysis = ImageAnalysis.Builder()
                    // Risoluzione sufficiente per leggere testo piccolo senza appesantire l'OCR.
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                            )
                            .build()
                    )
                    // Buffer già ruotato e in RGBA: toBitmap() è una copia diretta e le coordinate OCR sono "dritte".
                    .setOutputImageRotationEnabled(true)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor, analyzer) }

                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.e(TAG, "Impossibile avviare la fotocamera", e)
                showStatus(getString(R.string.status_camera_error, e.message ?: e.javaClass.simpleName))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------------------------------------------------------------- Pipeline OCR → traduzione → overlay

    /** Chiamato sul thread principale dal [TextAnalyzer] per ogni frame analizzato. */
    private fun onFrame(frame: FrameResult) {
        if (frozen || isDestroyed) return

        val sensorToView = binding.previewView.sensorToViewTransform ?: return
        val bufferToView = Matrix()
        if (!frame.sensorToBuffer.invert(bufferToView)) return
        bufferToView.postConcat(sensorToView)

        val now = SystemClock.elapsedRealtime()
        if (frame.blocks.isEmpty()) {
            // L'OCR ogni tanto "perde" un frame: per evitare sfarfallio l'overlay resta visibile per un attimo.
            if (now - lastNonEmptyAt > HOLD_EMPTY_MS) {
                previousItems = emptyMap()
                binding.overlay.clear()
            }
            return
        }
        lastNonEmptyAt = now
        lastFrame = frame
        lastBufferToView = bufferToView

        if (sourceLanguage == Languages.AUTO) detectSourceLanguage(frame)
        render()
    }

    private fun detectSourceLanguage(frame: FrameResult) {
        val sample = frame.blocks.joinToString(" ") { it.text }
        lifecycleScope.launch {
            try {
                val detected = engine.detectLanguage(sample) ?: return@launch
                if (detected != detectedLanguage) {
                    detectedLanguage = detected
                    render()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Identificazione lingua fallita", e)
            }
        }
    }

    private fun currentSource(): String? =
        if (sourceLanguage == Languages.AUTO) detectedLanguage else sourceLanguage

    /** Ridisegna l'overlay a partire dall'ultimo frame, usando le traduzioni già in cache. */
    private fun render() {
        val frame = lastFrame ?: return
        val matrix = lastBufferToView ?: return
        val source = currentSource()
        if (source == null) {
            showStatus(getString(R.string.status_detecting))
            return
        }
        hideStatus()

        val target = targetLanguage
        val items = ArrayList<OverlayView.Item>(frame.blocks.size)
        for (block in frame.blocks) {
            val translated = engine.cached(block.text, source, target)
            if (translated == null) {
                requestTranslation(block.text, source, target)
                continue
            }
            items += smooth(OverlayMapper.toItem(block, translated, matrix, frame.bitmap))
        }
        previousItems = items.associateBy { it.key }
        binding.overlay.submit(items)
    }

    /**
     * Se nel frame precedente c'era lo stesso testo più o meno nello stesso punto, interpola la posizione:
     * attenua il tremolio dovuto alle piccole differenze dell'OCR tra un frame e l'altro.
     */
    private fun smooth(item: OverlayView.Item): OverlayView.Item {
        val prev = previousItems[item.key] ?: return item
        val tolerance = max(item.width, item.height) * 0.5f
        if (abs(prev.cx - item.cx) > tolerance || abs(prev.cy - item.cy) > tolerance) return item
        fun lerp(a: Float, b: Float) = a + (b - a) * SMOOTHING
        return item.copy(
            cx = lerp(prev.cx, item.cx),
            cy = lerp(prev.cy, item.cy),
            width = lerp(prev.width, item.width),
            height = lerp(prev.height, item.height),
        )
    }

    private fun requestTranslation(text: String, source: String, target: String) {
        val key = "$source>$target|$text"
        if (!inFlight.add(key)) return
        lifecycleScope.launch {
            try {
                engine.translate(text, source, target)
                render()
            } catch (e: Exception) {
                Log.w(TAG, "Traduzione fallita", e)
                showStatus(getString(R.string.status_translation_error, e.message ?: e.javaClass.simpleName))
            } finally {
                inFlight.remove(key)
            }
        }
    }

    // ---------------------------------------------------------------- Fermo immagine

    private fun setFrozen(freeze: Boolean) {
        if (freeze) {
            val frame = lastFrame ?: return
            val matrix = lastBufferToView ?: return
            // Mostriamo proprio il frame analizzato, con la stessa matrice dell'overlay: allineamento esatto.
            binding.frozenImage.scaleType = ImageView.ScaleType.MATRIX
            binding.frozenImage.imageMatrix = matrix
            binding.frozenImage.setImageBitmap(frame.bitmap)
            binding.frozenImage.visibility = View.VISIBLE
        } else {
            binding.frozenImage.visibility = View.GONE
            binding.frozenImage.setImageDrawable(null)
        }
        frozen = freeze
        analyzer.paused = freeze
        binding.freezeButton.setText(if (freeze) R.string.resume else R.string.freeze)
    }

    // ---------------------------------------------------------------- Selettori lingua

    private fun setupLanguageSelectors() {
        val sourceCodes = listOf(Languages.AUTO) + Languages.supported
        val targetCodes = Languages.supported

        binding.sourceSpinner.adapter = adapterFor(sourceCodes)
        binding.targetSpinner.adapter = adapterFor(targetCodes)
        binding.sourceSpinner.setSelection(sourceCodes.indexOf(sourceLanguage))
        binding.targetSpinner.setSelection(targetCodes.indexOf(targetLanguage))

        binding.sourceSpinner.onItemSelectedListener = onSelected { position ->
            sourceLanguage = sourceCodes[position]
            detectedLanguage = null
            render()
        }
        binding.targetSpinner.onItemSelectedListener = onSelected { position ->
            targetLanguage = targetCodes[position]
            render()
        }
        binding.swapButton.setOnClickListener {
            val newSource = targetLanguage
            val newTarget = currentSource() ?: Languages.defaultTarget()
            binding.sourceSpinner.setSelection(sourceCodes.indexOf(newSource))
            binding.targetSpinner.setSelection(targetCodes.indexOf(newTarget).coerceAtLeast(0))
        }
    }

    private fun adapterFor(codes: List<String>): ArrayAdapter<String> {
        val labels = codes.map { if (it == Languages.AUTO) getString(R.string.source_auto) else Languages.displayName(it) }
        return ArrayAdapter(this, R.layout.spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun onSelected(block: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = block(position)
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }

    // ---------------------------------------------------------------- Stato

    private fun showStatus(text: String) {
        binding.statusText.text = text
        binding.statusText.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        binding.statusText.visibility = View.GONE
    }

    private companion object {
        const val TAG = "MainActivity"
        const val HOLD_EMPTY_MS = 700L
        const val SMOOTHING = 0.6f
    }
}
