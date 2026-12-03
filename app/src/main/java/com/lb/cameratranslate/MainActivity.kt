package com.lb.cameratranslate

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.annotation.SuppressLint
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.MotionEvent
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
import androidx.camera.core.FocusMeteringAction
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
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt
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
    private val diagUnmoved = java.util.IdentityHashMap<Tracked, OverlayView.Item>() // DIAG

    /** Movimento accumulato al frame da cui provengono i blocchi mostrati (vedi [FrameResult.motion]). */
    private val displayedMotion = Matrix()
    /** Movimento accumulato all'ultimo frame della fotocamera. */
    private val currentMotion = Matrix()

    /**
     * Blocco attualmente mostrato. Viene associato ai blocchi del frame successivo per sovrapposizione
     * (non per testo): l'OCR legge lo stesso testo in modo leggermente diverso a ogni frame, e ritradurre
     * ogni variante fa cambiare la traduzione di continuo.
     *
     * @property sourceText testo originale a cui corrisponde la traduzione mostrata
     * @property confidence affidabilità OCR della lettura [sourceText]
     * @property candidate lettura nettamente diversa da [sourceText], che sostituisce la traduzione solo
     *   se si ripete in abbastanza frame consecutivi (vedi [requiredHits])
     */
    private class Tracked(
        val item: OverlayView.Item,
        val sourceText: String,
        val confidence: Float,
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
        analyzer = TextAnalyzer(onResult = ::onFrame, onMotion = ::onMotion)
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
        setupTapToFocus()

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
                    // Risoluzione più alta per leggere testo piccolo; l'OCR resta a ~3 letture al secondo.
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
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
        // I blocchi mostrati sono nelle coordinate del frame precedente: prima del confronto con quelli
        // nuovi vengono spostati dove si trovano ora, seguendo il movimento stimato tra i due frame.
        if (tracked.isNotEmpty()) {
            val step = viewMotion(displayedMotion, frame.motion, transform)
            diagUnmoved.clear()
            tracked = tracked.map {
                Tracked(moveItem(it.item, step), it.sourceText, it.confidence, it.lastSeenAt, it.candidate, it.candidateHits)
                    .also { moved -> diagUnmoved[moved] = it.item }
            }
        }
        displayedMotion.set(frame.motion)
        lastFrameAt = now
        lastFrame = frame
        lastTransform = transform

        if (sourceLanguage == Languages.AUTO) detectSourceLanguage(frame)
        render()
        updateOverlayMotion()
    }

    // ---------------------------------------------------------------- Inseguimento del movimento

    /** Chiamato sul thread principale a ogni frame della fotocamera con il movimento accumulato. */
    private fun onMotion(cumulative: Matrix) {
        currentMotion.set(cumulative)
        updateOverlayMotion()
    }

    /** Sposta l'overlay del movimento avvenuto dal frame dei blocchi mostrati a quello attuale. */
    private fun updateOverlayMotion() {
        val transform = lastTransform
        if (frozen || transform == null) {
            binding.overlay.setMotion(null)
            return
        }
        binding.overlay.setMotion(viewMotion(displayedMotion, currentMotion, transform))
    }

    /**
     * Il movimento dal frame con movimento accumulato [from] a quello con [to], in coordinate della vista:
     * T · (to · from⁻¹) · T⁻¹, dove T porta le coordinate del bitmap sulla vista.
     */
    private fun viewMotion(from: Matrix, to: Matrix, transform: ViewTransform): Matrix {
        val result = Matrix()
        if (!from.invert(result)) return Matrix()
        result.postConcat(to)
        val toView = Matrix().apply {
            setScale(transform.scale, transform.scale)
            postTranslate(transform.dx, transform.dy)
        }
        val fromView = Matrix()
        toView.invert(fromView)
        result.preConcat(fromView)
        result.postConcat(toView)
        return result
    }

    /** Applica una similitudine (traslazione, zoom, rotazione) a un blocco. */
    private fun moveItem(item: OverlayView.Item, m: Matrix): OverlayView.Item {
        val center = floatArrayOf(item.cx, item.cy)
        m.mapPoints(center)
        val v = FloatArray(9).also(m::getValues)
        val scale = sqrt(abs(v[Matrix.MSCALE_X] * v[Matrix.MSCALE_Y] - v[Matrix.MSKEW_X] * v[Matrix.MSKEW_Y]))
        val rotation = Math.toDegrees(atan2(v[Matrix.MSKEW_Y].toDouble(), v[Matrix.MSCALE_X].toDouble())).toFloat()
        return item.copy(
            cx = center[0], cy = center[1],
            width = item.width * scale, height = item.height * scale,
            angleDeg = item.angleDeg + rotation,
            maxTextSize = item.maxTextSize * scale,
        )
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

            val reliable = block.confidence >= MIN_BLOCK_CONFIDENCE
            if (isNewFrame) { // DIAG
                if (!reliable) Log.d("CTDiag", "scartato conf=%.2f '%s'".format(block.confidence, block.text.take(40).replace('\n', '|')))
                if (prev != null) diagUnmoved[prev]?.let { old ->
                    val pred = hypot(prev.item.cx - mapped.cx, prev.item.cy - mapped.cy)
                    val still = hypot(old.cx - mapped.cx, old.cy - mapped.cy)
                    Log.d("CTDiag", "errore previsto=%.1f px  senza movimento=%.1f px  pred=(%.0f,%.0f) ocr=(%.0f,%.0f) h=%.0f".format(
                        pred, still, prev.item.cx - old.cx, prev.item.cy - old.cy, mapped.cx - old.cx, mapped.cy - old.cy, mapped.height))
                }
            }

            if (prev == null) {
                // Testo nuovo: compare appena la sua traduzione è pronta, ma solo se la lettura è affidabile
                // (le letture incerte sono spesso rumore: loghi, simboli, testo sfocato).
                if (!reliable) continue
                val translated = translation(block.text, source, target) ?: continue
                next += Tracked(mapped.copy(text = translated), block.text, block.confidence, lastFrameAt)
                continue
            }

            // Stesso testo letto in modo un po' diverso: si tiene la traduzione già mostrata, a meno che la nuova
            // lettura sia nettamente più affidabile (es. ora è a fuoco): in quel caso la si adotta appena tradotta.
            if (similarity(prev.sourceText, block.text) >= SAME_TEXT_SIMILARITY) {
                val upgrade = block.confidence >= prev.confidence + UPGRADE_MARGIN
                val upgraded = if (upgrade) translation(block.text, source, target) else null
                if (upgraded != null) {
                    next += Tracked(smooth(prev.item, mapped.copy(text = upgraded)), block.text, block.confidence, lastFrameAt)
                    continue
                }
                val translated = engine.cached(prev.sourceText, source, target)
                val text = translated ?: prev.item.text
                if (translated == null) requestTranslation(prev.sourceText, source, target) // lingua cambiata
                next += Tracked(
                    smooth(prev.item, mapped.copy(key = prev.item.key, text = text)),
                    prev.sourceText, prev.confidence, lastFrameAt,
                )
                continue
            }

            // Testo davvero diverso: deve ripetersi in più frame prima di sostituire la traduzione. Le letture
            // incerte non contano; una lettura meno affidabile di quella mostrata richiede il doppio delle conferme
            // (serve comunque un limite, altrimenti un testo cambiato davvero non verrebbe mai aggiornato).
            val sameCandidate = prev.candidate != null && similarity(prev.candidate, block.text) >= SAME_TEXT_SIMILARITY
            val hits = when {
                !reliable -> prev.candidateHits
                !sameCandidate -> 1
                isNewFrame -> prev.candidateHits + 1
                else -> prev.candidateHits
            }
            val candidate = if (reliable) block.text else prev.candidate
            var required = requiredHits(block.text)
            if (block.confidence < prev.confidence - DOWNGRADE_MARGIN) required *= 2
            val translated = if (reliable && hits >= required) translation(block.text, source, target) else null
            next += if (translated != null) {
                Tracked(smooth(prev.item, mapped.copy(text = translated)), block.text, block.confidence, lastFrameAt)
            } else {
                Tracked(
                    smooth(prev.item, mapped.copy(key = prev.item.key, text = prev.item.text)),
                    prev.sourceText, prev.confidence, lastFrameAt, candidate = candidate, candidateHits = hits,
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
            // Durante la pausa il movimento non è stato seguito: i blocchi mostrati non sono più affidabili.
            tracked = emptyList()
            binding.overlay.clear()
        }
        frozen = freeze
        updateOverlayMotion()
        analyzer.paused = freeze
        binding.freezeButton.setText(if (freeze) R.string.resume else R.string.freeze)
    }

    // ---------------------------------------------------------------- Messa a fuoco

    /**
     * Tocco sull'anteprima: messa a fuoco ed esposizione su quel punto. Dopo qualche secondo CameraX torna
     * alla messa a fuoco continua. Utile per etichette piccole o vicine, dove l'autofocus sceglie lo sfondo.
     */
    @SuppressLint("ClickableViewAccessibility") // il tocco è solo una scorciatoia, l'autofocus continua resta attivo
    private fun setupTapToFocus() {
        binding.previewView.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_UP -> {
                    focusAt(event.x, event.y)
                    view.performClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        if (frozen) return
        val point = binding.previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(FOCUS_HOLD_SECONDS, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
        binding.overlay.showFocus(x, y)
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
        const val FOCUS_HOLD_SECONDS = 5L
        const val SMOOTHING = 0.6f
        const val COLOR_SMOOTHING = 0.3f
        const val MIN_OVERLAP = 0.35f
        const val MIN_AREA_RATIO = 0.5f
        const val SAME_TEXT_SIMILARITY = 0.75f
        /** Soglie di affidabilità OCR, ricavate dalle letture reali: buone 0,8-0,9, rumore 0,35-0,5. */
        const val MIN_BLOCK_CONFIDENCE = 0.55f
        const val UPGRADE_MARGIN = 0.1f
        const val DOWNGRADE_MARGIN = 0.15f
        const val CANDIDATE_HITS = 2
        const val CANDIDATE_HITS_SHORT = 4
        const val SHORT_TEXT_CHARS = 40
        const val MAX_COMPARE_CHARS = 400
        val WHITESPACE = Regex("\\s+")
        const val LANGUAGE_SWITCH_HITS = 3
    }
}
