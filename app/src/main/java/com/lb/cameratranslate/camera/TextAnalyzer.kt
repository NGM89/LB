package com.lb.cameratranslate.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Riceve i frame da CameraX, li passa a ML Kit Text Recognition e restituisce i blocchi trovati.
 *
 * L'OCR su ogni singolo frame sarebbe inutile (il testo cambia poco) e costoso, quindi:
 *  - si analizza al massimo un frame ogni [minIntervalMs];
 *  - se un'analisi è ancora in corso il frame viene scartato.
 *
 * Su tutti i frame invece si stima il movimento della scena ([MotionEstimator]): il movimento accumulato
 * viene passato a [onMotion] a ogni frame e salvato in ogni [FrameResult], così l'overlay può seguire il
 * testo tra una lettura OCR e l'altra.
 *
 * Richiede che l'ImageAnalysis sia configurato con formato RGBA_8888 e rotazione dell'output abilitata,
 * così il bitmap è già "dritto" e le coordinate dei blocchi coincidono con i pixel del bitmap.
 * Per l'allineamento con l'anteprima l'ImageAnalysis va legato insieme alla Preview con il ViewPort
 * della PreviewView (vedi MainActivity.startCamera).
 */
class TextAnalyzer(
    private val minIntervalMs: Long = 350L,
    private val onResult: (FrameResult) -> Unit,
    /** Movimento accumulato dall'avvio (vedi [FrameResult.motion]), chiamato sul thread principale a ogni frame. */
    private val onMotion: (Matrix) -> Unit = {},
    private val onError: (Exception) -> Unit = { Log.w(TAG, "OCR fallito", it) },
) : ImageAnalysis.Analyzer {

    // Riconoscitore per alfabeto latino. Per cinese/giapponese/coreano/devanagari esistono
    // opzioni dedicate (es. ChineseTextRecognizerOptions) con dipendenze separate.
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val busy = AtomicBoolean(false)
    private var lastRunAt = 0L
    private val motionEstimator = MotionEstimator()
    private val cumulative = Matrix()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var diagFrames = 0 // DIAG

    /** Quando è true i frame vengono scartati senza analisi (modalità fermo immagine). */
    @Volatile
    var paused: Boolean = false

    override fun analyze(image: ImageProxy) {
        if (paused) {
            motionEstimator.reset() // dopo la pausa il primo frame non va confrontato con uno vecchio
            image.close()
            return
        }
        trackMotion(image)

        val now = SystemClock.elapsedRealtime()
        if (busy.get() || now - lastRunAt < minIntervalMs) {
            image.close()
            return
        }
        lastRunAt = now
        busy.set(true)

        val tb = System.nanoTime() // DIAG
        val bitmap = visibleBitmap(image)
        Log.d("CTDiag", "bitmap OCR %.1f ms".format((System.nanoTime() - tb) / 1e6))
        val timestamp = image.imageInfo.timestamp / 1_000_000
        val motion = Matrix(cumulative)
        image.close() // libera subito il buffer: da qui in avanti lavoriamo sul bitmap

        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { text ->
                val blocks = text.textBlocks.mapNotNull(::toRecognized)
                if (Log.isLoggable(TAG, Log.DEBUG)) logConfidence(text)
                onResult(FrameResult(bitmap, blocks, timestamp, motion))
            }
            .addOnFailureListener(onError)
            .addOnCompleteListener { busy.set(false) }
    }

    fun close() = recognizer.close()

    /**
     * Ricostruisce il testo del blocco scartando le parole e le righe con affidabilità bassa (spesso rumore:
     * loghi, simboli, bordi, testo sfocato) e calcola l'affidabilità del blocco come media delle righe rimaste,
     * pesata sulla lunghezza. Così una riga illeggibile non fa scartare il resto del blocco (es. un titolo).
     */
    private fun toRecognized(block: Text.TextBlock): RecognizedBlock? {
        val box = block.boundingBox ?: return null
        var weighted = 0f
        var chars = 0
        val lines = block.lines.mapNotNull { line ->
            if (line.confidence < MIN_LINE_CONFIDENCE) return@mapNotNull null
            val words = line.elements.filter { it.confidence >= MIN_WORD_CONFIDENCE }.joinToString(" ") { it.text }
            if (words.isBlank()) return@mapNotNull null
            weighted += line.confidence * words.length
            chars += words.length
            words
        }
        if (chars == 0) return null
        return RecognizedBlock(lines.joinToString("\n"), box, block.cornerPoints, weighted / chars)
    }

    private fun logConfidence(text: Text) {
        for (block in text.textBlocks) for (line in block.lines) {
            val words = line.elements.joinToString(" ") { "%s(%.2f)".format(it.text, it.confidence) }
            Log.d(TAG, "riga %.2f: %s".format(line.confidence, words))
        }
    }

    private fun trackMotion(image: ImageProxy) {
        val t0 = System.nanoTime() // DIAG
        diagFrames++
        val step = try {
            motionEstimator.estimate(image, visibleRect(image)).also { m ->
                val v = FloatArray(9).also { m?.getValues(it) }
                Log.d("CTDiag", "moto %.1f ms  ritardo=%d ms  dx=%.1f dy=%.1f s=%.4f  %dx%d".format(
                    (System.nanoTime() - t0) / 1e6,
                    (android.os.SystemClock.elapsedRealtimeNanos() - image.imageInfo.timestamp) / 1_000_000,
                    v[2], v[5], v[0], image.width, image.height))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Stima del movimento fallita", e)
            null
        }
        step?.let { cumulative.postConcat(it) }
        val snapshot = Matrix(cumulative)
        mainHandler.post { onMotion(snapshot) }
    }

    /** L'area del frame mostrata nell'anteprima (il cropRect), limitata al buffer. */
    private fun visibleRect(image: ImageProxy): Rect {
        val crop = Rect(image.cropRect)
        if (crop.isEmpty || !crop.intersect(0, 0, image.width, image.height)) return Rect(0, 0, image.width, image.height)
        return crop
    }

    /**
     * Converte il frame in bitmap e lo ritaglia sul cropRect.
     *
     * Con anteprima e analisi legate allo stesso ViewPort, CameraX imposta il cropRect dell'analisi
     * sull'area mostrata dalla PreviewView (già espresso nelle coordinate del buffer ruotato).
     * Ritagliando qui, il bitmap coincide con ciò che vede l'utente e l'OCR lavora solo su quell'area.
     */
    private fun visibleBitmap(image: ImageProxy): Bitmap {
        val full = image.toBitmap()
        val crop = Rect(image.cropRect)
        if (crop.isEmpty || !crop.intersect(0, 0, full.width, full.height)) return full
        if (crop.width() == full.width && crop.height() == full.height) return full
        return Bitmap.createBitmap(full, crop.left, crop.top, crop.width(), crop.height())
    }

    private companion object {
        const val TAG = "TextAnalyzer"
        const val MIN_WORD_CONFIDENCE = 0.3f
        const val MIN_LINE_CONFIDENCE = 0.45f
    }
}
