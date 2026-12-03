package com.lb.cameratranslate.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import kotlin.math.max

/**
 * Disegna il testo tradotto sopra il testo originale.
 *
 * In modalità fermo immagine disegna anche il frame congelato, con la stessa [ViewTransform] usata
 * per le traduzioni: frame e testo sono sullo stesso canvas, quindi l'allineamento è garantito.
 *
 * Ogni [Item] è un rettangolo (eventualmente ruotato) in coordinate della view: viene riempito con il colore
 * di sfondo campionato dal frame, così da "cancellare" l'originale, e il testo tradotto viene adattato
 * per entrare nel rettangolo riducendo la dimensione del font.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /**
     * @property cx,cy centro del rettangolo
     * @property width,height dimensioni del rettangolo non ruotato
     * @property angleDeg inclinazione del testo in gradi (positivo = orario)
     * @property maxTextSize dimensione massima del font: circa l'altezza di una riga del testo originale,
     *   così una traduzione corta non viene ingrandita per riempire un riquadro grande
     */
    data class Item(
        val key: String,
        val cx: Float,
        val cy: Float,
        val width: Float,
        val height: Float,
        val angleDeg: Float,
        val text: String,
        val backgroundColor: Int,
        val textColor: Int,
        val maxTextSize: Float = Float.MAX_VALUE,
    )

    private var items: List<Item> = emptyList()
    private var frozenBitmap: Bitmap? = null
    private val frozenMatrix = Matrix()
    private var outlines: List<FloatArray> = emptyList()
    private val motion = Matrix()

    /** Se true disegna anche i contorni grezzi restituiti dall'OCR, per verificare l'allineamento. */
    var showOutlines: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 2f * resources.displayMetrics.density
    }
    private val focusRadius = 36f * resources.displayMetrics.density
    private var focusX = 0f
    private var focusY = 0f
    private var focusStartedAt = 0L
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.RED
        strokeWidth = 2f * resources.displayMetrics.density
    }
    private val outlinePath = Path()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { isSubpixelText = true }
    private val rect = RectF()
    private val padding = 3f * resources.displayMetrics.density
    private val cornerRadius = 4f * resources.displayMetrics.density
    private val minTextSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 7f, resources.displayMetrics)

    /**
     * @param newOutlines per ogni blocco riconosciuto, i quattro vertici (x0,y0,…,x3,y3) in coordinate della vista.
     */
    fun submit(newItems: List<Item>, newOutlines: List<FloatArray> = emptyList()) {
        items = newItems
        outlines = newOutlines
        invalidate()
    }

    fun clear() = submit(emptyList())

    /**
     * Movimento della scena (in coordinate della vista) avvenuto dopo il frame da cui provengono gli item:
     * viene applicato a item e contorni, così seguono il testo a ogni frame della fotocamera. null = nessuno.
     */
    fun setMotion(matrix: Matrix?) {
        if (matrix == null) motion.reset() else motion.set(matrix)
        invalidate()
    }

    /** Mostra per un attimo un cerchio nel punto di messa a fuoco (coordinate della vista). */
    fun showFocus(x: Float, y: Float) {
        focusX = x
        focusY = y
        focusStartedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    /** Mostra un frame congelato sotto le traduzioni. */
    fun showFrozen(bitmap: Bitmap, transform: ViewTransform) {
        frozenBitmap = bitmap
        frozenMatrix.setScale(transform.scale, transform.scale)
        frozenMatrix.postTranslate(transform.dx, transform.dy)
        invalidate()
    }

    fun clearFrozen() {
        frozenBitmap = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        frozenBitmap?.let { canvas.drawBitmap(it, frozenMatrix, bitmapPaint) }
        canvas.save()
        canvas.concat(motion)
        for (item in items) {
            canvas.save()
            canvas.translate(item.cx, item.cy)
            if (item.angleDeg != 0f) canvas.rotate(item.angleDeg)

            val halfW = item.width / 2f
            val halfH = item.height / 2f
            rect.set(-halfW - padding, -halfH - padding, halfW + padding, halfH + padding)
            bgPaint.color = item.backgroundColor
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)

            textPaint.color = item.textColor
            val layout = fitText(item.text, item.width, item.height, item.maxTextSize)
            canvas.translate(-halfW, -layout.height / 2f)
            layout.draw(canvas)

            canvas.restore()
        }
        if (showOutlines) {
            for (pts in outlines) {
                outlinePath.reset()
                outlinePath.moveTo(pts[0], pts[1])
                outlinePath.lineTo(pts[2], pts[3])
                outlinePath.lineTo(pts[4], pts[5])
                outlinePath.lineTo(pts[6], pts[7])
                outlinePath.close()
                canvas.drawPath(outlinePath, outlinePaint)
            }
        }
        canvas.restore()
        drawFocus(canvas)
    }

    /** Cerchio che si restringe e svanisce in [FOCUS_ANIMATION_MS]. */
    private fun drawFocus(canvas: Canvas) {
        if (focusStartedAt == 0L) return
        val t = (SystemClock.uptimeMillis() - focusStartedAt) / FOCUS_ANIMATION_MS.toFloat()
        if (t >= 1f) {
            focusStartedAt = 0L
            return
        }
        focusPaint.alpha = (255 * (1f - t * t)).toInt()
        canvas.drawCircle(focusX, focusY, focusRadius * (1.3f - 0.3f * minOf(1f, t * 3f)), focusPaint)
        postInvalidateOnAnimation()
    }

    private companion object {
        const val FOCUS_ANIMATION_MS = 900L
    }

    /**
     * Cerca (per bisezione) la dimensione di font più grande per cui il testo, mandato a capo
     * sulla larghezza del box, non supera l'altezza del box.
     */
    private fun fitText(text: String, width: Float, height: Float, maxSize: Float): StaticLayout {
        val layoutWidth = max(1, width.toInt())
        var lo = minTextSize
        var hi = max(minTextSize, minOf(height, maxSize))
        var bestSize = lo
        repeat(7) {
            val mid = (lo + hi) / 2f
            textPaint.textSize = mid
            val candidate = buildLayout(text, layoutWidth)
            if (candidate.height <= height) {
                bestSize = mid
                lo = mid
            } else {
                hi = mid
            }
        }
        // StaticLayout disegna con la textSize corrente del paint: va rimessa a quella scelta.
        textPaint.textSize = bestSize
        return buildLayout(text, layoutWidth)
    }

    private fun buildLayout(text: String, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1f)
            .build()
}
