package com.cni.halation

import android.graphics.Bitmap
import android.media.Image
import kotlin.math.abs
import kotlin.math.max

/**
 * Looks at small preview frames to build the histogram, the focus peaking and
 * zebra overlay, and the brightness reading used by semi-auto exposure.
 */
class Analyzer(private val onResult: (Analysis) -> Unit) {

    class Analysis(val histogram: IntArray, val overlay: Bitmap?, val meanLuma: Float)

    @Volatile var peaking = false
    @Volatile var zebras = false

    private var frame = 0
    private val bitmaps = arrayOfNulls<Bitmap>(3)
    private var which = 0
    private var pixels = IntArray(0)
    private var lum = IntArray(0)

    fun analyze(img: Image, sensorOrientation: Int) {
        frame++
        if (frame % 2 != 0) return

        val plane = img.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        val w = img.width
        val h = img.height
        val step = max(1, w / 320)
        val gw = w / step
        val gh = h / step
        if (gw < 3 || gh < 3) return
        if (lum.size != gw * gh) lum = IntArray(gw * gh)

        val histo = IntArray(256)
        var sum = 0L
        var wsum = 0L
        for (gy in 0 until gh) {
            val rowOff = gy * step * rowStride
            val midY = gy > gh / 4 && gy < gh * 3 / 4
            for (gx in 0 until gw) {
                val v = buf.get(rowOff + gx * step * pixStride).toInt() and 0xFF
                lum[gy * gw + gx] = v
                histo[v]++
                val wgt = if (midY && gx > gw / 4 && gx < gw * 3 / 4) 3 else 1
                sum += (v * wgt).toLong()
                wsum += wgt.toLong()
            }
        }
        val mean = sum.toFloat() / max(1L, wsum)

        var bmp: Bitmap? = null
        val doPeak = peaking
        val doZebra = zebras
        if (doPeak || doZebra) {
            val rotated = sensorOrientation == 90 || sensorOrientation == 270
            val ow = if (rotated) gh else gw
            val oh = if (rotated) gw else gh
            if (pixels.size != ow * oh) pixels = IntArray(ow * oh)
            java.util.Arrays.fill(pixels, 0)
            val zebraColour = 0xCCFF3B30.toInt()
            val peakColour = 0xFF39FF6A.toInt()
            for (gy in 1 until gh - 1) {
                for (gx in 1 until gw - 1) {
                    val i = gy * gw + gx
                    val v = lum[i]
                    var ox: Int
                    var oy: Int
                    when (sensorOrientation) {
                        90 -> { ox = gh - 1 - gy; oy = gx }
                        270 -> { ox = gy; oy = gw - 1 - gx }
                        180 -> { ox = gw - 1 - gx; oy = gh - 1 - gy }
                        else -> { ox = gx; oy = gy }
                    }
                    var c = 0
                    if (doZebra && v >= 248 && ((ox + oy) / 4) % 2 == 0) {
                        c = zebraColour
                    } else if (doPeak) {
                        val g = abs(lum[i + 1] - lum[i - 1]) + abs(lum[i + gw] - lum[i - gw])
                        if (g > 64) c = peakColour
                    }
                    if (c != 0) pixels[oy * ow + ox] = c
                }
            }
            var b = bitmaps[which]
            if (b == null || b.width != ow || b.height != oh) {
                b = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
                bitmaps[which] = b
            }
            b!!.setPixels(pixels, 0, ow, 0, 0, ow, oh)
            bmp = b
            which = (which + 1) % bitmaps.size
        }
        onResult(Analysis(histo, bmp, mean))
    }
}
