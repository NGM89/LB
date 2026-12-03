package com.lb.cameratranslate.overlay

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.core.graphics.ColorUtils
import com.lb.cameratranslate.camera.RecognizedBlock
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Converte un [RecognizedBlock] (coordinate del bitmap) in un [OverlayView.Item] (coordinate della view),
 * calcolando anche i colori da usare.
 */
object OverlayMapper {

    fun toItem(
        block: RecognizedBlock,
        translated: String,
        transform: ViewTransform,
        frame: Bitmap,
    ): OverlayView.Item {
        val background = sampleBackground(frame, block.box)
        val foreground = if (ColorUtils.calculateLuminance(background) > 0.5) Color.BLACK else Color.WHITE

        val corners = block.corners
        val pts: FloatArray = if (corners != null && corners.size == 4) {
            floatArrayOf(
                corners[0].x.toFloat(), corners[0].y.toFloat(),
                corners[1].x.toFloat(), corners[1].y.toFloat(),
                corners[2].x.toFloat(), corners[2].y.toFloat(),
                corners[3].x.toFloat(), corners[3].y.toFloat(),
            )
        } else {
            val b = block.box
            floatArrayOf(
                b.left.toFloat(), b.top.toFloat(),
                b.right.toFloat(), b.top.toFloat(),
                b.right.toFloat(), b.bottom.toFloat(),
                b.left.toFloat(), b.bottom.toFloat(),
            )
        }
        transform.mapPoints(pts)

        // Dai quattro vertici proiettati si ricavano centro, lati e inclinazione del rettangolo.
        val cx = (pts[0] + pts[2] + pts[4] + pts[6]) / 4f
        val cy = (pts[1] + pts[3] + pts[5] + pts[7]) / 4f
        val width = hypot(pts[2] - pts[0], pts[3] - pts[1])
        val height = hypot(pts[4] - pts[2], pts[5] - pts[3])
        var angle = Math.toDegrees(atan2((pts[3] - pts[1]).toDouble(), (pts[2] - pts[0]).toDouble())).toFloat()
        if (kotlin.math.abs(angle) < MIN_ANGLE_DEG) angle = 0f // piccole inclinazioni sono rumore dell'OCR

        // Altezza di una riga dell'originale: limite superiore per il font della traduzione.
        val lineCount = block.text.lines().count { it.isNotBlank() }.coerceAtLeast(1)
        return OverlayView.Item(
            key = block.text,
            cx = cx, cy = cy,
            width = width, height = height,
            angleDeg = angle,
            text = translated,
            backgroundColor = background,
            textColor = foreground,
            maxTextSize = height / lineCount,
        )
    }

    /** I quattro vertici del blocco così come li ha restituiti l'OCR, proiettati sulla vista (per il debug). */
    fun outline(block: RecognizedBlock, transform: ViewTransform): FloatArray {
        val c = block.corners
        val b = block.box
        val pts = if (c != null && c.size == 4) {
            floatArrayOf(
                c[0].x.toFloat(), c[0].y.toFloat(), c[1].x.toFloat(), c[1].y.toFloat(),
                c[2].x.toFloat(), c[2].y.toFloat(), c[3].x.toFloat(), c[3].y.toFloat(),
            )
        } else {
            floatArrayOf(
                b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top.toFloat(),
                b.right.toFloat(), b.bottom.toFloat(), b.left.toFloat(), b.bottom.toFloat(),
            )
        }
        transform.mapPoints(pts)
        return pts
    }

    /**
     * Colore medio lungo il perimetro del box (leggermente allargato): il bordo contiene quasi solo
     * sfondo e pochissimo inchiostro, quindi è una buona stima del colore con cui "cancellare" l'originale.
     */
    private fun sampleBackground(bitmap: Bitmap, box: Rect): Int {
        val r = Rect(box).apply {
            inset(-EDGE_MARGIN_PX, -EDGE_MARGIN_PX)
            if (!intersect(0, 0, bitmap.width - 1, bitmap.height - 1)) set(box)
        }
        var red = 0L; var green = 0L; var blue = 0L; var n = 0
        fun add(x: Int, y: Int) {
            val c = bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
            red += Color.red(c); green += Color.green(c); blue += Color.blue(c); n++
        }
        for (i in 0 until SAMPLES_PER_EDGE) {
            val t = i / (SAMPLES_PER_EDGE - 1f)
            val x = (r.left + t * (r.right - r.left)).toInt()
            val y = (r.top + t * (r.bottom - r.top)).toInt()
            add(x, r.top); add(x, r.bottom) // lati orizzontali
            add(r.left, y); add(r.right, y) // lati verticali
        }
        if (n == 0) return Color.WHITE
        return Color.rgb((red / n).toInt(), (green / n).toInt(), (blue / n).toInt())
    }

    private const val MIN_ANGLE_DEG = 2f
    private const val EDGE_MARGIN_PX = 3
    private const val SAMPLES_PER_EDGE = 12
}
