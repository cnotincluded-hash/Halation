package com.cni.halation

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : Activity(), CameraEngine.Listener, SensorEventListener {

    companion object {
        private const val ACCENT = 0xFFFF6A3D.toInt()
        private const val BG = 0xFF0E0C0B.toInt()
        private const val REQ_CAMERA = 1

        private val ISO_STOPS = intArrayOf(
            50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250,
            1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800
        )
        // Shutter speeds in seconds
        private val SHUTTER_STOPS = doubleArrayOf(
            1 / 16000.0, 1 / 8000.0, 1 / 4000.0, 1 / 2000.0, 1 / 1000.0, 1 / 500.0, 1 / 250.0,
            1 / 125.0, 1 / 60.0, 1 / 30.0, 1 / 15.0, 1 / 8.0, 1 / 4.0, 1 / 3.0, 1 / 2.0,
            1.0, 2.0, 4.0, 8.0, 15.0, 30.0, 60.0
        )
        private val WB_MODES = listOf(
            "Auto" to CaptureRequest.CONTROL_AWB_MODE_AUTO,
            "Daylight" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
            "Cloudy" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            "Shade" to CaptureRequest.CONTROL_AWB_MODE_SHADE,
            "Twilight" to CaptureRequest.CONTROL_AWB_MODE_TWILIGHT,
            "Tungsten" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            "Fluoro" to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            "Warm fluoro" to CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT
        )
        private val SHARPEN_NAMES = arrayOf("Off", "Natural", "Strong")
    }

    private enum class Param { ISO, SHUTTER, FOCUS, WB, EV, CONTRAST, SATURATION, SHARPNESS }

    private lateinit var engine: CameraEngine
    private lateinit var analyzer: Analyzer
    private lateinit var texture: TextureView
    private lateinit var overlay: OverlayView
    private lateinit var flash: View
    private lateinit var readout: TextView
    private lateinit var paramRow: LinearLayout
    private lateinit var adjustRow: LinearLayout
    private lateinit var adjustSeek: SeekBar
    private lateinit var adjustValue: TextView
    private lateinit var adjustAuto: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var shutter: View
    private lateinit var gallery: ImageView
    private lateinit var modeAuto: TextView
    private lateinit var modePro: TextView
    private lateinit var message: TextView

    private val prefs by lazy { getSharedPreferences("halation", Context.MODE_PRIVATE) }
    private var lenses: List<Lens> = emptyList()
    private var lensIndex = 0
    private var mainIndex = 0
    private var globalZoom = 1f
    private var switching = false
    private var resumed = false
    private var lastUri: Uri? = null
    private var selected: Param? = null
    private var liveIso = 0
    private var liveExp = 0L
    private var liveFocus: Float? = null
    private var roll = 0f

    private lateinit var orientationListener: OrientationEventListener
    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }

    // Toggles in the top bar
    private var grid = true
    private var level = true
    private var peaking = false
    private var zebras = false
    private var histo = true

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    // ================================================================ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        grid = prefs.getBoolean("grid", true)
        level = prefs.getBoolean("level", true)
        peaking = prefs.getBoolean("peaking", false)
        zebras = prefs.getBoolean("zebras", false)
        histo = prefs.getBoolean("histo", true)

        engine = CameraEngine(applicationContext, this)
        engine.settings = Settings(
            pro = prefs.getBoolean("pro", false),
            raw = prefs.getBoolean("raw", true),
            sharpen = prefs.getInt("sharpen", 1),
            develop = prefs.getBoolean("develop", true),
            look = prefs.getInt("look", 0).coerceIn(0, Looks.ALL.size - 1),
            contrast = prefs.getInt("contrast", 0),
            saturation = prefs.getInt("saturation", 0),
            sharpness = prefs.getInt("sharpness", 0),
            dro = prefs.getInt("dro", 1),
            nr = prefs.getInt("nr", 1),
            compare = prefs.getBoolean("compare", false)
        )
        analyzer = Analyzer { a ->
            engine.meter(a.meanLuma)
            runOnUiThread {
                overlay.histogram = a.histogram
                overlay.overlay = a.overlay
                overlay.invalidate()
            }
        }
        analyzer.peaking = peaking
        analyzer.zebras = zebras
        engine.analyzer = analyzer

        val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        lenses = try {
            LensFinder.find(mgr)
        } catch (e: Exception) {
            emptyList()
        }
        mainIndex = lenses.indexOfFirst { it.official }.let { if (it < 0) 0 else it }
        lensIndex = mainIndex

        buildUi()

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                engine.deviceRotation = ((o + 45) / 90 * 90) % 360
            }
        }

        if (lenses.isEmpty()) {
            showMessage("No usable rear camera found")
        } else if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientationListener.enable()
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        tryOpen()
    }

    override fun onPause() {
        resumed = false
        orientationListener.disable()
        sensorManager.unregisterListener(this)
        engine.close()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) tryOpen()
            else showMessage("Halation needs camera permission")
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) takePhoto()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun tryOpen() {
        if (!resumed || lenses.isEmpty()) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val st = texture.surfaceTexture ?: return
        if (!texture.isAvailable) return
        switching = true
        engine.open(lenses[lensIndex], st)
    }

    // ================================================================ UI

    private fun chipBg(on: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(16).toFloat()
        if (on) {
            setColor(0x33FF6A3D)
            setStroke(dp(1), ACCENT)
        } else {
            setColor(0x22FFFFFF)
        }
    }

    private fun chip(text: String, on: Boolean = false, onClick: (TextView) -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(if (on) ACCENT else 0xDDFFFFFF.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = chipBg(on)
            gravity = Gravity.CENTER
            setOnClickListener { onClick(this) }
        }

    private fun setChip(t: TextView, on: Boolean) {
        t.setTextColor(if (on) ACCENT else 0xDDFFFFFF.toInt())
        t.background = chipBg(on)
    }

    private fun lp(w: Int, h: Int, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        LinearLayout.LayoutParams(w, h).apply { setMargins(l, t, r, b) }

    private fun buildUi() {
        val screenW = resources.displayMetrics.widthPixels
        val topBarH = dp(52)
        val previewH = screenW * 4 / 3

        val root = FrameLayout(this).apply { setBackgroundColor(BG) }

        // Viewfinder
        val previewFrame = FrameLayout(this)
        texture = TextureView(this)
        overlay = OverlayView(this).apply {
            showGrid = grid; showLevel = level; showHistogram = histo
        }
        flash = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
        message = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(0xAA000000.toInt()) }
            alpha = 0f
        }
        previewFrame.addView(texture, FrameLayout.LayoutParams(screenW, previewH))
        previewFrame.addView(overlay, FrameLayout.LayoutParams(screenW, previewH))
        previewFrame.addView(flash, FrameLayout.LayoutParams(screenW, previewH))
        previewFrame.addView(message, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP
        ).apply { topMargin = dp(16) })
        root.addView(previewFrame, FrameLayout.LayoutParams(screenW, previewH).apply { topMargin = topBarH })

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = tryOpen()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        setupGestures()

        // Top bar toggles
        val topScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
        }
        fun addToggle(label: String, initial: Boolean, apply: (Boolean) -> Unit) {
            var state = initial
            val c = chip(label, state) { v ->
                state = !state
                setChip(v, state)
                apply(state)
            }
            top.addView(c, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, r = dp(8)))
        }
        fun addCycle(label: (Int) -> String, initial: Int, count: Int, apply: (Int) -> Unit) {
            var state = initial
            val c = chip(label(state)) { v ->
                state = (state + 1) % count
                v.text = label(state)
                apply(state)
            }
            top.addView(c, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, r = dp(8)))
        }
        addCycle({ if (it == 1) "Develop: Halation" else "Develop: Phone" }, if (engine.settings.develop) 1 else 0, 2) {
            val on = it == 1
            engine.settings = engine.settings.copy(develop = on)
            prefs.edit().putBoolean("develop", on).apply()
            if (!on && selected in listOf(Param.CONTRAST, Param.SATURATION, Param.SHARPNESS)) selected = null
            updateModeUi()
        }
        addCycle({ "Look: " + Looks.ALL[it].name }, engine.settings.look, Looks.ALL.size) {
            engine.settings = engine.settings.copy(look = it); prefs.edit().putInt("look", it).apply()
        }
        addCycle({ "DRO: " + Looks.DRO_NAMES[it] }, engine.settings.dro, Looks.DRO_NAMES.size) {
            engine.settings = engine.settings.copy(dro = it); prefs.edit().putInt("dro", it).apply()
        }
        addCycle({ "NR: " + Looks.NR_NAMES[it] }, engine.settings.nr, Looks.NR_NAMES.size) {
            engine.settings = engine.settings.copy(nr = it); prefs.edit().putInt("nr", it).apply()
        }
        addToggle("Compare", engine.settings.compare) {
            engine.settings = engine.settings.copy(compare = it); prefs.edit().putBoolean("compare", it).apply()
            if (it) showMessage("Also saves the phone's JPEG (_phone)")
        }
        addToggle("RAW", engine.settings.raw) {
            engine.settings = engine.settings.copy(raw = it); prefs.edit().putBoolean("raw", it).apply()
        }
        addToggle("Grid", grid) {
            grid = it; overlay.showGrid = it; overlay.invalidate(); prefs.edit().putBoolean("grid", it).apply()
        }
        addToggle("Level", level) {
            level = it; overlay.showLevel = it; overlay.invalidate(); prefs.edit().putBoolean("level", it).apply()
        }
        addToggle("Histogram", histo) {
            histo = it; overlay.showHistogram = it; overlay.invalidate(); prefs.edit().putBoolean("histo", it).apply()
        }
        addToggle("Peaking", peaking) {
            peaking = it; analyzer.peaking = it; clearOverlayIfIdle(); prefs.edit().putBoolean("peaking", it).apply()
        }
        addToggle("Zebras", zebras) {
            zebras = it; analyzer.zebras = it; clearOverlayIfIdle(); prefs.edit().putBoolean("zebras", it).apply()
        }
        val sharpenChip = chip("Phone sharpen: " + SHARPEN_NAMES[engine.settings.sharpen]) { v ->
            val next = (engine.settings.sharpen + 1) % 3
            engine.settings = engine.settings.copy(sharpen = next)
            v.text = "Phone sharpen: " + SHARPEN_NAMES[next]
            prefs.edit().putInt("sharpen", next).apply()
            engine.refresh()
        }
        top.addView(sharpenChip)
        topScroll.addView(top)
        root.addView(topScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, topBarH))

        // Bottom panel
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(20))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(BG, BG, 0x000E0C0B)
            )
        }

        readout = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt()); textSize = 12f
            typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER
        }
        bottom.addView(readout, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, b = dp(6)))

        // Adjust row (slider for the selected setting)
        adjustRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            visibility = View.GONE
        }
        adjustValue = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; typeface = Typeface.MONOSPACE
            minWidth = dp(72)
        }
        adjustSeek = SeekBar(this)
        adjustAuto = chip("AUTO") { resetSelectedToAuto() }
        adjustRow.addView(adjustValue)
        adjustRow.addView(adjustSeek, LinearLayout.LayoutParams(0, dp(40), 1f))
        adjustRow.addView(adjustAuto)
        adjustSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) applySlider(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        bottom.addView(adjustRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, b = dp(6)))

        paramRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }
        val paramScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(paramRow, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL
            ))
        }
        bottom.addView(paramScroll, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, b = dp(10)))

        lensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        bottom.addView(lensRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, b = dp(14)))

        // Shutter row
        val shutterRow = FrameLayout(this)
        val modes = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        modeAuto = chip("AUTO") { setPro(false) }
        modePro = chip("PRO") { setPro(true) }
        modes.addView(modeAuto, lp(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT, b = dp(6)))
        modes.addView(modePro, lp(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
        shutterRow.addView(modes, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL
        ).apply { leftMargin = dp(28) })

        shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFF4E8.toInt())
                setStroke(dp(5), 0x55FF6A3D)
            }
            setOnClickListener { takePhoto() }
        }
        shutterRow.addView(shutter, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))

        gallery = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0x33FFFFFF) }
            clipToOutline = true
            setOnClickListener { openGallery() }
        }
        shutterRow.addView(gallery, FrameLayout.LayoutParams(
            dp(52), dp(52), Gravity.END or Gravity.CENTER_VERTICAL
        ).apply { rightMargin = dp(28) })
        bottom.addView(shutterRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(84)))

        root.addView(bottom, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ))

        setContentView(root)
        buildLensRow()
        updateModeUi()
    }

    private fun clearOverlayIfIdle() {
        if (!peaking && !zebras) {
            overlay.overlay = null; overlay.invalidate()
        }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.animate().cancel()
        message.alpha = 1f
        message.animate().alpha(0f).setStartDelay(1600).setDuration(400).start()
    }

    // ================================================================ lenses and zoom

    private fun factor(i: Int) = lenses[i].equivMm.toFloat() / lenses[mainIndex].equivMm
    private fun minZoom() = factor(0)
    private fun maxZoom(): Float {
        val last = lenses.size - 1
        return min(factor(last) * lenses[last].maxZoom, 15f)
    }

    private fun buildLensRow() {
        lensRow.removeAllViews()
        for (i in lenses.indices) {
            val c = chip(lenses[i].equivMm.toString()) { setGlobalZoom(factor(i)) }
            c.textSize = 13f
            lensRow.addView(c, lp(dp(56), dp(40), l = dp(6), r = dp(6)))
        }
        updateLensUi()
    }

    private fun updateLensUi() {
        for (i in 0 until lensRow.childCount) {
            val c = lensRow.getChildAt(i) as TextView
            val on = i == lensIndex
            setChip(c, on)
            val mm = (lenses[i].equivMm * (if (on) globalZoom / factor(i) else 1f)).roundToInt()
            c.text = if (on && abs(globalZoom / factor(i) - 1f) > 0.04f) "${mm}" else lenses[i].equivMm.toString()
        }
        updateReadout()
    }

    private fun setGlobalZoom(z: Float) {
        if (lenses.isEmpty()) return
        globalZoom = z.coerceIn(minZoom(), maxZoom())
        var idx = 0
        for (i in lenses.indices) if (factor(i) <= globalZoom + 0.001f) idx = i
        val ratio = globalZoom / factor(idx)
        engine.settings = engine.settings.copy(zoomRatio = ratio)
        if (idx != lensIndex) {
            lensIndex = idx
            if (!switching) tryOpen()
        } else {
            engine.refresh()
        }
        updateLensUi()
    }

    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                setGlobalZoom(globalZoom * d.scaleFactor)
                return true
            }
        })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                overlay.showFocus(e.x, e.y)
                engine.focusAt(e.x / overlay.width, e.y / overlay.height)
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                engine.resetFocus()
                showMessage("Autofocus reset")
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                setGlobalZoom(if (abs(globalZoom - 1f) < 0.05f) 2f else 1f)
                return true
            }
        })
        overlay.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            if (!scale.isInProgress) gestures.onTouchEvent(e)
            true
        }
    }

    // ================================================================ modes and manual controls

    private fun setPro(pro: Boolean) {
        engine.settings = engine.settings.copy(pro = pro)
        prefs.edit().putBoolean("pro", pro).apply()
        selected = null
        if (pro) engine.resetMeter()
        engine.refresh()
        updateModeUi()
    }

    private fun updateModeUi() {
        val pro = engine.settings.pro
        setChip(modeAuto, !pro)
        setChip(modePro, pro)
        paramRow.removeAllViews()
        val params = mutableListOf<Param>()
        if (pro) params.addAll(listOf(Param.ISO, Param.SHUTTER, Param.FOCUS, Param.WB))
        params.add(Param.EV)
        if (engine.settings.develop) params.addAll(listOf(Param.CONTRAST, Param.SATURATION, Param.SHARPNESS))
        for (p in params) {
            val c = chip(paramLabel(p), p == selected) { selectParam(p) }
            c.tag = p
            paramRow.addView(c, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, l = dp(4), r = dp(4)))
        }
        adjustRow.visibility = if (selected != null) View.VISIBLE else View.GONE
        updateAdjustUi()
        updateReadout()
    }

    private fun refreshParamChips() {
        for (i in 0 until paramRow.childCount) {
            val c = paramRow.getChildAt(i) as TextView
            val p = c.tag as Param
            c.text = paramLabel(p)
            setChip(c, p == selected)
        }
    }

    private fun paramLabel(p: Param): String {
        val s = engine.settings
        return when (p) {
            Param.ISO -> "ISO " + (s.iso?.toString() ?: "A")
            Param.SHUTTER -> "S " + (s.exposureNs?.let { shutterText(it) } ?: "A")
            Param.FOCUS -> "F " + (s.focusDiopters?.let { focusText(it) } ?: "AF")
            Param.WB -> "WB " + (WB_MODES.firstOrNull { it.second == s.wbMode }?.first ?: "Auto")
            Param.EV -> "EV " + evText(s.ev)
            Param.CONTRAST -> "Contrast " + signed(s.contrast)
            Param.SATURATION -> "Saturation " + signed(s.saturation)
            Param.SHARPNESS -> "Sharpness " + signed(s.sharpness)
        }
    }

    private fun signed(v: Int): String = if (v > 0) "+$v" else if (v < 0) "\u2212" + (-v) else "0"

    private fun selectParam(p: Param) {
        selected = if (selected == p) null else p
        adjustRow.visibility = if (selected != null) View.VISIBLE else View.GONE
        refreshParamChips()
        updateAdjustUi()
    }

    private fun currentLens(): Lens? = lenses.getOrNull(lensIndex)

    private fun isoList(): List<Int> {
        val l = currentLens() ?: return ISO_STOPS.toList()
        return ISO_STOPS.filter { it >= l.isoRange.lower && it <= l.isoRange.upper }
    }

    private fun shutterList(): List<Long> {
        val l = currentLens() ?: return SHUTTER_STOPS.map { (it * 1e9).toLong() }
        return SHUTTER_STOPS.map { (it * 1e9).toLong() }
            .filter { it >= l.exposureRange.lower && it <= l.exposureRange.upper }
    }

    private fun wbList(): List<Pair<String, Int>> {
        val l = currentLens() ?: return WB_MODES
        return WB_MODES.filter { l.awbModes.contains(it.second) }
    }

    private fun nearestIndex(values: List<Double>, target: Double): Int {
        var best = 0
        for (i in values.indices) if (abs(values[i] - target) < abs(values[best] - target)) best = i
        return best
    }

    private fun updateAdjustUi() {
        val p = selected ?: return
        val s = engine.settings
        adjustAuto.text = if (p == Param.EV || p.ordinal >= Param.CONTRAST.ordinal) "0" else "AUTO"
        when (p) {
            Param.ISO -> {
                val list = isoList()
                adjustSeek.max = list.size - 1
                val cur = s.iso ?: liveIso
                adjustSeek.progress = nearestIndex(list.map { Math.log(it.toDouble()) }, Math.log(cur.coerceAtLeast(1).toDouble()))
                adjustValue.text = if (s.iso == null) "ISO A" else "ISO ${s.iso}"
            }
            Param.SHUTTER -> {
                val list = shutterList()
                adjustSeek.max = list.size - 1
                val cur = s.exposureNs ?: liveExp
                adjustSeek.progress = nearestIndex(list.map { Math.log(it.toDouble()) }, Math.log(cur.coerceAtLeast(1L).toDouble()))
                adjustValue.text = if (s.exposureNs == null) "S A" else shutterText(s.exposureNs)
            }
            Param.FOCUS -> {
                val l = currentLens()
                val maxD = l?.minFocusDiopters ?: 0f
                adjustSeek.max = 100
                val cur = s.focusDiopters ?: liveFocus ?: 0f
                adjustSeek.progress = if (maxD > 0f) (sqrt((cur / maxD).coerceIn(0f, 1f)) * 100).roundToInt() else 0
                adjustValue.text = if (s.focusDiopters == null) "AF" else focusText(s.focusDiopters)
            }
            Param.WB -> {
                val list = wbList()
                adjustSeek.max = list.size - 1
                adjustSeek.progress = list.indexOfFirst { it.second == s.wbMode }.coerceAtLeast(0)
                adjustValue.text = list.firstOrNull { it.second == s.wbMode }?.first ?: "Auto"
            }
            Param.EV -> {
                adjustSeek.max = 18
                adjustSeek.progress = (s.ev * 3f).roundToInt() + 9
                adjustValue.text = "EV " + evText(s.ev)
            }
            Param.CONTRAST, Param.SATURATION, Param.SHARPNESS -> {
                val v = when (p) {
                    Param.CONTRAST -> s.contrast
                    Param.SATURATION -> s.saturation
                    else -> s.sharpness
                }
                adjustSeek.max = 6
                adjustSeek.progress = v + 3
                adjustValue.text = signed(v)
            }
        }
    }

    private fun applySlider(progress: Int) {
        val p = selected ?: return
        val s = engine.settings
        val wasAutoExposure = s.iso == null && s.exposureNs == null
        engine.settings = when (p) {
            Param.ISO -> s.copy(iso = isoList().getOrNull(progress) ?: s.iso)
            Param.SHUTTER -> s.copy(exposureNs = shutterList().getOrNull(progress) ?: s.exposureNs)
            Param.FOCUS -> {
                val maxD = currentLens()?.minFocusDiopters ?: 0f
                val f = progress / 100f
                s.copy(focusDiopters = maxD * f * f)
            }
            Param.WB -> s.copy(wbMode = wbList().getOrNull(progress)?.second ?: s.wbMode)
            Param.EV -> s.copy(ev = (progress - 9) / 3f)
            Param.CONTRAST -> s.copy(contrast = progress - 3)
            Param.SATURATION -> s.copy(saturation = progress - 3)
            Param.SHARPNESS -> s.copy(sharpness = progress - 3)
        }
        saveLookAdjustments()
        if (wasAutoExposure && (p == Param.ISO || p == Param.SHUTTER)) engine.resetMeter()
        engine.refresh()
        refreshParamChips()
        updateAdjustUi()
        updateReadout()
    }

    private fun resetSelectedToAuto() {
        val p = selected ?: return
        val s = engine.settings
        engine.settings = when (p) {
            Param.ISO -> s.copy(iso = null)
            Param.SHUTTER -> s.copy(exposureNs = null)
            Param.FOCUS -> s.copy(focusDiopters = null)
            Param.WB -> s.copy(wbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO)
            Param.EV -> s.copy(ev = 0f)
            Param.CONTRAST -> s.copy(contrast = 0)
            Param.SATURATION -> s.copy(saturation = 0)
            Param.SHARPNESS -> s.copy(sharpness = 0)
        }
        saveLookAdjustments()
        engine.refresh()
        refreshParamChips()
        updateAdjustUi()
        updateReadout()
    }

    private fun saveLookAdjustments() {
        val s = engine.settings
        prefs.edit()
            .putInt("contrast", s.contrast)
            .putInt("saturation", s.saturation)
            .putInt("sharpness", s.sharpness)
            .apply()
    }

    // ================================================================ text helpers

    private fun shutterText(ns: Long): String {
        val s = ns / 1e9
        return if (s >= 0.95) {
            if (s >= 10) String.format(Locale.UK, "%.0fs", s) else String.format(Locale.UK, "%.1fs", s)
        } else "1/" + (1.0 / s).roundToInt()
    }

    private fun focusText(d: Float): String {
        if (d <= 0.01f) return "∞"
        val m = 1f / d
        return if (m >= 10f) String.format(Locale.UK, "%.0fm", m)
        else if (m >= 1f) String.format(Locale.UK, "%.1fm", m)
        else String.format(Locale.UK, "%.0fcm", m * 100)
    }

    private fun evText(ev: Float): String {
        if (abs(ev) < 0.05f) return "0"
        val sign = if (ev > 0) "+" else "−"
        return sign + String.format(Locale.UK, "%.1f", abs(ev))
    }

    private fun updateReadout() {
        val l = currentLens() ?: return
        val mm = (l.equivMm * engine.settings.zoomRatio).roundToInt()
        val parts = mutableListOf("${mm}mm")
        if (liveIso > 0) parts.add("ISO $liveIso")
        if (liveExp > 0) parts.add(shutterText(liveExp))
        liveFocus?.let { parts.add(focusText(it)) }
        if (engine.settings.raw) parts.add("RAW")
        readout.text = parts.joinToString("   ")
    }

    // ================================================================ capture

    private fun takePhoto() {
        if (engine.busy) return
        flash.animate().cancel()
        flash.alpha = 0.7f
        flash.animate().alpha(0f).setDuration(220).start()
        engine.capture()
    }

    private fun openGallery() {
        val uri = lastUri
        val intent = if (uri != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/jpeg")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            showMessage("No gallery app found")
        }
    }

    // ================================================================ engine callbacks

    override fun onOpened(lens: Lens, rawActive: Boolean) {
        runOnUiThread {
            switching = false
            // If the user kept zooming past another lens while this one opened, switch again.
            if (lenses.getOrNull(lensIndex)?.id != lens.id) {
                tryOpen()
                return@runOnUiThread
            }
            if (engine.settings.raw && !rawActive) showMessage("RAW not available on this lens")
            if (selected != null) updateAdjustUi()
            updateLensUi()
        }
    }

    override fun onOpenFailed(lens: Lens, reason: String) {
        runOnUiThread {
            switching = false
            if (lensIndex != mainIndex) {
                showMessage("Couldn't open the ${lens.equivMm}mm lens")
                lensIndex = mainIndex
                globalZoom = 1f
                engine.settings = engine.settings.copy(zoomRatio = 1f)
                updateLensUi()
                tryOpen()
            } else {
                showMessage("Camera error: $reason")
            }
        }
    }

    override fun onReadout(iso: Int, exposureNs: Long, focusDiopters: Float?) {
        runOnUiThread {
            liveIso = iso
            liveExp = exposureNs
            liveFocus = focusDiopters
            updateReadout()
        }
    }

    override fun onDeveloping(active: Boolean) {
        runOnUiThread {
            if (active) {
                message.text = "Developing\u2026"
                message.animate().cancel()
                message.alpha = 1f
            }
        }
    }

    override fun onShutterBusy(busy: Boolean) {
        runOnUiThread { shutter.alpha = if (busy) 0.4f else 1f }
    }

    override fun onSaved(uri: Uri?, message: String) {
        runOnUiThread {
            showMessage(message)
            if (uri != null) {
                lastUri = uri
                Thread {
                    try {
                        val thumb = contentResolver.loadThumbnail(uri, Size(dp(52) * 2, dp(52) * 2), null)
                        runOnUiThread { gallery.setImageBitmap(thumb) }
                    } catch (_: Exception) {
                    }
                }.start()
            }
        }
    }

    // ================================================================ level sensor

    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]
        val ay = e.values[1]
        if (sqrt(ax * ax + ay * ay) < 3f) return // phone lying flat
        val r = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
        var diff = r - roll
        while (diff > 180f) diff -= 360f
        while (diff < -180f) diff += 360f
        roll += diff * 0.2f
        overlay.rollDeg = roll
        if (level) overlay.invalidate()
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
}
