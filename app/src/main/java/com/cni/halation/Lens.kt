package com.cni.halation

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Range
import android.util.Size
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One physical rear camera, with everything the app needs to drive it. */
class Lens(
    val id: String,
    val official: Boolean,
    val equivMm: Int,
    val chars: CameraCharacteristics,
    val sensorOrientation: Int,
    val activeArray: Rect,
    val isoRange: Range<Int>,
    val exposureRange: Range<Long>,
    val minFocusDiopters: Float,
    val hasRaw: Boolean,
    val evRange: Range<Int>,
    val evStep: Float,
    val hasZoomRatio: Boolean,
    val maxZoom: Float,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val hasOis: Boolean,
    val awbModes: IntArray,
    val jpegSize: Size,
    val rawSize: Size?,
    val previewSize: Size,
    val analysisSize: Size
)

object LensFinder {

    /** Finds all usable rear cameras, including ones the phone hides from the official list. */
    fun find(mgr: CameraManager): List<Lens> {
        val official = mgr.cameraIdList.toList()
        val ids = LinkedHashSet<String>()
        ids.addAll(official)
        for (i in 0..63) ids.add(i.toString())

        val found = mutableListOf<Lens>()
        for (id in ids) {
            val c = try {
                mgr.getCameraCharacteristics(id)
            } catch (e: Exception) {
                continue
            }
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) continue
            val lens = try {
                build(id, id in official, c, caps)
            } catch (e: Exception) {
                null
            } ?: continue
            // Skip duplicates of the same focal length (keeps the official one, as it is seen first)
            if (found.any { abs(it.equivMm - lens.equivMm) <= 3 }) continue
            found.add(lens)
        }
        return found.sortedBy { it.equivMm }
    }

    private fun area(s: Size) = s.width.toLong() * s.height

    private fun build(id: String, official: Boolean, c: CameraCharacteristics, caps: IntArray): Lens? {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val diag = sqrt(phys.width * phys.width + phys.height * phys.height)
        val equiv = (focal * 43.27f / diag).roundToInt()

        val jpeg = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { area(it) } ?: return null
        val aspect = jpeg.width.toFloat() / jpeg.height

        val raw = if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
            map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { area(it) }
        } else null

        val previews = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val preview = previews
            .filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= 1920 && it.height <= 1440 }
            .maxByOrNull { area(it) }
            ?: previews.filter { it.width <= 1920 }.maxByOrNull { area(it) }
            ?: Size(1440, 1080)

        val yuvs = map.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
        val analysis = yuvs
            .filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= 640 }
            .maxByOrNull { area(it) }
            ?: yuvs.minByOrNull { abs(it.width - 640) }
            ?: Size(640, 480)

        val zoomRange = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val maxDigital = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)

        return Lens(
            id = id,
            official = official,
            equivMm = equiv,
            chars = c,
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, jpeg.width, jpeg.height),
            isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200),
            exposureRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 333_000_000L),
            minFocusDiopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            hasRaw = raw != null,
            evRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0),
            evStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f,
            hasZoomRatio = zoomRange != null,
            maxZoom = zoomRange?.upper ?: maxDigital,
            maxAfRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
            maxAeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
            hasOis = ois.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON),
            awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf(1),
            jpegSize = jpeg,
            rawSize = raw,
            previewSize = preview,
            analysisSize = analysis
        )
    }
}
