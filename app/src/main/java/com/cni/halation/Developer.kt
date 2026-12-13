package com.cni.halation

import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** A look, in the spirit of Sony's Creative Styles. */
class Look(
    val name: String,
    val contrast: Float,
    val saturation: Float,
    val sharpness: Float,
    val warmth: Float = 0f,
    val fade: Float = 0f,
    val mono: Boolean = false
)

object Looks {
    val ALL = listOf(
        Look("Standard", contrast = 0.30f, saturation = 1.08f, sharpness = 0.55f),
        Look("Neutral", contrast = 0.0f, saturation = 1.0f, sharpness = 0.35f),
        Look("Vivid", contrast = 0.50f, saturation = 1.30f, sharpness = 0.65f),
        Look("Portrait", contrast = 0.12f, saturation = 1.0f, sharpness = 0.25f, warmth = 0.03f),
        Look("Landscape", contrast = 0.45f, saturation = 1.22f, sharpness = 0.85f),
        Look("Film", contrast = -0.10f, saturation = 0.88f, sharpness = 0.25f, warmth = 0.04f, fade = 0.035f),
        Look("Mono", contrast = 0.40f, saturation = 0f, sharpness = 0.6f, mono = true)
    )
    val DRO_NAMES = arrayOf("Off", "Auto", "Low", "Mid", "High")
    val NR_NAMES = arrayOf("Low", "Std", "High")
}

class DevelopParams(
    val look: Int,
    val contrast: Int,     // -3..+3
    val saturation: Int,   // -3..+3
    val sharpness: Int,    // -3..+3
    val dro: Int,          // 0 off, 1 auto, 2 low, 3 mid, 4 high
    val nr: Int            // 0 low, 1 standard, 2 high
)

/**
 * Halation's own RAW development. A 16-bit-in, float pipeline:
 * black level, lens shading, white balance, demosaic (Malvar-He-Cutler), colour matrix,
 * area-specific noise reduction (edge-aware guided filter on luma, stronger on colour),
 * DRO-style local tone mapping, highlight roll-off, look, sharpening.
 */
object Developer {

    class Raw(val data: ShortArray, val w: Int, val h: Int)

    fun copyRaw(img: Image): Raw {
        val w = img.width
        val h = img.height
        val plane = img.planes[0]
        val src = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val rowStride = plane.rowStride
        val out = ShortArray(w * h)
        for (y in 0 until h) {
            src.position(y * rowStride)
            src.asShortBuffer().get(out, y * w, w)
        }
        return Raw(out, w, h)
    }

    /** Lens shading gain map, sampled bilinearly. */
    class Shading(private val a: FloatArray?, private val rows: Int, private val cols: Int, w: Int, h: Int) {
        private val sx = if (a != null) (cols - 1f) / max(1, w - 1) else 0f
        private val sy = if (a != null) (rows - 1f) / max(1, h - 1) else 0f

        fun gain(ch: Int, x: Int, y: Int): Float {
            val m = a ?: return 1f
            val fx = x * sx
            val fy = y * sy
            val ix = min(fx.toInt(), cols - 2)
            val iy = min(fy.toInt(), rows - 2)
            val tx = fx - ix
            val ty = fy - iy
            val base = ch * rows
            val v00 = m[(base + iy) * cols + ix]
            val v10 = m[(base + iy) * cols + ix + 1]
            val v01 = m[(base + iy + 1) * cols + ix]
            val v11 = m[(base + iy + 1) * cols + ix + 1]
            val top = v00 + (v10 - v00) * tx
            val bot = v01 + (v11 - v01) * tx
            return top + (bot - top) * ty
        }
    }

    private const val TILE = 256
    private const val MARGIN = 16
    private const val LOW = 8 // low-res scale factor for DRO

