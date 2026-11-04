package com.lb.cameratranslate.camera

import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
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
 * Richiede che l'ImageAnalysis sia configurato con formato RGBA_8888 e rotazione dell'output abilitata,
 * così il bitmap è già "dritto" e le coordinate dei blocchi coincidono con i pixel del bitmap.
 */
class TextAnalyzer(
    private val minIntervalMs: Long = 350L,
    private val onResult: (FrameResult) -> Unit,
    private val onError: (Exception) -> Unit = { Log.w(TAG, "OCR fallito", it) },
) : ImageAnalysis.Analyzer {

    // Riconoscitore per alfabeto latino. Per cinese/giapponese/coreano/devanagari esistono
    // opzioni dedicate (es. ChineseTextRecognizerOptions) con dipendenze separate.
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val busy = AtomicBoolean(false)
    private var lastRunAt = 0L

    /** Quando è true i frame vengono scartati senza analisi (modalità fermo immagine). */
    @Volatile
    var paused: Boolean = false

    override fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        if (paused || busy.get() || now - lastRunAt < minIntervalMs) {
            image.close()
            return
        }
        lastRunAt = now
        busy.set(true)

        val bitmap = image.toBitmap()
        val sensorToBuffer = Matrix(image.imageInfo.sensorToBufferTransformMatrix)
        val timestamp = image.imageInfo.timestamp / 1_000_000
        image.close() // libera subito il buffer: da qui in avanti lavoriamo sul bitmap

        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { text ->
                val blocks = text.textBlocks.mapNotNull { block ->
                    val box = block.boundingBox ?: return@mapNotNull null
                    val content = block.text.trim()
                    if (content.isEmpty()) return@mapNotNull null
                    RecognizedBlock(content, box, block.cornerPoints)
                }
                onResult(FrameResult(bitmap, sensorToBuffer, blocks, timestamp))
            }
            .addOnFailureListener(onError)
            .addOnCompleteListener { busy.set(false) }
    }

    fun close() = recognizer.close()

    private companion object {
        const val TAG = "TextAnalyzer"
    }
}
