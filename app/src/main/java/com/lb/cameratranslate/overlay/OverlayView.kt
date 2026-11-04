package com.lb.cameratranslate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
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
    )

    private var items: List<Item> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { isSubpixelText = true }
    private val rect = RectF()
    private val padding = 3f * resources.displayMetrics.density
    private val cornerRadius = 4f * resources.displayMetrics.density
    private val minTextSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 7f, resources.displayMetrics)

    fun submit(newItems: List<Item>) {
        items = newItems
        invalidate()
    }

    fun clear() = submit(emptyList())

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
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
            val layout = fitText(item.text, item.width, item.height)
            canvas.translate(-halfW, -layout.height / 2f)
            layout.draw(canvas)

            canvas.restore()
        }
    }

    /**
     * Cerca (per bisezione) la dimensione di font più grande per cui il testo, mandato a capo
     * sulla larghezza del box, non supera l'altezza del box.
     */
    private fun fitText(text: String, width: Float, height: Float): StaticLayout {
        val layoutWidth = max(1, width.toInt())
        var lo = minTextSize
        var hi = max(minTextSize, height)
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