    private class Scratch(n: Int) {
        val cfa = FloatArray(n); val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n)
        val yn = FloatArray(n); val t0 = FloatArray(n)
        val mI = FloatArray(n); val mP = FloatArray(n); val cIP = FloatArray(n); val cII = FloatArray(n)
        val prod = FloatArray(n); val aa = FloatArray(n); val bb = FloatArray(n); val tmp = FloatArray(n)
    }

    // ---------------------------------------------------------------- LUTs

    private class Lut(val max: Float, size: Int, f: (Float) -> Float) {
        private val n = size - 1
        private val scale = n / max
        private val v = FloatArray(size) { f(it * max / n) }
        fun get(x: Float): Float {
            if (x <= 0f) return v[0]
            val p = x * scale
            if (p >= n) return v[n]
            val i = p.toInt()
            val t = p - i
            return v[i] + (v[i + 1] - v[i]) * t
        }
    }

    private fun srgbOetf(x: Float): Float =
        if (x <= 0.0031308f) 12.92f * x else (1.055 * x.toDouble().pow(1 / 2.4) - 0.055).toFloat()

    private fun shoulder(x: Float): Float {
        val k = 0.72f
        return if (x <= k) x else k + (1f - k) * (1f - kotlin.math.exp(-(x - k) / (1f - k)))
    }

    private val toGamma = Lut(2f, 8192) { it.toDouble().pow(1 / 2.2).toFloat() }
    private val toLinear = Lut(1.6f, 8192) { it.toDouble().pow(2.2).toFloat() }
    private val output = Lut(8f, 16384) { srgbOetf(shoulder(it)) }

    // ---------------------------------------------------------------- main

    fun develop(raw: Raw, chars: CameraCharacteristics, result: CaptureResult, p: DevelopParams): Bitmap {
        val w = raw.w
        val h = raw.h
        val data = raw.data

        // CFA layout: colour (0 R, 1 G, 2 B) and channel (0 R, 1 Geven, 2 Godd, 3 B) per 2x2 index
        val pat = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> intArrayOf(1, 0, 2, 1)
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> intArrayOf(1, 2, 0, 1)
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> intArrayOf(2, 1, 1, 0)
            else -> intArrayOf(0, 1, 1, 2)
        }
        val chan = IntArray(4) { i ->
            when (pat[i]) {
                0 -> 0
                2 -> 3
                else -> if (i < 2) 1 else 2
            }
        }

        // Black and white levels
        val black = FloatArray(4) { 64f }
        val dynBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val blp = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if (dynBlack != null && dynBlack.size >= 4) {
            for (i in 0 until 4) black[i] = dynBlack[i]
        } else if (blp != null) {
            for (i in 0 until 4) black[i] = blp.getOffsetForIndex(i % 2, i / 2).toFloat()
        }
        val white = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

        // Post-RAW digital gain the phone would have applied
        val boost = (result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100f

        // White balance gains, normalised so the smallest is 1 (so clipped highlights stay neutral)
        val gv = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val chGain = if (gv != null) floatArrayOf(gv.red, gv.greenEven, gv.greenOdd, gv.blue) else floatArrayOf(1f, 1f, 1f, 1f)
        val minGain = chGain.minOrNull()!!.coerceAtLeast(0.01f)
        for (i in 0 until 4) chGain[i] /= minGain
        val scale = FloatArray(4) { i -> chGain[chan[i]] / max(1f, white - black[i]) * boost }
        val clip = boost

        // Lens shading map
        val lsm = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val shRows = lsm?.rowCount ?: 0
        val shCols = lsm?.columnCount ?: 0
        val shading: FloatArray? = if (lsm != null && shRows > 1 && shCols > 1) {
            FloatArray(4 * shRows * shCols).also { a ->
                for (c in 0 until 4) for (r in 0 until shRows) for (col in 0 until shCols) {
                    a[(c * shRows + r) * shCols + col] = lsm.getGainFactor(c, col, r)
                }
            }
        } else null
        val shade = Shading(shading, shRows, shCols, w, h)

        // Colour matrix (white-balanced camera RGB -> linear sRGB)
        val t = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccm = FloatArray(9) { i ->
            if (t != null) t.getElement(i % 3, i / 3).toFloat() else if (i % 4 == 0) 1f else 0f
        }

        // Noise level (for area-specific noise reduction strength)
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        val np = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val sigmaRaw = if (np != null && np.isNotEmpty()) {
            val pr = np[min(1, np.size - 1)]
            sqrt(max(1e-12, pr.first * 0.18 + pr.second)).toFloat()
        } else {
            0.0025f * sqrt(iso / 100f)
        }
        val sigmaLin = sigmaRaw * chGain[1] * boost
        val sigmaG = sigmaLin * 1.16f
        val nrK = when (p.nr) {
            0 -> 1.0f
            2 -> 2.6f
            else -> 1.7f
        }
        val epsL = (nrK * sigmaG) * (nrK * sigmaG)
        val epsC = (nrK * 2.2f * sigmaG) * (nrK * 2.2f * sigmaG) + 1e-5f

        // ---------------- DRO: low-res base layer of log luminance
        val lw = max(4, w / LOW)
        val lh = max(4, h / LOW)
        val low = FloatArray(lw * lh)
        for (ly in 0 until lh) {
            for (lx in 0 until lw) {
                var rs = 0f; var gs = 0f; var bs = 0f
                val bx = lx * LOW
                val by = ly * LOW
                val sh = FloatArray(4) { shade.gain(chan[it], bx + LOW / 2, by + LOW / 2) }
                var qy = 0
                while (qy < LOW && by + qy + 1 < h) {
                    var qx = 0
                    while (qx < LOW && bx + qx + 1 < w) {
                        for (i in 0 until 4) {
                            val x = bx + qx + (i and 1)
                            val y = by + qy + (i shr 1)
                            val ci = ((y and 1) shl 1) or (x and 1)
                            val v = min(clip, ((data[y * w + x].toInt() and 0xFFFF) - black[ci]) * scale[ci] * sh[ci])
                            when (pat[ci]) {
                                0 -> rs += v
                                1 -> gs += v * 0.5f
                                else -> bs += v
                            }
                        }
                        qx += 2
                    }
                    qy += 2
                }
                val quads = (LOW / 2) * (LOW / 2)
                val lr = (ccm[0] * rs + ccm[1] * gs + ccm[2] * bs) / quads
                val lg = (ccm[3] * rs + ccm[4] * gs + ccm[5] * bs) / quads
                val lb = (ccm[6] * rs + ccm[7] * gs + ccm[8] * bs) / quads
                val lum = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                low[ly * lw + lx] = log2(max(lum, 1e-5f))
            }
        }
        val lowScratch = Scratch(lw * lh)
        val base = FloatArray(lw * lh)
        guided(low, low, base, lw, lh, max(2, max(lw, lh) / 32), 0.35f, lowScratch)
        val sorted = base.copyOf()
        sorted.sort()
        val p1 = sorted[(sorted.size * 0.01f).toInt()]
        val p99 = sorted[min(sorted.size - 1, (sorted.size * 0.99f).toInt())]
        val pivot = sorted[sorted.size / 2]
        val compress = when (p.dro) {
            0 -> 1f
            2 -> 0.85f
            3 -> 0.72f
            4 -> 0.6f
            else -> (7.5f / max(0.1f, p99 - p1)).coerceIn(0.6f, 1f)
        }
        // Gain map: exp2((base - pivot) * (compress - 1)), smooth so it is sampled bilinearly
        val gainMap = FloatArray(lw * lh) { exp2((base[it] - pivot) * (compress - 1f)) }

        // ---------------- look parameters
        val look = Looks.ALL[p.look.coerceIn(0, Looks.ALL.size - 1)]
        val contrast = (look.contrast + p.contrast * 0.1f).coerceIn(-0.5f, 1f)
        val saturation = if (look.mono) 0f else max(0f, look.saturation * (1f + p.saturation * 0.12f))
        val sharp = max(0f, look.sharpness + p.sharpness * 0.2f) * (if (p.nr == 2) 0.8f else 1f)
        val warmR = 1f + look.warmth
        val warmB = 1f - look.warmth
        val fade = look.fade

        // ---------------- full-resolution tiles
        val out = IntArray(w * h)
        val threads = max(1, Runtime.getRuntime().availableProcessors())
        val pool = Executors.newFixedThreadPool(threads)
        val maxTile = (TILE + 2 * MARGIN) * (TILE + 2 * MARGIN)
        val scratches = ThreadLocal<Scratch>()
        val errors = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

        var cy = 0
        while (cy < h) {
            var cx = 0
            while (cx < w) {
                val cx0 = cx; val cy0 = cy
                val cx1 = min(w, cx + TILE); val cy1 = min(h, cy + TILE)
                pool.execute {
                    try {
                        var s = scratches.get()
                        if (s == null) {
                            s = Scratch(maxTile); scratches.set(s)
                        }
                        tile(
                            s, data, w, h, cx0, cy0, cx1, cy1, pat, chan, black, scale, clip, shade,
                            ccm, epsL, epsC, gainMap, lw, lh, contrast, saturation, sharp, warmR, warmB, fade, out
                        )
                    } catch (e: Throwable) {
                        errors.compareAndSet(null, e)
                    }
                }
                cx += TILE
            }
            cy += TILE
        }
        pool.shutdown()
        pool.awaitTermination(5, TimeUnit.MINUTES)
        errors.get()?.let { throw it }

        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun log2(x: Float) = (kotlin.math.ln(x.toDouble()) / kotlin.math.ln(2.0)).toFloat()
    private fun exp2(x: Float) = 2.0.pow(x.toDouble()).toFloat()

    // ---------------------------------------------------------------- one tile

    private fun tile(
        s: Scratch, data: ShortArray, w: Int, h: Int,
        cx0: Int, cy0: Int, cx1: Int, cy1: Int,
        pat: IntArray, chan: IntArray, black: FloatArray, scale: FloatArray, clip: Float,
        shade: Shading,
        ccm: FloatArray, epsL: Float, epsC: Float,
        gainMap: FloatArray, lw: Int, lh: Int,
        contrast: Float, saturation: Float, sharp: Float, warmR: Float, warmB: Float, fade: Float,
        out: IntArray
    ) {
        val x0 = max(0, cx0 - MARGIN)
        val y0 = max(0, cy0 - MARGIN)
        val x1 = min(w, cx1 + MARGIN)
        val y1 = min(h, cy1 + MARGIN)
        val tw = x1 - x0
        val th = y1 - y0
        val n = tw * th
        val cfa = s.cfa; val r = s.r; val g = s.g; val b = s.b

        // 1. RAW -> normalised, shaded, white-balanced CFA values
        for (yy in 0 until th) {
            val y = y0 + yy
            for (xx in 0 until tw) {
                val x = x0 + xx
                val ci = ((y and 1) shl 1) or (x and 1)
                val v = ((data[y * w + x].toInt() and 0xFFFF) - black[ci]) * scale[ci] * shade.gain(chan[ci], x, y)
                cfa[yy * tw + xx] = if (v < 0f) 0f else if (v > clip) clip else v
            }
        }

        // 2. Demosaic (Malvar-He-Cutler)
        for (yy in 0 until th) {
            val interiorY = yy >= 2 && yy < th - 2
            for (xx in 0 until tw) {
                val ci = (((y0 + yy) and 1) shl 1) or ((x0 + xx) and 1)
                val colour = pat[ci]
                val hIsRed = pat[ci xor 1] == 0
                val idx = yy * tw + xx
                if (interiorY && xx >= 2 && xx < tw - 2) {
                    demosaicAt(idx, colour, hIsRed, r, g, b) { dx, dy -> cfa[idx + dy * tw + dx] }
                } else {
                    demosaicAt(idx, colour, hIsRed, r, g, b) { dx, dy ->
                        var px = xx + dx
                        var py = yy + dy
                        if (px < 0) px = -px
                        if (px >= tw) px = 2 * (tw - 1) - px
                        if (py < 0) py = -py
                        if (py >= th) py = 2 * (th - 1) - py
                        cfa[py.coerceIn(0, th - 1) * tw + px.coerceIn(0, tw - 1)]
                    }
                }
            }
        }

        // 3. Colour matrix, then gamma-encoded Y'CbCr (Y' in g, Cb in b, Cr in r)
        for (i in 0 until n) {
            val cr = r[i]; val cg = g[i]; val cb = b[i]
            val lr = max(0f, ccm[0] * cr + ccm[1] * cg + ccm[2] * cb)
            val lg = max(0f, ccm[3] * cr + ccm[4] * cg + ccm[5] * cb)
            val lb = max(0f, ccm[6] * cr + ccm[7] * cg + ccm[8] * cb)
            val gr = toGamma.get(lr); val gg = toGamma.get(lg); val gb = toGamma.get(lb)
            val yp = 0.2126f * gr + 0.7152f * gg + 0.0722f * gb
            g[i] = yp
            b[i] = gb - yp
            r[i] = gr - yp
        }

        // 4. Area-specific noise reduction: flat areas are smoothed, edges and texture kept.
        guided(g, g, s.yn, tw, th, 2, epsL, s)
        guided(s.yn, b, s.t0, tw, th, 6, epsC, s)
        System.arraycopy(s.t0, 0, b, 0, n)
        guided(s.yn, r, s.t0, tw, th, 6, epsC, s)
        System.arraycopy(s.t0, 0, r, 0, n)

        // 5. Back to linear RGB, DRO, highlight roll-off, sRGB, look
        for (yy in 0 until th) {
            val fy = ((y0 + yy) + 0.5f) / LOW - 0.5f
            val iy = floor(fy).toInt().coerceIn(0, lh - 2)
            val ty = (fy - iy).coerceIn(0f, 1f)
            for (xx in 0 until tw) {
                val i = yy * tw + xx
                val yp = s.yn[i]
                val gr = r[i] + yp
                val gb = b[i] + yp
                val gg = (yp - 0.2126f * gr - 0.0722f * gb) / 0.7152f
                var lr = toLinear.get(gr)
                var lg = toLinear.get(gg)
                var lb = toLinear.get(gb)

                // DRO gain (bilinear from the low-res map)
                val fx = ((x0 + xx) + 0.5f) / LOW - 0.5f
                val ix = floor(fx).toInt().coerceIn(0, lw - 2)
                val tx = (fx - ix).coerceIn(0f, 1f)
                val g00 = gainMap[iy * lw + ix]
                val g10 = gainMap[iy * lw + ix + 1]
                val g01 = gainMap[(iy + 1) * lw + ix]
                val g11 = gainMap[(iy + 1) * lw + ix + 1]
                val top = g00 + (g10 - g00) * tx
                val bot = g01 + (g11 - g01) * tx
                val gain = top + (bot - top) * ty
                lr *= gain * warmR; lg *= gain; lb *= gain * warmB

                var orr = output.get(lr)
                var og = output.get(lg)
                var ob = output.get(lb)

                if (contrast != 0f) {
                    orr = sCurve(orr, contrast); og = sCurve(og, contrast); ob = sCurve(ob, contrast)
                }
                if (fade > 0f) {
                    orr = fade + orr * (1f - fade); og = fade + og * (1f - fade); ob = fade + ob * (1f - fade)
                }
                if (saturation != 1f) {
                    val l = 0.2126f * orr + 0.7152f * og + 0.0722f * ob
                    orr = l + (orr - l) * saturation
                    og = l + (og - l) * saturation
                    ob = l + (ob - l) * saturation
                }
                r[i] = orr; g[i] = og; b[i] = ob
            }
        }

        // 6. Sharpening on luminance (unsharp mask, with halo limit)
        val doSharp = sharp > 0.01f
        if (doSharp) {
            for (i in 0 until n) s.t0[i] = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i]
            box(s.t0, s.aa, s.tmp, tw, th, 1)
        }

        // 7. Write the tile's core into the output image
        for (y in cy0 until cy1) {
            val yy = y - y0
            for (x in cx0 until cx1) {
                val i = yy * tw + (x - x0)
                var orr = r[i]; var og = g[i]; var ob = b[i]
                if (doSharp) {
                    val d = ((s.t0[i] - s.aa[i]) * sharp * 1.5f).coerceIn(-0.08f, 0.08f)
                    orr += d; og += d; ob += d
                }
                out[y * w + x] = (0xFF shl 24) or (to8(orr) shl 16) or (to8(og) shl 8) or to8(ob)
            }
        }
    }

    private fun to8(v: Float): Int {
        val i = (v * 255f + 0.5f).toInt()
        return if (i < 0) 0 else if (i > 255) 255 else i
    }

    private fun sCurve(x: Float, c: Float): Float {
        val v = x.coerceIn(0f, 1f)
        val s = v * v * (3f - 2f * v)
        return if (c >= 0f) v + (s - v) * c else (v - (s - v) * (-c)).coerceIn(0f, 1f)
    }

    private inline fun demosaicAt(
        idx: Int, colour: Int, hIsRed: Boolean,
        r: FloatArray, g: FloatArray, b: FloatArray,
        get: (Int, Int) -> Float
    ) {
        val c = get(0, 0)
        val n = get(0, -1); val s = get(0, 1); val w = get(-1, 0); val e = get(1, 0)
        val nn = get(0, -2); val ss = get(0, 2); val ww = get(-2, 0); val ee = get(2, 0)
        val diag = get(-1, -1) + get(1, -1) + get(-1, 1) + get(1, 1)
        when (colour) {
            1 -> {
                g[idx] = c
                val hz = max(0f, (5f * c + 4f * (w + e) - diag - (ww + ee) + 0.5f * (nn + ss)) * 0.125f)
                val vt = max(0f, (5f * c + 4f * (n + s) - diag - (nn + ss) + 0.5f * (ww + ee)) * 0.125f)
                if (hIsRed) {
                    r[idx] = hz; b[idx] = vt
                } else {
                    r[idx] = vt; b[idx] = hz
                }
            }
            else -> {
                val gAt = max(0f, (4f * c + 2f * (n + s + w + e) - (nn + ss + ww + ee)) * 0.125f)
                val other = max(0f, (6f * c + 2f * diag - 1.5f * (nn + ss + ww + ee)) * 0.125f)
                g[idx] = gAt
                if (colour == 0) {
                    r[idx] = c; b[idx] = other
                } else {
                    b[idx] = c; r[idx] = other
                }
            }
        }
    }

    // ---------------------------------------------------------------- filters

    /** Mean filter with a (2r+1) square window, edges handled by shrinking the window. */
    private fun box(src: FloatArray, dst: FloatArray, tmp: FloatArray, w: Int, h: Int, r: Int) {
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            var count = 0
            for (x in 0..min(r, w - 1)) {
                sum += src[row + x]; count++
            }
            for (x in 0 until w) {
                tmp[row + x] = sum / count
                val add = x + r + 1
                if (add < w) {
                    sum += src[row + add]; count++
                }
                val rem = x - r
                if (rem >= 0) {
                    sum -= src[row + rem]; count--
                }
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            var count = 0
            for (y in 0..min(r, h - 1)) {
                sum += tmp[y * w + x]; count++
            }
            for (y in 0 until h) {
                dst[y * w + x] = sum / count
                val add = y + r + 1
                if (add < h) {
                    sum += tmp[add * w + x]; count++
                }
                val rem = y - r
                if (rem >= 0) {
                    sum -= tmp[rem * w + x]; count--
                }
            }
        }
    }

    /** Guided filter (He et al.): edge-aware smoothing of p, guided by i. */
    private fun guided(i: FloatArray, p: FloatArray, out: FloatArray, w: Int, h: Int, r: Int, eps: Float, s: Scratch) {
        val n = w * h
        box(i, s.mI, s.tmp, w, h, r)
        box(p, s.mP, s.tmp, w, h, r)
        for (k in 0 until n) s.prod[k] = i[k] * p[k]
        box(s.prod, s.cIP, s.tmp, w, h, r)
        for (k in 0 until n) s.prod[k] = i[k] * i[k]
        box(s.prod, s.cII, s.tmp, w, h, r)
        for (k in 0 until n) {
            val mi = s.mI[k]
            val varI = s.cII[k] - mi * mi
            val cov = s.cIP[k] - mi * s.mP[k]
            val a = cov / (varI + eps)
            s.aa[k] = a
            s.bb[k] = s.mP[k] - a * mi
        }
        box(s.aa, s.mI, s.tmp, w, h, r)
        box(s.bb, s.mP, s.tmp, w, h, r)
        for (k in 0 until n) out[k] = s.mI[k] * i[k] + s.mP[k]
    }
}
