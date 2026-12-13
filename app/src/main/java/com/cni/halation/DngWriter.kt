package com.cni.halation

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.os.Build
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

/**
 * Halation's own DNG writer. Used when the phone's camera data is incomplete
 * (Nubia's hidden lenses leave out the colour calibration Android's DngCreator needs).
 * Colour information is built from each shot's own white balance and colour matrix.
 */
object DngWriter {

    private class Entry(val tag: Int, val type: Int, val count: Int, var data: ByteArray)

    private const val BYTE = 1
    private const val ASCII = 2
    private const val SHORT = 3
    private const val LONG = 4
    private const val RATIONAL = 5
    private const val SRATIONAL = 10

    // Linear sRGB (D65) to XYZ
    private val SRGB_TO_XYZ = arrayOf(
        doubleArrayOf(0.4124564, 0.3575761, 0.1804375),
        doubleArrayOf(0.2126729, 0.7151522, 0.0721750),
        doubleArrayOf(0.0193339, 0.1191920, 0.9503041)
    )

    fun write(
        output: OutputStream,
        image: Image,
        chars: CameraCharacteristics,
        result: CaptureResult,
        exifOrientation: Int,
        lensLabel: String
    ) {
        val w = image.width
        val h = image.height
        val entries = mutableListOf<Entry>()

        fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        fun shorts(tag: Int, vararg v: Int) {
            val b = le(v.size * 2); v.forEach { b.putShort(it.toShort()) }
            entries.add(Entry(tag, SHORT, v.size, b.array()))
        }
        fun longs(tag: Int, vararg v: Long) {
            val b = le(v.size * 4); v.forEach { b.putInt(it.toInt()) }
            entries.add(Entry(tag, LONG, v.size, b.array()))
        }
        fun bytes(tag: Int, vararg v: Int) {
            entries.add(Entry(tag, BYTE, v.size, ByteArray(v.size) { v[it].toByte() }))
        }
        fun ascii(tag: Int, s: String) {
            val raw = (s + "\u0000").toByteArray(Charsets.US_ASCII)
            entries.add(Entry(tag, ASCII, raw.size, raw))
        }
        fun rationals(tag: Int, signed: Boolean, vararg v: Double) {
            val den = 10000
            val b = le(v.size * 8)
            v.forEach {
                val num = (it * den).roundToLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                b.putInt(num.toInt()); b.putInt(den)
            }
            entries.add(Entry(tag, if (signed) SRATIONAL else RATIONAL, v.size, b.array()))
        }

        // ---- sensor layout
        val cfa = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> intArrayOf(1, 0, 2, 1)
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> intArrayOf(1, 2, 0, 1)
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> intArrayOf(2, 1, 1, 0)
            else -> intArrayOf(0, 1, 1, 2)
        }

        val black = DoubleArray(4) { 64.0 }
        val dynBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if (dynBlack != null && dynBlack.size >= 4) {
            for (i in 0 until 4) black[i] = dynBlack[i].toDouble()
        } else if (pattern != null) {
            for (i in 0 until 4) black[i] = pattern.getOffsetForIndex(i % 2, i / 2).toDouble()
        }
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
            ?: 1023

        // ---- colour: camera RGB -> XYZ = SRGB_TO_XYZ * CCM * diag(gains)
        val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val gains = if (g != null) {
            doubleArrayOf(g.red.toDouble(), ((g.greenEven + g.greenOdd) / 2f).toDouble(), g.blue.toDouble())
        } else doubleArrayOf(1.0, 1.0, 1.0)
        val t = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccm = Array(3) { r -> DoubleArray(3) { c -> if (t != null) t.getElement(c, r).toDouble() else if (r == c) 1.0 else 0.0 } }
        val camToXyz = multiply(SRGB_TO_XYZ, multiply(ccm, diag(gains)))
        val xyzToCam = invert(camToXyz) ?: invert(multiply(SRGB_TO_XYZ, diag(gains))) ?: identity()

        val neutralPoint = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val neutral = if (neutralPoint != null && neutralPoint.size >= 3) {
            DoubleArray(3) { neutralPoint[it].toDouble() }
        } else {
            doubleArrayOf(gains[1] / gains[0], 1.0, gains[1] / gains[2])
        }

