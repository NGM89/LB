package com.lb.cameratranslate.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect

/** Un blocco di testo riconosciuto, in coordinate del buffer immagine (pixel del [FrameResult.bitmap]). */
data class RecognizedBlock(
    val text: String,
    /** Rettangolo allineato agli assi che contiene il blocco. */
    val box: Rect,
    /** I quattro vertici in senso orario a partire dall'angolo in alto a sinistra del testo; null se non disponibili. */
    val corners: Array<Point>?,
)

/**
 * Risultato dell'OCR su un frame.
 *
 * @property bitmap il frame analizzato, già ruotato in verticale (serve per campionare i colori e per il fermo immagine).
 * @property sensorToBuffer matrice sensore → buffer fornita da CameraX; combinata con
 *   `PreviewView.sensorToViewTransform` permette di proiettare i blocchi sullo schermo.
 */
class FrameResult(
    val bitmap: Bitmap,
    val sensorToBuffer: Matrix,
    val blocks: List<RecognizedBlock>,
    val timestampMs: Long,
)
