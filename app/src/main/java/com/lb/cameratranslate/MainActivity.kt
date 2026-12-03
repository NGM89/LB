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
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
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
import kotlin.math.min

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
    private var lastFrameAt = 0L
    private var pendingLanguage: String? = null
    private var pendingLanguageHits = 0
    private var lastRenderedFrameAt = -1L

    /**
     * Blocco attualmente mostrato. Viene associato ai blocchi del frame successivo per sovrapposizione
     * (non per testo): l'OCR legge lo stesso testo in modo leggermente diverso a ogni frame, e ritradurre
     * ogni variante fa cambiare la traduzione di continuo.
     *
     * @property sourceText testo originale a cui corrisponde la traduzione mostrata
     * @property candidate lettura nettamente diversa da [sourceText], che sostituisce la traduzione solo
     *   se si ripete in abbastanza frame consecutivi (vedi [requiredHits])
     */
    private class Tracked(
        val item: OverlayView.Item,
        val sourceText: String,
        val lastSeenAt: Long,
        val candidate: String? = null,
        val candidateHits: Int = 0,
    )
    private var tracked: List<Tracked> = emptyList()
    private val inFlight = HashSet<String>()
    private var frozen = false
    private var camera: Camera? = null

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

        binding.torchButton.setOnClickListener { toggleTorch() }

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
                val cam = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
                camera = cam
                setupTorch(cam)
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
            // L'OCR ogni tanto "perde" un frame: i blocchi già mostrati restano visibili per un attimo.
            tracked = tracked.filter { now - it.lastSeenAt <= HOLD_MISSING_MS }
            binding.overlay.submit(tracked.map { it.item })
            return
        }
        lastFrameAt = now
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
                if (detected == detectedLanguage) {
                    pendingLanguage = null
                    return@launch
                }
                // Isteresi: una lingua già rilevata cambia solo dopo più rilevamenti concordi consecutivi,
                // altrimenti un singolo frame ambiguo farebbe ritradurre (e sfarfallare) tutto.
                if (detected == pendingLanguage) pendingLanguageHits++ else {
                    pendingLanguage = detected
                    pendingLanguageHits = 1
                }
                if (detectedLanguage == null || pendingLanguageHits >= LANGUAGE_SWITCH_HITS) {
                    detectedLanguage = detected
                    pendingLanguage = null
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
        val isNewFrame = lastFrameAt != lastRenderedFrameAt
        lastRenderedFrameAt = lastFrameAt
        val unmatched = tracked.toMutableList()
        val next = ArrayList<Tracked>(frame.blocks.size)
        for (block in frame.blocks) {
            val mapped = OverlayMapper.toItem(block, "", transform, frame.bitmap)
            val prev = bestOverlap(mapped, unmatched)?.also { unmatched.remove(it) }

            if (prev == null) {
                // Testo nuovo: compare appena la sua traduzione è pronta.
                val translated = translation(block.text, source, target) ?: continue
                next += Tracked(mapped.copy(text = translated), block.text, lastFrameAt)
                continue
            }

            // Stesso testo letto in modo un po' diverso: si tiene la traduzione già mostrata.
            if (similarity(prev.sourceText, block.text) >= SAME_TEXT_SIMILARITY) {
                val translated = engine.cached(prev.sourceText, source, target)
                val text = translated ?: prev.item.text
                if (translated == null) requestTranslation(prev.sourceText, source, target) // lingua cambiata
                next += Tracked(smooth(prev.item, mapped.copy(key = prev.item.key, text = text)), prev.sourceText, lastFrameAt)
                continue
            }

            // Testo davvero diverso: deve ripetersi in più frame prima di sostituire la traduzione.
            val sameCandidate = prev.candidate != null && similarity(prev.candidate, block.text) >= SAME_TEXT_SIMILARITY
            val hits = when {
                !sameCandidate -> 1
                isNewFrame -> prev.candidateHits + 1
                else -> prev.candidateHits
            }
            val translated = if (hits >= requiredHits(block.text)) translation(block.text, source, target) else null
            next += if (translated != null) {
                Tracked(smooth(prev.item, mapped.copy(text = translated)), block.text, lastFrameAt)
            } else {
                Tracked(
                    smooth(prev.item, mapped.copy(key = prev.item.key, text = prev.item.text)),
                    prev.sourceText, lastFrameAt, candidate = block.text, candidateHits = hits,
                )
            }
        }
        // Blocchi non letti in questo frame: restano per un attimo, perché l'OCR li perde spesso per un frame.
        // Non si tengono però quelli coperti da blocchi attuali (es. un paragrafo che l'OCR ora divide in più
        // parti), altrimenti vecchio e nuovo testo verrebbero disegnati uno sopra l'altro.
        val current = next.toList()
        unmatched.filterTo(next) { old ->
            lastFrameAt - old.lastSeenAt <= HOLD_MISSING_MS && current.none { intersects(it.item, old.item) }
        }
        tracked = next
        binding.overlay.submit(next.map { it.item }, outlines)
    }

    /**
     * Letture consecutive necessarie per sostituire una traduzione. Sui testi corti (titoli, etichette)
     * poche lettere sbagliate cambiano molto il testo, quindi serve più conferma.
     */
    private fun requiredHits(text: String) =
        if (normalize(text).length < SHORT_TEXT_CHARS) CANDIDATE_HITS_SHORT else CANDIDATE_HITS

    /** Traduzione in cache, oppure null dopo averla richiesta (al termine [render] viene richiamato). */
    private fun translation(text: String, source: String, target: String): String? =
        engine.cached(text, source, target) ?: run {
            requestTranslation(text, source, target)
            null
        }

    /** Il blocco mostrato che si sovrappone di più a [item], se la sovrapposizione è sufficiente. */
    private fun bestOverlap(item: OverlayView.Item, candidates: List<Tracked>): Tracked? =
        candidates
            .map { it to overlap(it.item, item) }
            .filter { it.second >= MIN_OVERLAP }
            .maxByOrNull { it.second }
            ?.first

    /** Intersezione sull'area del più piccolo dei due rettangoli (ignorando l'inclinazione). */
    private fun overlap(a: OverlayView.Item, b: OverlayView.Item): Float {
        val w = min(a.cx + a.width / 2, b.cx + b.width / 2) - max(a.cx - a.width / 2, b.cx - b.width / 2)
        val h = min(a.cy + a.height / 2, b.cy + b.height / 2) - max(a.cy - a.height / 2, b.cy - b.height / 2)
        if (w <= 0f || h <= 0f) return 0f
        val smaller = min(a.width * a.height, b.width * b.height)
        if (smaller <= 0f) return 0f
        // Blocchi di dimensioni molto diverse (es. un paragrafo e una sua sola riga) non sono lo stesso blocco:
        // associarli farebbe mostrare la traduzione di una riga dentro il riquadro dell'intero paragrafo.
        val ratio = smaller / max(a.width * a.height, b.width * b.height)
        if (ratio < MIN_AREA_RATIO) return 0f
        return w * h / smaller
    }

    private fun intersects(a: OverlayView.Item, b: OverlayView.Item): Boolean =
        abs(a.cx - b.cx) * 2 < a.width + b.width && abs(a.cy - b.cy) * 2 < a.height + b.height

    /** Somiglianza tra due letture OCR, da 0 a 1 (1 - distanza di Levenshtein normalizzata). */
    private fun similarity(a: String, b: String): Float {
        val x = normalize(a)
        val y = normalize(b)
        if (x == y) return 1f
        if (x.isEmpty() || y.isEmpty()) return 0f
        var prevRow = IntArray(y.length + 1) { it }
        var row = IntArray(y.length + 1)
        for (i in 1..x.length) {
            row[0] = i
            for (j in 1..y.length) {
                val cost = if (x[i - 1] == y[j - 1]) 0 else 1
                row[j] = minOf(prevRow[j] + 1, row[j - 1] + 1, prevRow[j - 1] + cost)
            }
            val t = prevRow; prevRow = row; row = t
        }
        return 1f - prevRow[y.length].toFloat() / max(x.length, y.length)
    }

    private fun normalize(text: String) =
        text.lowercase().replace(WHITESPACE, " ").take(MAX_COMPARE_CHARS)

    /** Interpola geometria e colori verso [item]: attenua il tremolio dovuto alle differenze tra frame. */
    private fun smooth(prev: OverlayView.Item?, item: OverlayView.Item): OverlayView.Item {
        prev ?: return item
        fun lerp(a: Float, b: Float) = a + (b - a) * SMOOTHING
        val background = ColorUtils.blendARGB(prev.backgroundColor, item.backgroundColor, COLOR_SMOOTHING)
        val luminance = ColorUtils.calculateLuminance(background)
        // Isteresi sul colore del testo: cambia solo se lo sfondo è chiaramente chiaro/scuro.
        val textColor = when {
            luminance > 0.6 -> android.graphics.Color.BLACK
            luminance < 0.4 -> android.graphics.Color.WHITE
            else -> prev.textColor
        }
        return item.copy(
            cx = lerp(prev.cx, item.cx),
            cy = lerp(prev.cy, item.cy),
            width = lerp(prev.width, item.width),
            height = lerp(prev.height, item.height),
            backgroundColor = background,
            textColor = textColor,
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

    // ---------------------------------------------------------------- Torcia

    /**
     * Mostra il pulsante della torcia solo se la fotocamera ha il flash, e ne aggiorna l'icona dallo stato reale:
     * CameraX spegne la torcia da sola quando la fotocamera viene chiusa (es. app in background).
     */
    private fun setupTorch(cam: Camera) {
        val hasFlash = cam.cameraInfo.hasFlashUnit()
        binding.torchButton.visibility = if (hasFlash) View.VISIBLE else View.GONE
        if (!hasFlash) return
        cam.cameraInfo.torchState.observe(this) { state ->
            val on = state == TorchState.ON
            binding.torchButton.setImageResource(if (on) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
            binding.torchButton.contentDescription = getString(if (on) R.string.torch_off else R.string.torch_on)
        }
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        val on = cam.cameraInfo.torchState.value == TorchState.ON
        cam.cameraControl.enableTorch(!on)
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
        const val HOLD_MISSING_MS = 800L
        const val SMOOTHING = 0.6f
        const val COLOR_SMOOTHING = 0.3f
        const val MIN_OVERLAP = 0.35f
        const val MIN_AREA_RATIO = 0.5f
        const val SAME_TEXT_SIMILARITY = 0.75f
        const val CANDIDATE_HITS = 2
        const val CANDIDATE_HITS_SHORT = 4
        const val SHORT_TEXT_CHARS = 40
        const val MAX_COMPARE_CHARS = 400
        val WHITESPACE = Regex("\\s+")
        const val LANGUAGE_SWITCH_HITS = 3
    }
}
