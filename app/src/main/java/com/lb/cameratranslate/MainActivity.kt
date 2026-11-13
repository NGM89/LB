package com.lb.cameratranslate

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.lb.cameratranslate.camera.FrameResult
import com.lb.cameratranslate.camera.TextAnalyzer
import com.lb.cameratranslate.databinding.ActivityMainBinding
import com.lb.cameratranslate.overlay.OverlayMapper
import com.lb.cameratranslate.overlay.OverlayView
import com.lb.cameratranslate.overlay.ViewTransform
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
 * Allineamento: Preview e ImageAnalysis sono legati con il ViewPort della PreviewView, quindi CameraX
 * ritaglia il frame di analisi esattamente sull'area visibile. Il [TextAnalyzer] applica quel ritaglio,
 * e da lì basta una scala ([ViewTransform.centerCrop]) per portare le coordinate OCR sullo schermo.
 * Il fermo immagine è disegnato dall'[OverlayView] con la stessa trasformazione delle traduzioni.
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
    private var lastTransform: ViewTransform? = null
    private var lastNonEmptyAt = 0L
    private var previousItems: Map<String, OverlayView.Item> = emptyMap()
    private val inFlight = HashSet<String>()
    private var frozen = false

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showStatus(getString(R.string.status_permission_denied))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyWindowInsets()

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
        // Pressione lunga: mostra/nasconde i contorni grezzi dell'OCR, utile per verificare l'allineamento.
        binding.freezeButton.setOnLongClickListener {
            binding.overlay.showOutlines = !binding.overlay.showOutlines
            val msg = if (binding.overlay.showOutlines) R.string.outlines_on else R.string.outlines_off
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            render()
            true
        }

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
        // Il ViewPort dipende dalle dimensioni della PreviewView: si aspetta che sia misurata.
        binding.previewView.post { bindCameraUseCases() }
    }

    private fun bindCameraUseCases() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()

                // Stesso formato 4:3 per anteprima e analisi: entrambe usano tutto il sensore.
                val preview = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .build()
                    )
                    .build()
                    .also { it.surfaceProvider = binding.previewView.surfaceProvider }

                val analysis = ImageAnalysis.Builder()
                    // Risoluzione sufficiente per leggere testo piccolo senza appesantire l'OCR.
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(1600, 1200), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                            )
                            .build()
                    )
                    // Buffer già ruotato e in RGBA: toBitmap() è una copia diretta e le coordinate OCR sono "dritte".
                    .setOutputImageRotationEnabled(true)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor, analyzer) }

                // Il ViewPort fa sì che il cropRect dell'analisi corrisponda a ciò che mostra la PreviewView.
                val group = UseCaseGroup.Builder()
                    .addUseCase(preview)
                    .addUseCase(analysis)
                    .apply { binding.previewView.viewPort?.let(::setViewPort) }
                    .build()

                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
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

        val viewWidth = binding.overlay.width
        val viewHeight = binding.overlay.height
        if (viewWidth == 0 || viewHeight == 0) return
        val transform = ViewTransform.centerCrop(frame.bitmap.width, frame.bitmap.height, viewWidth, viewHeight)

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
        lastTransform = transform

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
        val transform = lastTransform ?: return
        val outlines = if (binding.overlay.showOutlines) {
            frame.blocks.map { OverlayMapper.outline(it, transform) }
        } else {
            emptyList()
        }
        val source = currentSource()
        if (source == null) {
            showStatus(getString(R.string.status_detecting))
            binding.overlay.submit(emptyList(), outlines)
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
            items += smooth(OverlayMapper.toItem(block, translated, transform, frame.bitmap))
        }
        previousItems = items.associateBy { it.key }
        binding.overlay.submit(items, outlines)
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
            val transform = lastTransform ?: return
            // Mostriamo proprio il frame analizzato, con la stessa trasformazione dell'overlay: allineamento esatto.
            binding.overlay.showFrozen(frame.bitmap, transform)
        } else {
            binding.overlay.clearFrozen()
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

    // ---------------------------------------------------------------- Barre di sistema

    /**
     * Da Android 15 (targetSdk 35) l'app è sempre edge-to-edge: le viste vanno spostate a mano fuori
     * dalla barra di stato e da quella di navigazione. L'anteprima resta a tutto schermo.
     */
    private fun applyWindowInsets() {
        val bar = binding.languageBar
        val barLeft = bar.paddingLeft
        val barRight = bar.paddingRight
        val barBottom = bar.paddingBottom
        val statusTop = (binding.statusText.layoutParams as ViewGroup.MarginLayoutParams).topMargin

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            bar.updatePadding(left = barLeft + bars.left, right = barRight + bars.right, bottom = barBottom + bars.bottom)
            binding.statusText.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = statusTop + bars.top }
            insets
        }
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
