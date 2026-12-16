package com.resolutionstudy

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure resampling code. Always reads from the original pixel array and never
 * modifies it. Pixels are non-premultiplied ARGB ints (android.graphics.Color layout).
 */
object Resampler {

    /** Highest slider step: the first step at which both sides have reached 1 pixel. */
    fun maxStep(w: Int, h: Int): Int {
        val longest = max(w, h).toLong()
        var steps = 0
        var span = 1L
        while (span < longest) {
            span = span shl 1
            steps++
        }
        return steps
    }

    /** Size of one side at a step: original / 2^step, rounded half up, never below 1. */
    fun dim(size: Int, step: Int): Int =
        max(1, floor(size.toDouble() / (1L shl step).toDouble() + 0.5).toInt())

    /**
     * Area averaging. Every output pixel is the exact area-weighted mean of the source
     * region it covers (fractional edge coverage is honoured, so non-integer ratios are
     * correct). Colour is weighted by alpha, which is the correct mean for transparent
     * images and identical to a plain mean for opaque ones. Returns null if cancelled.
     */
    fun area(src: IntArray, w: Int, h: Int, ow: Int, oh: Int, cancelled: () -> Boolean): IntArray? {
        val out = IntArray(ow * oh)
        if (ow == w && oh == h) {
            System.arraycopy(src, 0, out, 0, out.size)
            return out
        }
        val stepX = w.toDouble() / ow
        val stepY = h.toDouble() / oh

        val colStart = DoubleArray(ow)
        val colEnd = DoubleArray(ow)
        val colFirst = IntArray(ow)
        val colLast = IntArray(ow) // exclusive
        for (i in 0 until ow) {
            val a = i * stepX
            val b = if (i == ow - 1) w.toDouble() else (i + 1) * stepX
            colStart[i] = a
            colEnd[i] = b
            colFirst[i] = floor(a).toInt()
            colLast[i] = min(w, ceil(b).toInt())
        }

        for (j in 0 until oh) {
            if (cancelled()) return null
            val ya = j * stepY
            val yb = if (j == oh - 1) h.toDouble() else (j + 1) * stepY
            val rowFirst = floor(ya).toInt()
            val rowLast = min(h, ceil(yb).toInt())

            for (i in 0 until ow) {
                val xa = colStart[i]
                val xb = colEnd[i]
                var sumW = 0.0
                var sumA = 0.0
                var sumR = 0.0
                var sumG = 0.0
                var sumB = 0.0

                for (y in rowFirst until rowLast) {
                    if ((y and 63) == 0 && cancelled()) return null
                    val wy = min(y + 1.0, yb) - max(y.toDouble(), ya)
                    if (wy <= 0.0) continue
                    val base = y * w
                    for (x in colFirst[i] until colLast[i]) {
                        val wx = min(x + 1.0, xb) - max(x.toDouble(), xa)
                        if (wx <= 0.0) continue
                        val weight = wx * wy
                        val p = src[base + x]
                        val alphaWeight = (p ushr 24).toDouble() * weight
                        sumW += weight
                        sumA += alphaWeight
                        sumR += ((p shr 16) and 0xFF) * alphaWeight
                        sumG += ((p shr 8) and 0xFF) * alphaWeight
                        sumB += (p and 0xFF) * alphaWeight
                    }
                }

                val alpha = if (sumW > 0.0) sumA / sumW else 0.0
                val outA = (alpha + 0.5).toInt().coerceIn(0, 255)
                var red = 0
                var green = 0
                var blue = 0
                if (sumA > 0.0) {
                    red = (sumR / sumA + 0.5).toInt().coerceIn(0, 255)
                    green = (sumG / sumA + 0.5).toInt().coerceIn(0, 255)
                    blue = (sumB / sumA + 0.5).toInt().coerceIn(0, 255)
                }
                out[j * ow + i] = (outA shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        return out
    }

    /**
     * Nearest neighbour. Each output pixel takes the source pixel that contains the
     * centre of the output pixel. Returns null if cancelled.
     */
    fun nearest(src: IntArray, w: Int, h: Int, ow: Int, oh: Int, cancelled: () -> Boolean): IntArray? {
        val out = IntArray(ow * oh)
        val xs = IntArray(ow) { i -> min(w - 1, floor((i + 0.5) * w / ow).toInt()) }
        for (j in 0 until oh) {
            if (cancelled()) return null
            val sy = min(h - 1, floor((j + 0.5) * h / oh).toInt())
            val base = sy * w
            val outBase = j * ow
            for (i in 0 until ow) {
                out[outBase + i] = src[base + xs[i]]
            }
        }
        return out
    }
}
