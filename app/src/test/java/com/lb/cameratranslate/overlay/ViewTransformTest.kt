package com.lb.cameratranslate.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewTransformTest {

    private val eps = 0.01f

    @Test
    fun `bitmap ritagliato con le stesse proporzioni riempie la vista senza traslazione`() {
        // Frame 4:3 ruotato e ritagliato sull'area visibile di uno schermo 1080x2400.
        val t = ViewTransform.centerCrop(540, 1200, 1080, 2400)
        assertEquals(2f, t.scale, eps)
        assertEquals(0f, t.dx, eps)
        assertEquals(0f, t.dy, eps)
        assertEquals(1080f, t.mapX(540f), eps)
        assertEquals(2400f, t.mapY(1200f), eps)
    }

    @Test
    fun `bitmap piu largo della vista viene centrato tagliando i lati`() {
        // Frame 960x1280 senza ritaglio su schermo 1080x2400: si scala sull'altezza e si tagliano i lati.
        val t = ViewTransform.centerCrop(960, 1280, 1080, 2400)
        assertEquals(1.875f, t.scale, eps)
        assertEquals((1080f - 960f * 1.875f) / 2f, t.dx, eps)
        assertEquals(0f, t.dy, eps)
        // Il centro del bitmap finisce al centro della vista.
        assertEquals(540f, t.mapX(480f), eps)
        assertEquals(1200f, t.mapY(640f), eps)
    }

    @Test
    fun `bitmap piu alto della vista viene centrato tagliando sopra e sotto`() {
        val t = ViewTransform.centerCrop(1000, 1000, 1000, 500)
        assertEquals(1f, t.scale, eps)
        assertEquals(0f, t.dx, eps)
        assertEquals(-250f, t.dy, eps)
    }

    @Test
    fun `mapPoints trasforma tutte le coppie sul posto`() {
        val t = ViewTransform(scale = 2f, dx = 10f, dy = -5f)
        val pts = floatArrayOf(0f, 0f, 1f, 2f, 100f, 50f)
        t.mapPoints(pts)
        assertEquals(listOf(10f, -5f, 12f, -1f, 210f, 95f), pts.toList())
    }
}
