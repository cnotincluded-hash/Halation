package com.cni.halation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Everything the user can set. Null values mean "automatic". */
data class Settings(
    val pro: Boolean = false,
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val focusDiopters: Float? = null,
    val wbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO,
    val ev: Float = 0f,
    val zoomRatio: Float = 1f,
    val raw: Boolean = true,
    val sharpen: Int = 1,
    val develop: Boolean = true,
    val look: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 0,
    val sharpness: Int = 0,
    val dro: Int = 1,
    val nr: Int = 1,
    val compare: Boolean = false
)

class CameraEngine(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        fun onOpened(lens: Lens, rawActive: Boolean)
        fun onOpenFailed(lens: Lens, reason: String)
        fun onReadout(iso: Int, exposureNs: Long, focusDiopters: Float?)
        fun onShutterBusy(busy: Boolean)
        fun onSaved(uri: Uri?, message: String)
        fun onDeveloping(active: Boolean)
    }

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val camThread = HandlerThread("hal-cam").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val ioThread = HandlerThread("hal-io").apply { start() }
    private val ioHandler = Handler(ioThread.looper)
    private val anaThread = HandlerThread("hal-analysis").apply { start() }
    private val anaHandler = Handler(anaThread.looper)

    @Volatile var settings = Settings()
    @Volatile var deviceRotation = 0
    @Volatile var analyzer: Analyzer? = null
    @Volatile var busy = false
        private set

    private var lens: Lens? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var anaReader: ImageReader? = null
    private var rawInSession = false
    private var openToken = 0

    // Exposure memory and semi-auto metering
    private var lastIso = 100
    private var lastExp = 10_000_000L
    private var meterProduct = 0.0
    private var appliedPreviewProduct = 0.0
    private var meterCounter = 0
    private var readoutCounter = 0

    // Tap to focus
    private var regions: Array<MeteringRectangle>? = null

    // Current shot (touched only on the io thread)
    private var shot: Shot? = null

    private class Shot(
        val name: String,
        val expectRaw: Boolean,
        val lens: Lens,
        val exifOrientation: Int,
        val saveDng: Boolean,
        val develop: Boolean,
        val compare: Boolean,
        val params: DevelopParams
    ) {
        var phoneJpeg: ByteArray? = null
        var developed = false
        var result: TotalCaptureResult? = null
        var rawImage: Image? = null
        var jpegUri: Uri? = null
        var jpegDone = false
        var rawDone = !expectRaw
        var finished = false
        var error: String? = null
    }

    // ---------------------------------------------------------------- open / close

    fun open(target: Lens, texture: SurfaceTexture) {
        camHandler.post { openInternal(target, texture) }
    }

    fun close() {
        camHandler.post { closeInternal() }
    }

    private fun openInternal(target: Lens, texture: SurfaceTexture) {
        closeInternal()
        val token = ++openToken
        lens = target
        texture.setDefaultBufferSize(target.previewSize.width, target.previewSize.height)
        previewSurface = Surface(texture)

        jpegReader = ImageReader.newInstance(target.jpegSize.width, target.jpegSize.height, ImageFormat.JPEG, 2).also {
            it.setOnImageAvailableListener({ r -> handleJpeg(r) }, ioHandler)
        }
        val rs = target.rawSize
        rawReader = if (rs != null) {
            ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 2).also {
                it.setOnImageAvailableListener({ r -> handleRaw(r) }, ioHandler)
            }
        } else null
        anaReader = ImageReader.newInstance(
            target.analysisSize.width, target.analysisSize.height, ImageFormat.YUV_420_888, 3
        ).also {
            it.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage()
                if (img != null) {
                    try {
                        analyzer?.analyze(img, target.sensorOrientation)
                    } catch (_: Exception) {
                    } finally {
                        img.close()
                    }
                }
            }, anaHandler)
        }

        try {
            mgr.openCamera(target.id, object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    if (token != openToken) {
                        cd.close(); return
                    }
                    device = cd
                    createSession(token, rawReader != null)
                }

                override fun onDisconnected(cd: CameraDevice) {
                    cd.close()
                    if (device == cd) device = null
                }

                override fun onError(cd: CameraDevice, error: Int) {
                    cd.close()
                    if (device == cd) device = null
                    if (token == openToken) listener.onOpenFailed(target, "camera error $error")
                }
            }, camHandler)
        } catch (e: SecurityException) {
            listener.onOpenFailed(target, "no camera permission")
        } catch (e: Exception) {
            listener.onOpenFailed(target, e.message ?: e.toString())
        }
    }

    private fun createSession(token: Int, withRaw: Boolean) {
        val cd = device ?: return
        val l = lens ?: return
        val surfaces = mutableListOf(previewSurface!!, jpegReader!!.surface, anaReader!!.surface)
        if (withRaw) rawReader?.let { surfaces.add(it.surface) }
        try {
            @Suppress("DEPRECATION")
            cd.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (token != openToken) {
                        s.close(); return
                    }
                    session = s
                    rawInSession = withRaw
                    startPreview()
                    listener.onOpened(l, withRaw)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (token != openToken) return
                    if (withRaw) createSession(token, false)
                    else listener.onOpenFailed(l, "could not configure camera streams")
                }
            }, camHandler)
        } catch (e: Exception) {
            if (withRaw) createSession(token, false) else listener.onOpenFailed(l, e.message ?: e.toString())
        }
    }

    private fun closeInternal() {
        openToken++
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Exception) {
        }
        device = null
        val j = jpegReader; val r = rawReader; val a = anaReader
        jpegReader = null; rawReader = null; anaReader = null
        // Let any in-flight save finish before the readers are closed
        ioHandler.post {
            shot?.let { finishShot(it, it.jpegUri, "Capture interrupted") }
            j?.close(); r?.close()
        }
        anaHandler.post { a?.close() }
        previewSurface?.release()
        previewSurface = null
        regions = null
    }

    // ---------------------------------------------------------------- preview

    fun refresh() {
        camHandler.post { startPreview() }
    }

    /** Call when switching from auto to a manual exposure value, so metering starts from the current scene. */
    fun resetMeter() {
        camHandler.post { meterProduct = lastIso * (lastExp / 1e9) }
    }

    private fun previewBuilder(): CaptureRequest.Builder? {
        val cd = device ?: return null
        val l = lens ?: return null
        val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(previewSurface ?: return null)
        b.addTarget(anaReader?.surface ?: return null)
        applyControls(b, l, false)
        return b
    }

    private fun startPreview() {
        val s = session ?: return
        try {
            val b = previewBuilder() ?: return
            s.setRepeatingRequest(b.build(), previewCallback, camHandler)
        } catch (_: Exception) {
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            val st = settings
            val l = lens ?: return
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val auto = !isManualExposure(st)
            if (auto && iso != null && exp != null) {
                lastIso = iso; lastExp = exp
            }
            if (++readoutCounter % 6 == 0) {
                val shown = if (auto) Pair(iso ?: 0, exp ?: 0L) else resolveManual(st, l)
                listener.onReadout(shown.first, shown.second, result.get(CaptureResult.LENS_FOCUS_DISTANCE))
            }
        }
    }

    private fun isManualExposure(st: Settings) = st.pro && (st.iso != null || st.exposureNs != null)

    /** Works out the ISO and shutter to use. If only one is manual, the other follows the metering. */
    private fun resolveManual(st: Settings, l: Lens): Pair<Int, Long> {
        if (meterProduct <= 0.0) meterProduct = lastIso * (lastExp / 1e9)
        var iso = st.iso
        var exp = st.exposureNs
        if (iso != null && exp == null) exp = (meterProduct / iso * 1e9).toLong()
        else if (exp != null && iso == null) iso = (meterProduct / (exp / 1e9)).roundToInt()
        val i = (iso ?: lastIso).coerceIn(l.isoRange.lower, l.isoRange.upper)
        val e = (exp ?: lastExp).coerceIn(l.exposureRange.lower, l.exposureRange.upper)
        return Pair(i, e)
    }

    private fun applyControls(b: CaptureRequest.Builder, l: Lens, capture: Boolean) {
        val st = settings
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        // Zoom
        val z = st.zoomRatio.coerceIn(1f, max(1f, l.maxZoom))
        if (l.hasZoomRatio) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
        } else {
            val a = l.activeArray
            val w = (a.width() / z).toInt()
            val h = (a.height() / z).toInt()
            val left = a.left + (a.width() - w) / 2
            val top = a.top + (a.height() - h) / 2
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + w, top + h))
        }

        // Focus
        val fd = if (st.pro) st.focusDiopters else null
        val reg = regions
        if (fd != null && l.minFocusDiopters > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd.coerceIn(0f, l.minFocusDiopters))
        } else if (reg != null && l.maxAfRegions > 0) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, reg)
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        // Exposure
        if (isManualExposure(st)) {
            val (iso, exp) = resolveManual(st, l)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            if (capture) {
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, 33_333_333L))
            } else {
                // Long shutter speeds would freeze the viewfinder, so preview with a
                // shorter shutter and a matching ISO boost instead.
                val pExp = min(exp, 66_666_666L)
                val pIso = (iso * (exp.toDouble() / pExp)).roundToInt().coerceIn(l.isoRange.lower, l.isoRange.upper)
                appliedPreviewProduct = pIso * (pExp / 1e9)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, pIso)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, pExp)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(pExp, 33_333_333L))
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val idx = if (l.evStep > 0f) {
                (st.ev / l.evStep).roundToInt().coerceIn(l.evRange.lower, l.evRange.upper)
            } else 0
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx)
            if (reg != null && l.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, reg)
        }

        // White balance
        val awb = if (st.pro && l.awbModes.contains(st.wbMode)) st.wbMode else CaptureRequest.CONTROL_AWB_MODE_AUTO
        b.set(CaptureRequest.CONTROL_AWB_MODE, awb)

        // Processing: gentle by default
        b.set(
            CaptureRequest.NOISE_REDUCTION_MODE,
            if (capture) CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY else CaptureRequest.NOISE_REDUCTION_MODE_FAST
        )
        val edge = when (st.sharpen) {
            0 -> CaptureRequest.EDGE_MODE_OFF
            2 -> if (capture) CaptureRequest.EDGE_MODE_HIGH_QUALITY else CaptureRequest.EDGE_MODE_FAST
            else -> CaptureRequest.EDGE_MODE_FAST
        }
        b.set(CaptureRequest.EDGE_MODE, edge)

        if (l.hasOis) {
            b.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        if (capture) b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
    }

    /** Semi-auto metering: called with the average brightness of each analysed preview frame. */
    fun meter(meanLuma: Float) {
        camHandler.post {
            val st = settings
            if (!isManualExposure(st) || (st.iso != null && st.exposureNs != null)) return@post
            if (lens == null || appliedPreviewProduct <= 0.0) return@post
            if (++meterCounter % 3 != 0) return@post
            val target = (115f * 2f.pow(st.ev / 2.2f)).coerceIn(20f, 235f)
            val ratio = (target / max(meanLuma, 2f)).toDouble().pow(2.2).coerceIn(0.25, 4.0)
            val desired = appliedPreviewProduct * ratio
            val before = meterProduct
            meterProduct += (desired - meterProduct) * 0.5
            if (before <= 0.0 || abs(meterProduct - before) / before > 0.03) startPreview()
        }
    }

    // ---------------------------------------------------------------- focus

    /** Tap to focus. x and y are 0..1 across the viewfinder as the user sees it (portrait). */
    fun focusAt(nx: Float, ny: Float) {
        camHandler.post {
            val l = lens ?: return@post
            val s = session ?: return@post
            val bx: Float
            val by: Float
            when (l.sensorOrientation) {
                90 -> { bx = ny; by = 1f - nx }
                270 -> { bx = 1f - ny; by = nx }
                180 -> { bx = 1f - nx; by = 1f - ny }
                else -> { bx = nx; by = ny }
            }
            val z = settings.zoomRatio.coerceIn(1f, max(1f, l.maxZoom))
            val a = l.activeArray
            val cx = a.left + a.width() * (0.5f + (bx - 0.5f) / z)
            val cy = a.top + a.height() * (0.5f + (by - 0.5f) / z)
            val half = min(a.width(), a.height()) * 0.06f / z
            val r = Rect((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            if (!r.intersect(a)) return@post
            regions = arrayOf(MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            try {
                val cancel = previewBuilder() ?: return@post
                cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(cancel.build(), null, camHandler)
                startPreview()
                val start = previewBuilder() ?: return@post
                start.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                s.capture(start.build(), null, camHandler)
            } catch (_: Exception) {
            }
        }
    }

    /** Back to continuous autofocus and whole-frame metering. */
    fun resetFocus() {
        camHandler.post {
            val s = session ?: return@post
            regions = null
            try {
                val cancel = previewBuilder() ?: return@post
                cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(cancel.build(), null, camHandler)
            } catch (_: Exception) {
            }
            startPreview()
        }
    }

    // ---------------------------------------------------------------- capture

    fun capture() {
        camHandler.post {
            if (busy) return@post
            val cd = device ?: return@post
            val s = session ?: return@post
            val l = lens ?: return@post
            val st = settings
            val rr = rawReader
            val haveRaw = rawInSession && rr != null
            val develop = st.develop && haveRaw
            val wantRaw = haveRaw && (st.raw || develop)
            busy = true
            listener.onShutterBusy(true)

            val jpegOri = (l.sensorOrientation + deviceRotation) % 360
            val name = "HAL_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.UK).format(Date())
            val params = DevelopParams(st.look, st.contrast, st.saturation, st.sharpness, st.dro, st.nr)
            val sh = Shot(name, wantRaw, l, exifFor(jpegOri), st.raw && wantRaw, develop, st.compare, params)
            ioHandler.post { shot = sh }

            try {
                val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(jpegReader!!.surface)
                if (wantRaw) b.addTarget(rr!!.surface)
                applyControls(b, l, true)
                b.set(CaptureRequest.JPEG_ORIENTATION, jpegOri)
                if (develop) {
                    b.set(
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON
                    )
                }
                s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        ioHandler.post {
                            sh.result = result
                            writeRawIfReady(sh)
                            maybeFinish(sh)
                        }
                    }

                    override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                        ioHandler.post { finishShot(sh, null, "Capture failed") }
                    }
                }, camHandler)

                val expMs = if (isManualExposure(st)) resolveManual(st, l).second / 1_000_000L else 0L
                ioHandler.postDelayed({
                    if (!sh.finished) finishShot(sh, sh.jpegUri, "Capture timed out")
                }, expMs + 30_000L)
            } catch (e: Exception) {
                ioHandler.post { finishShot(sh, null, "Capture error: ${e.message}") }
            }
        }
    }

    private fun exifFor(deg: Int) = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun handleJpeg(r: ImageReader) {
        val img = try {
            r.acquireNextImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val sh = shot ?: return
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            if (sh.develop && !sh.compare) {
                // Kept as a fallback in case our own development fails
                sh.phoneJpeg = bytes
            } else {
                val suffix = if (sh.develop) "_phone" else ""
                try {
                    val uri = Saver.save(ctx, sh.name + suffix + ".jpg", "image/jpeg") { it.write(bytes) }
                    if (!sh.develop || sh.jpegUri == null) sh.jpegUri = uri
                } catch (e: Exception) {
                    sh.error = "JPEG not saved: ${e.message}"
                }
            }
            sh.jpegDone = true
            maybeFinish(sh)
        } finally {
            img.close()
        }
    }

    private fun handleRaw(r: ImageReader) {
        val img = try {
            r.acquireNextImage()
        } catch (_: Exception) {
            null
        } ?: return
        val sh = shot
        if (sh == null || !sh.expectRaw || sh.rawImage != null) {
            img.close(); return
        }
        sh.rawImage = img
        writeRawIfReady(sh)
        maybeFinish(sh)
    }

    private fun writeRawIfReady(sh: Shot) {
        val img = sh.rawImage ?: return
        val result = sh.result ?: return
        if (sh.rawDone) return
        try {
            if (sh.saveDng) saveDng(sh, img, result)
            if (sh.develop) {
                val raw = Developer.copyRaw(img)
                img.close()
                sh.rawImage = null
                developShot(sh, raw, result)
            }
        } catch (e: Exception) {
            if (sh.error == null) sh.error = "RAW error: ${e.message}"
        } finally {
            sh.rawImage?.close()
            sh.rawImage = null
            sh.rawDone = true
        }
    }

    private fun saveDng(sh: Shot, img: Image, result: TotalCaptureResult) {
        try {
            // Try Android's own DNG writer first (it adds lens shading and noise data).
            // Nubia's hidden lenses lack the calibration data it needs, so fall back to ours.
            var bytes: ByteArray? = null
            try {
                val dng = DngCreator(sh.lens.chars, result)
                dng.setOrientation(sh.exifOrientation)
                val buf = java.io.ByteArrayOutputStream(img.width * img.height * 2 + 65536)
                dng.writeImage(buf, img)
                dng.close()
                bytes = buf.toByteArray()
            } catch (_: Exception) {
            }
            val ready = bytes
            Saver.save(ctx, sh.name + ".dng", "image/x-adobe-dng") { out ->
                if (ready != null) out.write(ready)
                else DngWriter.write(out, img, sh.lens.chars, result, sh.exifOrientation, "${sh.lens.equivMm}mm")
            }
        } catch (e: Exception) {
            sh.error = "RAW not saved: ${e.message}"
        }
    }

    private fun developShot(sh: Shot, raw: Developer.Raw, result: TotalCaptureResult) {
        listener.onDeveloping(true)
        try {
            val bmp = Developer.develop(raw, sh.lens.chars, result, sh.params)
            try {
                val uri = Saver.save(ctx, sh.name + ".jpg", "image/jpeg", { u -> writeExif(u, sh, result) }) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, it)
                }
                sh.jpegUri = uri
                sh.developed = true
            } finally {
                bmp.recycle()
            }
        } catch (e: Throwable) {
            sh.error = "Develop failed (${e.javaClass.simpleName}: ${e.message}), saved phone JPEG"
        } finally {
            listener.onDeveloping(false)
        }
    }

    private fun writeExif(uri: Uri, sh: Shot, result: TotalCaptureResult) {
        try {
            ctx.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val ex = ExifInterface(pfd.fileDescriptor)
                ex.setAttribute(ExifInterface.TAG_ORIENTATION, sh.exifOrientation.toString())
                ex.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                ex.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                ex.setAttribute(ExifInterface.TAG_SOFTWARE, "Halation")
                ex.setAttribute(
                    ExifInterface.TAG_DATETIME_ORIGINAL,
                    SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.UK).format(Date())
                )
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let {
                    ex.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString())
                }
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let {
                    ex.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", it / 1e9))
                }
                result.get(CaptureResult.LENS_APERTURE)?.let {
                    ex.setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", it))
                }
                result.get(CaptureResult.LENS_FOCAL_LENGTH)?.let {
                    ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 100).roundToInt()}/100")
                }
                ex.saveAttributes()
            }
        } catch (_: Exception) {
        }
    }

    private fun maybeFinish(sh: Shot) {
        if (sh.finished || !sh.jpegDone || !sh.rawDone || sh.result == null) return
        val phone = sh.phoneJpeg
        if (sh.develop && !sh.developed && phone != null) {
            try {
                sh.jpegUri = Saver.save(ctx, sh.name + ".jpg", "image/jpeg") { it.write(phone) }
            } catch (e: Exception) {
                sh.error = "JPEG not saved: ${e.message}"
            }
        }
        sh.phoneJpeg = null
        val msg = sh.error ?: when {
            sh.developed && sh.saveDng -> "Developed + RAW"
            sh.developed -> "Developed"
            sh.saveDng -> "Saved JPEG + RAW"
            else -> "Saved"
        }
        finishShot(sh, sh.jpegUri, msg)
    }

    private fun finishShot(sh: Shot, uri: Uri?, message: String) {
        if (sh.finished) return
        sh.finished = true
        sh.rawImage?.close()
        sh.rawImage = null
        if (shot === sh) shot = null
        busy = false
        listener.onShutterBusy(false)
        listener.onSaved(uri, message)
    }
}
