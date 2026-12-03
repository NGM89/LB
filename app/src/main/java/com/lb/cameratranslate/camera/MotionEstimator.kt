package com.lb.cameratranslate.camera

import android.graphics.Matrix
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Stima il movimento della scena tra un frame e il successivo, così l'overlay può seguire il testo
 * a ogni frame della fotocamera anche se l'OCR gira solo poche volte al secondo.
 *
 * Il frame viene ridotto a una piccola immagine in scala di grigi (circa [TARGET_WIDTH] pixel di larghezza):
 *  1. si cerca la traslazione globale su una piramide di risoluzioni (dalla più grossolana alla più fine),
 *     minimizzando la somma delle differenze assolute;
 *  2. attorno a quella traslazione si cercano gli spostamenti locali di una griglia di zone, con precisione
 *     sub-pixel;
 *  3. dagli spostamenti delle zone con abbastanza dettaglio si ricava, ai minimi quadrati, una similitudine
 *     (traslazione + zoom + rotazione), scartando le zone incoerenti (es. un oggetto che si muove da solo).
 *
 * Il movimento è espresso nelle coordinate del bitmap ritagliato usato dall'OCR (vedi [TextAnalyzer]).
 */
class MotionEstimator {

    private class Gray(val w: Int, val h: Int, val px: IntArray) {
        operator fun get(x: Int, y: Int) = px[y * w + x]

        fun half(): Gray {
            val hw = w / 2
            val hh = h / 2
            val out = IntArray(hw * hh)
            for (y in 0 until hh) for (x in 0 until hw) {
                val i = 2 * y * w + 2 * x
                out[y * hw + x] = (px[i] + px[i + 1] + px[i + w] + px[i + w + 1]) shr 2
            }
            return Gray(hw, hh, out)
        }
    }

    private var previous: List<Gray>? = null
    private var rowRead = ByteArray(0)
    private var rowRead2 = ByteArray(0)

    /** Dimenticare il frame precedente (es. dopo una pausa): il prossimo frame non produce movimento. */
    fun reset() {
        previous = null
    }

    /**
     * @return la trasformazione che porta un punto del frame precedente nella posizione corrispondente
     *   del frame attuale, in coordinate del ritaglio [crop]; null al primo frame o se la stima non è affidabile.
     */
    fun estimate(image: ImageProxy, crop: Rect): Matrix? {
        val level0 = downscale(image, crop) ?: return null
        val pyramid = buildList {
            add(level0)
            var g = level0
            repeat(PYRAMID_LEVELS - 1) {
                g = g.half()
                add(g)
            }
        }
        val prev = previous
        previous = pyramid
        if (prev == null || prev[0].w != level0.w || prev[0].h != level0.h) return null

        // 1. Traslazione globale, dal livello più grossolano fino a metà risoluzione (a piena risoluzione
        //    la affinano già le zone locali).
        var dx = 0
        var dy = 0
        for (level in PYRAMID_LEVELS - 1 downTo 1) {
            if (level != PYRAMID_LEVELS - 1) {
                dx *= 2
                dy *= 2
            }
            val range = if (level == PYRAMID_LEVELS - 1) COARSE_RANGE else 2
            // Area di confronto: tutta l'immagine, tranne i bordi che con lo spostamento uscirebbero dal frame.
            val g = prev[level]
            val x0 = range + 1 + max(0, -dx)
            val y0 = range + 1 + max(0, -dy)
            val x1 = g.w - range - 1 - max(0, dx)
            val y1 = g.h - range - 1 - max(0, dy)
            val best = searchTranslation(g, pyramid[level], x0, y0, x1, y1, dx, dy, range) ?: return null
            dx = best.first
            dy = best.second
        }
        dx *= 2
        dy *= 2

        // 2. Spostamenti locali su una griglia di zone, attorno alla traslazione globale.
        val a = prev[0]
        val b = level0
        val px = ArrayList<Float>(); val py = ArrayList<Float>()
        val qx = ArrayList<Float>(); val qy = ArrayList<Float>()
        val weights = ArrayList<Float>()
        val cellW = a.w / GRID
        val cellH = a.h / GRID
        val half = min(cellW, cellH) / 2 - LOCAL_RANGE - 1
        if (half >= 6) {
            for (gy in 0 until GRID) for (gx in 0 until GRID) {
                val cx = gx * cellW + cellW / 2
                val cy = gy * cellH + cellH / 2
                val x0 = cx - half; val y0 = cy - half
                val x1 = cx + half; val y1 = cy + half
                if (x0 + dx - LOCAL_RANGE < 0 || y0 + dy - LOCAL_RANGE < 0 ||
                    x1 + dx + LOCAL_RANGE >= b.w || y1 + dy + LOCAL_RANGE >= b.h
                ) continue
                val texture = texture(a, x0, y0, x1, y1)
                if (texture < MIN_TEXTURE) continue // zona uniforme: lo spostamento non è determinabile
                val local = searchSubPixel(a, b, x0, y0, x1, y1, dx, dy, LOCAL_RANGE) ?: continue
                px += cx.toFloat(); py += cy.toFloat()
                qx += cx + local.first; qy += cy + local.second
                weights += texture
            }
        }

        // 3. Similitudine ai minimi quadrati, con un passaggio di eliminazione delle zone incoerenti.
        val small = fitSimilarity(px, py, qx, qy, weights)?.let { first ->
            val keep = px.indices.filter { i -> residual(first, px[i], py[i], qx[i], qy[i]) <= MAX_RESIDUAL }
            if (keep.size >= MIN_POINTS && keep.size < px.size) {
                fitSimilarity(keep.map { px[it] }, keep.map { py[it] }, keep.map { qx[it] },
                    keep.map { qy[it] }, keep.map { weights[it] }) ?: first
            } else {
                first
            }
        } ?: floatArrayOf(1f, 0f, dx.toFloat(), dy.toFloat())

        // Da coordinate dell'immagine ridotta a coordinate del ritaglio.
        val factor = crop.width().toFloat() / level0.w
        val m = Matrix()
        m.setValues(floatArrayOf(
            small[0], -small[1], small[2] * factor,
            small[1], small[0], small[3] * factor,
            0f, 0f, 1f,
        ))
        return m
    }

