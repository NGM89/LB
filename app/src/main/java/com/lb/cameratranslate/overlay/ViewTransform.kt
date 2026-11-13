package com.lb.cameratranslate.overlay

import kotlin.math.max

/**
 * Trasformazione bitmap → vista: scala uniforme più traslazione.
 *
 * Calcolata come "center crop", la stessa regola della PreviewView con scaleType fillCenter.
 * Quando il bitmap è già ritagliato sull'area visibile le proporzioni coincidono con quelle della vista,
 * quindi la traslazione è (quasi) zero e la scala riempie esattamente lo schermo.
 *
 * È volutamente codice Kotlin puro, senza classi Android, così si può testare sulla JVM.
 */
data class ViewTransform(val scale: Float, val dx: Float, val dy: Float) {

    fun mapX(x: Float): Float = x * scale + dx

    fun mapY(y: Float): Float = y * scale + dy

    /** Trasforma sul posto un array di coppie (x, y). */
    fun mapPoints(points: FloatArray) {
        var i = 0
        while (i + 1 < points.size) {
            points[i] = mapX(points[i])
            points[i + 1] = mapY(points[i + 1])
            i += 2
        }
    }

    companion object {
        fun centerCrop(sourceWidth: Int, sourceHeight: Int, viewWidth: Int, viewHeight: Int): ViewTransform {
            require(sourceWidth > 0 && sourceHeight > 0) { "Sorgente vuota: ${sourceWidth}x$sourceHeight" }
            val scale = max(viewWidth / sourceWidth.toFloat(), viewHeight / sourceHeight.toFloat())
            return ViewTransform(
                scale = scale,
                dx = (viewWidth - sourceWidth * scale) / 2f,
                dy = (viewHeight - sourceHeight * scale) / 2f,
            )
        }
    }
}