        // ---- exposure info
        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
        val aperture = result.get(CaptureResult.LENS_APERTURE)
            ?: chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH)
            ?: chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f

        // ---- tags (sorted by tag number when written)
        longs(254, 0)
        longs(256, w.toLong())
        longs(257, h.toLong())
        shorts(258, 16)
        shorts(259, 1)
        shorts(262, 32803)
        ascii(271, Build.MANUFACTURER)
        ascii(272, Build.MODEL)
        longs(273, 0) // strip offset, filled in below
        shorts(274, exifOrientation)
        shorts(277, 1)
        longs(278, h.toLong())
        longs(279, w.toLong() * h * 2)
        shorts(284, 1)
        ascii(305, "Halation")
        shorts(33421, 2, 2)
        bytes(33422, *cfa)
        if (expNs > 0) {
            val b = le(8); b.putInt((expNs / 1000).toInt().coerceAtLeast(1)); b.putInt(1_000_000)
            entries.add(Entry(33434, RATIONAL, 1, b.array()))
        }
        if (aperture > 0f) rationals(33437, false, aperture.toDouble())
        if (iso > 0) shorts(34855, iso.coerceAtMost(65535))
        if (focal > 0f) rationals(37386, false, focal.toDouble())
        bytes(50706, 1, 4, 0, 0)
        bytes(50707, 1, 1, 0, 0)
        ascii(50708, "${Build.MANUFACTURER} ${Build.MODEL} $lensLabel")
        bytes(50710, 0, 1, 2)
        shorts(50711, 1)
        shorts(50713, 2, 2)
        rationals(50714, false, *black)
        longs(50717, white.toLong())
        rationals(50721, true, *flatten(xyzToCam))
        rationals(50728, false, *neutral)
        shorts(50778, 21) // D65

        entries.sortBy { it.tag }

        // ---- layout
        val ifdSize = 2 + entries.size * 12 + 4
        var extraOffset = 8 + ifdSize
        val offsets = IntArray(entries.size)
        for ((i, e) in entries.withIndex()) {
            if (e.data.size > 4) {
                offsets[i] = extraOffset
                extraOffset += e.data.size + (e.data.size % 2)
            }
        }
        val imageOffset = extraOffset + (extraOffset % 4)
        entries.first { it.tag == 273 }.data = le(4).putInt(imageOffset).array()

        // ---- write
        val out = BufferedOutputStream(output, 1 shl 16)
        val header = le(8)
        header.put('I'.code.toByte()); header.put('I'.code.toByte())
        header.putShort(42.toShort()); header.putInt(8)
        out.write(header.array())

        val ifd = le(ifdSize)
        ifd.putShort(entries.size.toShort())
        for ((i, e) in entries.withIndex()) {
            ifd.putShort(e.tag.toShort())
            ifd.putShort(e.type.toShort())
            ifd.putInt(e.count)
            if (e.data.size <= 4) {
                val v = ByteArray(4); System.arraycopy(e.data, 0, v, 0, e.data.size)
                ifd.put(v)
            } else {
                ifd.putInt(offsets[i])
            }
        }
        ifd.putInt(0)
        out.write(ifd.array())

        var written = 8 + ifdSize
        for (e in entries) {
            if (e.data.size > 4) {
                out.write(e.data)
                written += e.data.size
                if (e.data.size % 2 == 1) {
                    out.write(0); written++
                }
            }
        }
        while (written < imageOffset) {
            out.write(0); written++
        }

        // ---- pixels (16-bit little endian, row by row)
        val plane = image.planes[0]
        val src = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val rowStride = plane.rowStride
        val rowBytes = w * 2
        val row = ByteArray(rowBytes)
        for (y in 0 until h) {
            src.position(y * rowStride)
            src.get(row, 0, rowBytes)
            out.write(row)
        }
        out.flush()
    }

    private fun identity() = Array(3) { r -> DoubleArray(3) { c -> if (r == c) 1.0 else 0.0 } }

    private fun diag(v: DoubleArray) = Array(3) { r -> DoubleArray(3) { c -> if (r == c) v[r] else 0.0 } }

    private fun multiply(a: Array<DoubleArray>, b: Array<DoubleArray>) =
        Array(3) { r -> DoubleArray(3) { c -> a[r][0] * b[0][c] + a[r][1] * b[1][c] + a[r][2] * b[2][c] } }

    private fun flatten(m: Array<DoubleArray>) = DoubleArray(9) { m[it / 3][it % 3] }

    private fun invert(m: Array<DoubleArray>): Array<DoubleArray>? {
        val a = m[0][0]; val b = m[0][1]; val c = m[0][2]
        val d = m[1][0]; val e = m[1][1]; val f = m[1][2]
        val g = m[2][0]; val h = m[2][1]; val i = m[2][2]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (kotlin.math.abs(det) < 1e-12) return null
        val inv = arrayOf(
            doubleArrayOf(e * i - f * h, c * h - b * i, b * f - c * e),
            doubleArrayOf(f * g - d * i, a * i - c * g, c * d - a * f),
            doubleArrayOf(d * h - e * g, b * g - a * h, a * e - b * d)
        )
        for (r in 0 until 3) for (col in 0 until 3) inv[r][col] /= det
        return inv
    }
}