    /** Riduce il ritaglio a ~[TARGET_WIDTH] pixel di larghezza, usando il canale verde come luminanza. */
    private fun downscale(image: ImageProxy, crop: Rect): Gray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (crop.width() < TARGET_WIDTH || crop.height() < TARGET_WIDTH) return null
        val step = crop.width().toFloat() / TARGET_WIDTH
        // Dimensioni multiple di 2^(livelli-1), così ogni livello della piramide si dimezza esattamente.
        val unit = 1 shl (PYRAMID_LEVELS - 1)
        val w = TARGET_WIDTH / unit * unit
        val h = (crop.height() / step).toInt() / unit * unit
        val out = IntArray(w * h)
        val quarter = max(1, (step / 4).roundToInt())
        // Le due righe sorgenti vengono copiate in blocco: leggere il ByteBuffer un byte alla volta è molto lento.
        val rowBytes = crop.width() * pixelStride
        if (rowRead.size < rowBytes) {
            rowRead = ByteArray(rowBytes)
            rowRead2 = ByteArray(rowBytes)
        }
        val src = buffer.duplicate()
        val xs = IntArray(w) { ((it * step).toInt()) * pixelStride + 1 } // +1: canale verde
        val xs2 = IntArray(w) { min((it * step).toInt() + quarter, crop.width() - 1) * pixelStride + 1 }
        for (y in 0 until h) {
            val sy = crop.top + (y * step).toInt()
            val sy2 = min(sy + quarter, crop.bottom - 1)
            src.position(sy * rowStride + crop.left * pixelStride)
            src.get(rowRead, 0, rowBytes)
            src.position(sy2 * rowStride + crop.left * pixelStride)
            src.get(rowRead2, 0, rowBytes)
            for (x in 0 until w) {
                // Media di 4 campioni: riduce l'aliasing senza leggere tutti i pixel.
                val v = (rowRead[xs[x]].toInt() and 0xFF) + (rowRead[xs2[x]].toInt() and 0xFF) +
                    (rowRead2[xs[x]].toInt() and 0xFF) + (rowRead2[xs2[x]].toInt() and 0xFF)
                out[y * w + x] = v shr 2
            }
        }
        return Gray(w, h, out)
    }

    /** Cerca la traslazione intera che minimizza la differenza media nel rettangolo [x0,x1)×[y0,y1) di [a]. */
    private fun searchTranslation(
        a: Gray, b: Gray, x0: Int, y0: Int, x1: Int, y1: Int, cx: Int, cy: Int, range: Int,
    ): Pair<Int, Int>? {
        if (x1 - x0 < 8 || y1 - y0 < 8) return null
        var best = Long.MAX_VALUE
        var bx = cx; var by = cy
        for (oy in cy - range..cy + range) for (ox in cx - range..cx + range) {
            val cost = sad(a, b, x0, y0, x1, y1, ox, oy, best)
            if (cost < best) {
                best = cost; bx = ox; by = oy
            }
        }
        return if (best == Long.MAX_VALUE) null else bx to by
    }

    /** Come [searchTranslation], con affinamento sub-pixel (parabola sui costi vicini al minimo). */
    private fun searchSubPixel(
        a: Gray, b: Gray, x0: Int, y0: Int, x1: Int, y1: Int, cx: Int, cy: Int, range: Int,
    ): Pair<Float, Float>? {
        val size = 2 * range + 1
        val costs = LongArray(size * size)
        var best = Long.MAX_VALUE
        var bi = -1
        for (j in 0 until size) for (i in 0 until size) {
            // Un pixel su due in ogni direzione: 4 volte più veloce, la precisione sub-pixel resta.
            val c = sad(a, b, x0, y0, x1, y1, cx - range + i, cy - range + j, Long.MAX_VALUE, step = 2)
            costs[j * size + i] = c
            if (c < best) {
                best = c; bi = j * size + i
            }
        }
        if (bi < 0) return null
        val i = bi % size
        val j = bi / size
        // Minimo sul bordo della ricerca: probabile zona ripetitiva o spostamento fuori portata.
        if (i == 0 || j == 0 || i == size - 1 || j == size - 1) return null
        fun refine(l: Long, c: Long, r: Long): Float {
            val den = (l - 2 * c + r).toFloat()
            return if (den <= 0f) 0f else ((l - r) / (2f * den)).coerceIn(-0.5f, 0.5f)
        }
        val fx = refine(costs[j * size + i - 1], best, costs[j * size + i + 1])
        val fy = refine(costs[(j - 1) * size + i], best, costs[(j + 1) * size + i])
        return (cx - range + i + fx) to (cy - range + j + fy)
    }

    /** Somma delle differenze assolute; si interrompe appena supera [limit]. */
    private fun sad(
        a: Gray, b: Gray, x0: Int, y0: Int, x1: Int, y1: Int, ox: Int, oy: Int, limit: Long, step: Int = 1,
    ): Long {
        var sum = 0L
        for (y in y0 until y1 step step) {
            val by = y + oy
            if (by < 0 || by >= b.h) return Long.MAX_VALUE
            val rowA = y * a.w
            val rowB = by * b.w
            for (x in x0 until x1 step step) {
                val bx = x + ox
                if (bx < 0 || bx >= b.w) return Long.MAX_VALUE
                sum += abs(a.px[rowA + x] - b.px[rowB + bx])
            }
            if (sum >= limit) return sum
        }
        return sum
    }

    /** Energia media del gradiente: misura quanto dettaglio c'è nella zona. */
    private fun texture(g: Gray, x0: Int, y0: Int, x1: Int, y1: Int): Float {
        var sum = 0L
        for (y in y0 until y1 - 1) for (x in x0 until x1 - 1) {
            sum += abs(g[x + 1, y] - g[x, y]) + abs(g[x, y + 1] - g[x, y])
        }
        return sum.toFloat() / ((x1 - x0 - 1) * (y1 - y0 - 1))
    }

    /**
     * Similitudine q = [a -b; b a]·p + t ai minimi quadrati pesati.
     * @return [a, b, tx, ty], oppure null con troppi pochi punti o risultato implausibile.
     */
    private fun fitSimilarity(
        px: List<Float>, py: List<Float>, qx: List<Float>, qy: List<Float>, w: List<Float>,
    ): FloatArray? {
        if (px.size < MIN_POINTS) return null
        var sw = 0f; var pmx = 0f; var pmy = 0f; var qmx = 0f; var qmy = 0f
        for (i in px.indices) {
            sw += w[i]; pmx += w[i] * px[i]; pmy += w[i] * py[i]; qmx += w[i] * qx[i]; qmy += w[i] * qy[i]
        }
        pmx /= sw; pmy /= sw; qmx /= sw; qmy /= sw
        var num1 = 0f; var num2 = 0f; var den = 0f
        for (i in px.indices) {
            val ax = px[i] - pmx; val ay = py[i] - pmy
            val bx = qx[i] - qmx; val by = qy[i] - qmy
            num1 += w[i] * (ax * bx + ay * by)
            num2 += w[i] * (ax * by - ay * bx)
            den += w[i] * (ax * ax + ay * ay)
        }
        if (den <= 0f) return null
        val a = num1 / den
        val b = num2 / den
        val scale = sqrt(a * a + b * b)
        if (scale < 1f - MAX_SCALE_CHANGE || scale > 1f + MAX_SCALE_CHANGE || abs(b) > MAX_ROTATION) return null
        return floatArrayOf(a, b, qmx - (a * pmx - b * pmy), qmy - (b * pmx + a * pmy))
    }

    private fun residual(s: FloatArray, px: Float, py: Float, qx: Float, qy: Float): Float {
        val ex = s[0] * px - s[1] * py + s[2] - qx
        val ey = s[1] * px + s[0] * py + s[3] - qy
        return sqrt(ex * ex + ey * ey)
    }

    private companion object {
        const val TARGET_WIDTH = 192
        const val PYRAMID_LEVELS = 3
        /** Ricerca al livello più grossolano (1/4): ±10 px = ±40 px dell'immagine ridotta. */
        const val COARSE_RANGE = 10
        const val GRID = 3
        const val LOCAL_RANGE = 3
        const val MIN_TEXTURE = 4f
        const val MIN_POINTS = 3
        const val MAX_RESIDUAL = 1.5f
        /** Variazioni massime plausibili tra due frame consecutivi. */
        const val MAX_SCALE_CHANGE = 0.08f
        const val MAX_ROTATION = 0.08f
    }
}
