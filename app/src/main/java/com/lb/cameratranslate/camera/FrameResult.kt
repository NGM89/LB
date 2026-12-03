package com.lb.cameratranslate.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect

/** Un blocco di testo riconosciuto, in coordinate del [FrameResult.bitmap]. */
data class RecognizedBlock(
    val text: String,
    /** Rettangolo allineato agli assi che contiene il blocco. */
    val box: Rect,
    /** I quattro vertici in senso orario a partire dall'angolo in alto a sinistra del testo; null se non disponibili. */
    val corners: Array<Point>?,
    /** Affidabilità della lettura OCR, da 0 a 1 (media delle righe pesata sulla lunghezza). */
    val confidence: Float = 1f,
)

/**
 * Risultato dell'OCR su un frame.
 *
 * @property bitmap il frame analizzato, già ruotato in verticale e ritagliato sull'area visibile
 *   nell'anteprima: scalarlo per riempire la vista lo sovrappone esattamente a ciò che l'utente vede.
 * @property motion movimento della scena accumulato fino a questo frame, in coordinate del bitmap:
 *   `motionB · motionA⁻¹` porta un punto del frame A nella posizione corrispondente del frame B.
 */
class FrameResult(
    val bitmap: Bitmap,
    val blocks: List<RecognizedBlock>,
    val timestampMs: Long,
    val motion: Matrix = Matrix(),
)
