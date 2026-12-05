package com.andrerinas.openheadunit.view

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** One sample of car data. A null field means the car did not answer for it. */
data class ObdReading(
    val rpm: Int?,
    val speedKmh: Int?,
    val coolantC: Int?,
    val batteryV: Float?
)

/** Where readings come from: the demo generator today, the ELM327 adapter later. */
interface ObdDataSource {
    val isDemo: Boolean
    fun start(onReading: (ObdReading) -> Unit)
    fun stop()
}

/**
 * Made-up but believable numbers, so the panel can be seen working without a car or adapter.
 * Every so often the engine temperature climbs past the alert line, to show the alert.
 */
class DemoObdDataSource : ObdDataSource {
    override val isDemo = true
    private val handler = Handler(Looper.getMainLooper())
    private var listener: ((ObdReading) -> Unit)? = null
    private var t = 0.0
    private val tick = object : Runnable {
        override fun run() {
            t += 0.25
            val speed = (55 + 35 * sin(t / 6.0) + 6 * sin(t * 1.3)).coerceIn(0.0, 140.0)
            val rpm = (900 + speed * 28 + 250 * sin(t * 2.1)).coerceIn(750.0, 6500.0)
            val coolant = 90 + 18 * sin(t / 15.0).pow(8)
            val battery = 13.9 + 0.2 * sin(t / 3.0)
            listener?.invoke(
                ObdReading(rpm.toInt(), speed.toInt(), coolant.toInt(), battery.toFloat())
            )
            handler.postDelayed(this, 250L)
        }
    }

    override fun start(onReading: (ObdReading) -> Unit) {
        listener = onReading
        handler.removeCallbacks(tick)
        tick.run()
    }

    override fun stop() {
        handler.removeCallbacks(tick)
        listener = null
    }
}

/**
 * The car panel drawn over the projection, like a mask over the media card of Android Auto.
 *
 * A bar of two square buttons sits near the clock: "OBD" opens the car panel, the webcam icon
 * opens the USB camera panel (a reversing camera or digital rear-view mirror on an OTG adapter).
 * A long press on either button enters edit mode: then the bar and the open panels can be
 * dragged, their corners resize them, and a tap on a button saves and leaves edit mode. Positions are kept as fractions of the screen, so
 * they survive rotation and resolution changes.
 *
 * Touches on the button and the open panel stay here and never reach Android Auto; everywhere
 * else Android Auto keeps working as before.
 */
class ObdOverlay(context: Context) {
    // Real adapter when one is paired, demo numbers otherwise. Picked again when the panel opens.
    private var source: ObdDataSource = DemoObdDataSource()
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val activity = context as? Activity
    private var container: FrameLayout? = null
    private var bar: LinearLayout? = null
    private var button: TextView? = null
    private var cameraButton: FrameLayout? = null
    private var panel: FrameLayout? = null
    private var editBar: TextView? = null
    private var resizeHandle: TextView? = null

    private var cameraPanel: FrameLayout? = null
    private var cameraView: TextureView? = null
    private var cameraStatus: TextView? = null
    private var cameraHandle: TextView? = null
    private var cameraSurface: Surface? = null
    private var cameraTexture: SurfaceTexture? = null
    private var camera: UsbCameraController? = null
    private var internalCamera: Any? = null // InternalCameraController, API 21+ only
    private var cameraChoice = prefs.getString(KEY_CAM_SOURCE, CAM_USB) ?: CAM_USB
    private val cameraChips = ArrayList<Pair<String, TextView>>()
    private var demoChip: TextView? = null
    private val tiles = ArrayList<Tile>()
    private var coolantTile: Tile? = null

    private var panelOpen = prefs.getBoolean(KEY_OPEN, false)
    // The camera always starts closed: opening it asks for USB access, which should be the driver's choice.
    private var cameraOpen = false
    private var editing = false
    private var visible = true
    private var alert = false
    private var density = 1f

    // Geometry as fractions of the container.
    private var buttonX = prefs.getFloat(KEY_BUTTON_X, 0.74f)
    private var buttonY = prefs.getFloat(KEY_BUTTON_Y, 0.885f)
    private var panelX = prefs.getFloat(KEY_PANEL_X, 0.625f)
    private var panelY = prefs.getFloat(KEY_PANEL_Y, 0.03f)
    private var panelW = prefs.getFloat(KEY_PANEL_W, 0.355f)
    private var panelH = prefs.getFloat(KEY_PANEL_H, 0.80f)
    // A floating window a little smaller than the screen, so Android Auto still shows around it.
    private var camX = prefs.getFloat(KEY_CAM_X, 0.08f)
    private var camY = prefs.getFloat(KEY_CAM_Y, 0.06f)
    private var camW = prefs.getFloat(KEY_CAM_W, 0.84f)
    private var camH = prefs.getFloat(KEY_CAM_H, 0.76f)

    private val layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
        if (r - l != oldR - oldL || b - t != oldB - oldT) applyGeometry()
    }

    val isAttached: Boolean get() = bar != null

    fun attachTo(target: FrameLayout) {
        if (bar != null) return
        container = target
        density = target.resources.displayMetrics.density
        val ctx = target.context

        val panelView = buildPanel(ctx)
        val camView = buildCameraPanel(ctx)
        val barView = buildBar(ctx)
        panel = panelView
        cameraPanel = camView
        bar = barView

        target.addView(panelView, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        target.addView(camView, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        target.addView(barView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, dp(BUTTON_DP), Gravity.TOP or Gravity.START
        ))
        target.addOnLayoutChangeListener(layoutListener)
        applyGeometry()
        refreshVisibility()

        startSource()
        AppLog.i("ObdOverlay: attached (demo=${source.isDemo})")
    }

    /** Below API 21 nothing elevates these views, so re-lift them after anything is added over them. */
    fun bringToFront() {
        panel?.bringToFront()
        cameraPanel?.bringToFront()
        bar?.bringToFront()
    }

    fun setVisible(show: Boolean) {
        visible = show
        refreshVisibility()
    }

    fun release() {
        source.stop()
        stopCamera()
        container?.removeOnLayoutChangeListener(layoutListener)
        container?.removeView(panel)
        container?.removeView(cameraPanel)
        container?.removeView(bar)
        panel = null
        cameraPanel = null
        bar = null
        button = null
        cameraButton = null
        container = null
    }

    // ---- Building the views ----

    /** The two square buttons, side by side. Either one drags the whole bar in edit mode. */
    private fun buildBar(ctx: Context): LinearLayout {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        lift(row, 95f)

        val obd = TextView(ctx).apply {
            text = "OBD"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            background = roundRect(COLOR_BUTTON, dp(BUTTON_RADIUS_DP).toFloat())
            setOnTouchListener(DragTouch(
                onTap = { onButtonTap() },
                onLongPress = { setEditing(!editing) },
                onDrag = { dx, dy -> moveButton(dx, dy) },
                dragAllowed = { editing }
            ))
        }
        button = obd
        row.addView(obd, LinearLayout.LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP)))

        val cam = FrameLayout(ctx).apply {
            background = roundRect(COLOR_BUTTON, dp(BUTTON_RADIUS_DP).toFloat())
            addView(ImageView(ctx).apply {
                setImageDrawable(AppCompatResources.getDrawable(ctx, R.drawable.ic_obd_webcam))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            setOnTouchListener(DragTouch(
                onTap = { onCameraTap() },
                onLongPress = { setEditing(!editing) },
                onDrag = { dx, dy -> moveButton(dx, dy) },
                dragAllowed = { editing }
            ))
        }
        cameraButton = cam
        row.addView(cam, LinearLayout.LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP)).apply {
            leftMargin = dp(BUTTON_GAP_DP)
        })
        return row
    }

    /** The USB camera picture, with a status line while there is no picture yet. */
    private fun buildCameraPanel(ctx: Context): FrameLayout {
        val root = FrameLayout(ctx)
        root.background = roundRect(Color.BLACK, dp(CAMERA_RADIUS_DP).toFloat()).apply {
            setStroke(dp(2), COLOR_ACCENT)
        }
        root.setPadding(dp(2), dp(2), dp(2), dp(2))
        lift(root, 91f)
        // Rounded corners for the picture too: clip the window to its rounded background.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) root.clipToOutline = true

        val texture = TextureView(ctx).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    cameraTexture = st
                    cameraSurface = Surface(st)
                    if (cameraOpen) startCamera()
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    stopCamera()
                    cameraSurface?.release()
                    cameraSurface = null
                    cameraTexture = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        cameraView = texture
        root.addView(texture, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val status = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            text = "Conecte a câmera USB pelo adaptador OTG."
        }
        cameraStatus = status
        root.addView(status, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Camera selector: USB plus every camera the tablet has.
        val options = ArrayList<Pair<String, String>>()
        options.add(CAM_USB to "USB")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            options.addAll(InternalCameraController.list(ctx))
        }
        if (options.none { it.first == cameraChoice }) cameraChoice = CAM_USB
        val chips = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        cameraChips.clear()
        for ((id, label) in options) {
            val chip = TextView(ctx).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnTouchListener(DragTouch(
                    onTap = { selectCamera(id) },
                    onLongPress = {},
                    onDrag = { _, _ -> },
                    dragAllowed = { false }
                ))
            }
            cameraChips.add(id to chip)
            chips.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) })
        }
        styleCameraChips()
        root.addView(chips, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply { setMargins(dp(8), dp(8), dp(52), 0) })

        val handle = TextView(ctx).apply {
            text = "⤡"
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            background = roundRect(COLOR_ACCENT, dp(20).toFloat())
            visibility = View.GONE
            setOnTouchListener(DragTouch(
                onTap = {},
                onLongPress = {},
                onDrag = { dx, dy -> resizeCamera(dx, dy) },
                dragAllowed = { editing }
            ))
        }
        cameraHandle = handle
        root.addView(handle, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.END))

        val close = TextView(ctx).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = roundRect(Color.parseColor("#99000000"), dp(18).toFloat())
            setOnTouchListener(DragTouch(
                onTap = { if (cameraOpen) onCameraTap() },
                onLongPress = {},
                onDrag = { _, _ -> },
                dragAllowed = { false }
            ))
        }
        root.addView(close, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(8), dp(8), 0)
        })

        root.setOnTouchListener(DragTouch(
            onTap = {},
            onLongPress = { setEditing(true) },
            onDrag = { dx, dy -> moveCamera(dx, dy) },
            dragAllowed = { editing }
        ))
        return root
    }

    // ---- USB camera ----

    private fun onCameraTap() {
        if (editing) {
            setEditing(false)
            return
        }
        cameraOpen = !cameraOpen
        if (cameraOpen) startCamera() else stopCamera()
        refreshVisibility()
    }

    private fun startCamera() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            setCameraStatus("A câmera USB precisa de Android 5.0 ou mais novo.")
            return
        }
        // Android 9+ hands a USB camera only to an app that holds the camera permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val granted = activity?.checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                setCameraStatus("Permita o acesso à câmera e toque no botão de novo.")
                activity?.requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
                cameraOpen = false
                refreshVisibility()
                return
            }
        }
        val target = cameraSurface ?: return // started again once the view has its surface
        val texture = cameraTexture ?: return
        val ctx = container?.context ?: return
        stopCamera()
        if (cameraChoice == CAM_USB) {
            val controller = UsbCameraController(ctx) { setCameraStatus(it) }
            camera = controller
            controller.start(target)
        } else {
            val controller = InternalCameraController(ctx, cameraChoice) { setCameraStatus(it) }
            internalCamera = controller
            controller.start(texture, target)
        }
    }

    private fun stopCamera() {
        camera?.stop()
        camera = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            (internalCamera as? InternalCameraController)?.stop()
        }
        internalCamera = null
        setCameraStatus(
            if (cameraChoice == CAM_USB) "Conecte a câmera USB pelo adaptador OTG." else "Abrindo câmera do tablet…"
        )
    }

    private fun selectCamera(id: String) {
        if (id == cameraChoice) return
        cameraChoice = id
        prefs.edit().putString(KEY_CAM_SOURCE, id).apply()
        styleCameraChips()
        AppLog.i("ObdOverlay: camera source $id")
        if (cameraOpen) startCamera()
    }

    private fun styleCameraChips() {
        for ((id, chip) in cameraChips) {
            val on = id == cameraChoice
            chip.setTextColor(if (on) COLOR_ON_ACCENT else Color.WHITE)
            chip.background = roundRect(if (on) COLOR_ACCENT else Color.parseColor("#99000000"), dp(14).toFloat())
        }
    }

    // ---- OBD2 data source ----

    /** Uses the paired ELM327 adapter when there is one (and Bluetooth access), else demo numbers. */
    private fun startSource() {
        source.stop()
        val device = if (hasBluetoothPermission()) Elm327DataSource.findPaired() else null
        source = if (device != null) {
            Elm327DataSource(device).also { elm ->
                elm.onState = { st -> showState(st) }
            }
        } else {
            DemoObdDataSource()
        }
        if (source.isDemo) setChip("DEMO", COLOR_ACCENT) else setChip("CONECTANDO", COLOR_WAIT)
        AppLog.i("ObdOverlay: source ${if (device != null) "ELM327" else "demo"}")
        source.start { reading -> show(reading) }
    }

    private fun hasBluetoothPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return activity?.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Asks for Bluetooth access (Android 12+) the first time the panel opens in demo mode. */
    private fun requestBluetoothIfNeeded() {
        if (Build.VERSION.SDK_INT >= 31 && !hasBluetoothPermission()) {
            activity?.requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT), BLUETOOTH_PERMISSION_REQUEST
            )
        }
    }

    private fun showState(state: Elm327DataSource.State) {
        when (state) {
            Elm327DataSource.State.CONNECTING -> setChip("CONECTANDO", COLOR_WAIT)
            Elm327DataSource.State.LIVE -> setChip("AO VIVO", COLOR_LIVE)
            Elm327DataSource.State.NO_CAR -> setChip("LIGUE A IGNIÇÃO", COLOR_WAIT)
            Elm327DataSource.State.LOST -> setChip("RECONECTANDO", COLOR_ALERT)
        }
    }

    private fun setChip(text: String, color: Int) {
        val chip = demoChip ?: return
        chip.text = text
        chip.background = roundRect(color, dp(10).toFloat())
        chip.visibility = View.VISIBLE
    }

    private fun setCameraStatus(text: String?) {
        val status = cameraStatus ?: return
        status.text = text ?: ""
        status.visibility = if (text == null) View.GONE else View.VISIBLE
        status.setBackgroundColor(if (text == null) Color.TRANSPARENT else Color.parseColor("#CC000000"))
    }

    private fun buildPanel(ctx: Context): FrameLayout {
        val root = FrameLayout(ctx)
        root.background = roundRect(COLOR_PANEL, dp(18).toFloat())
        lift(root, 90f)

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        // Header: title and the DEMO chip.
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(ctx).apply {
            text = "Painel do carro"
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val chip = TextView(ctx).apply {
            text = "DEMO"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = roundRect(COLOR_ACCENT, dp(10).toFloat())
            // A tap looks for the adapter again, e.g. after pairing it.
            setOnTouchListener(DragTouch(
                onTap = { requestBluetoothIfNeeded(); startSource() },
                onLongPress = {},
                onDrag = { _, _ -> },
                dragAllowed = { false }
            ))
        }
        demoChip = chip
        header.addView(chip)
        content.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        // Two rows of two tiles.
        val rpm = Tile(ctx, "Rotação", "rpm")
        val speed = Tile(ctx, "Velocidade", "km/h")
        val coolant = Tile(ctx, "Motor", "°C")
        val battery = Tile(ctx, "Bateria", "V")
        tiles.clear()
        tiles.addAll(listOf(rpm, speed, coolant, battery))
        coolantTile = coolant
        content.addView(row(ctx, rpm, speed), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { bottomMargin = dp(8) })
        content.addView(row(ctx, coolant, battery), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(content, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Edit mode helpers: a hint bar and a resize corner.
        val bar = TextView(ctx).apply {
            text = "Arraste para mover • canto ⤡ para redimensionar • toque num botão para salvar"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundRect(Color.parseColor("#E6000000"), dp(10).toFloat())
            visibility = View.GONE
        }
        editBar = bar
        root.addView(bar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply { setMargins(dp(10), 0, dp(10), 0) })

        val handle = TextView(ctx).apply {
            text = "⤡"
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            background = roundRect(COLOR_ACCENT, dp(20).toFloat())
            visibility = View.GONE
            setOnTouchListener(DragTouch(
                onTap = {},
                onLongPress = {},
                onDrag = { dx, dy -> resizePanel(dx, dy) },
                dragAllowed = { editing }
            ))
        }
        resizeHandle = handle
        root.addView(handle, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.END))

        // The panel always keeps its touches, so Android Auto underneath never gets a stray tap.
        root.setOnTouchListener(DragTouch(
            onTap = {},
            onLongPress = { setEditing(true) },
            onDrag = { dx, dy -> movePanel(dx, dy) },
            dragAllowed = { editing }
        ))
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sizeText() }
        return root
    }

    private fun row(ctx: Context, a: Tile, b: Tile): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(a.view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
            rightMargin = dp(8)
        })
        addView(b.view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
    }

    private inner class Tile(ctx: Context, label: String, unit: String) {
        val value = TextView(ctx).apply {
            text = "--"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setSingleLine(true)
        }
        val view = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundRect(COLOR_TILE, dp(14).toFloat())
            addView(TextView(ctx).apply {
                text = label
                setTextColor(COLOR_LABEL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            })
            addView(value)
            addView(TextView(ctx).apply {
                text = unit
                setTextColor(COLOR_LABEL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            })
        }

        fun setAlert(on: Boolean) {
            view.background = roundRect(if (on) COLOR_ALERT else COLOR_TILE, dp(14).toFloat())
        }
    }

    // ---- Showing data ----

    private fun show(r: ObdReading) {
        if (tiles.size < 4) return
        tiles[0].value.text = r.rpm?.toString() ?: "--"
        tiles[1].value.text = r.speedKmh?.toString() ?: "--"
        tiles[2].value.text = r.coolantC?.toString() ?: "--"
        tiles[3].value.text = r.batteryV?.let { String.format("%.1f", it) } ?: "--"

        val hot = (r.coolantC ?: 0) >= ALERT_COOLANT_C
        if (hot != alert) {
            alert = hot
            coolantTile?.setAlert(hot)
            // The button turns red too, so the alert is seen even with the panel closed.
            button?.background = roundRect(if (hot) COLOR_ALERT else COLOR_BUTTON, dp(BUTTON_RADIUS_DP).toFloat())
            if (hot) AppLog.w("ObdOverlay: engine temperature ${r.coolantC} C")
        }
    }

    /** Values scale with the panel, so a small panel stays readable and a big one fills up. */
    private fun sizeText() {
        for (tile in tiles) {
            val w = tile.view.width
            val h = tile.view.height
            if (w <= 0 || h <= 0) continue
            val px = min(h * 0.38f, w * 0.26f).coerceAtLeast(dp(12).toFloat())
            tile.value.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        }
    }

    // ---- Opening, editing, moving ----

    private fun onButtonTap() {
        if (editing) {
            setEditing(false)
            return
        }
        panelOpen = !panelOpen
        prefs.edit().putBoolean(KEY_OPEN, panelOpen).apply()
        if (panelOpen && source.isDemo) {
            requestBluetoothIfNeeded()
            startSource()
        }
        refreshVisibility()
    }

    private fun setEditing(on: Boolean) {
        editing = on
        if (on) panelOpen = true
        editBar?.visibility = if (on) View.VISIBLE else View.GONE
        resizeHandle?.visibility = if (on) View.VISIBLE else View.GONE
        cameraHandle?.visibility = if (on) View.VISIBLE else View.GONE
        panel?.background = if (on) {
            roundRect(COLOR_PANEL, dp(18).toFloat()).apply {
                setStroke(dp(2), COLOR_ACCENT, dp(8).toFloat(), dp(6).toFloat())
            }
        } else {
            roundRect(COLOR_PANEL, dp(18).toFloat())
        }
        if (!on) save()
        refreshVisibility()
    }

    private fun refreshVisibility() {
        bar?.visibility = if (visible) View.VISIBLE else View.GONE
        panel?.visibility = if (visible && panelOpen) View.VISIBLE else View.GONE
        cameraPanel?.visibility = if (visible && cameraOpen) View.VISIBLE else View.GONE
        // The camera button lights up while the camera is on.
        cameraButton?.background = roundRect(
            if (cameraOpen) COLOR_BUTTON_ON else COLOR_BUTTON, dp(BUTTON_RADIUS_DP).toFloat()
        )
    }

    private fun moveButton(dx: Float, dy: Float) {
        val c = container ?: return
        if (c.width == 0 || c.height == 0) return
        buttonX += dx / c.width
        buttonY += dy / c.height
        applyGeometry()
    }

    private fun movePanel(dx: Float, dy: Float) {
        val c = container ?: return
        if (c.width == 0 || c.height == 0) return
        panelX += dx / c.width
        panelY += dy / c.height
        applyGeometry()
    }

    private fun moveCamera(dx: Float, dy: Float) {
        val c = container ?: return
        if (c.width == 0 || c.height == 0) return
        camX += dx / c.width
        camY += dy / c.height
        applyGeometry()
    }

    private fun resizeCamera(dx: Float, dy: Float) {
        val c = container ?: return
        if (c.width == 0 || c.height == 0) return
        camW = (camW + dx / c.width).coerceIn(MIN_PANEL_W, 1f)
        camH = (camH + dy / c.height).coerceIn(MIN_PANEL_H, 1f)
        applyGeometry()
    }

    private fun resizePanel(dx: Float, dy: Float) {
        val c = container ?: return
        if (c.width == 0 || c.height == 0) return
        panelW = (panelW + dx / c.width).coerceIn(MIN_PANEL_W, 1f)
        panelH = (panelH + dy / c.height).coerceIn(MIN_PANEL_H, 1f)
        applyGeometry()
    }

    /** Turns the fractions into pixels and keeps everything on screen. */
    private fun applyGeometry() {
        val c = container ?: return
        val cw = c.width
        val ch = c.height
        if (cw <= 0 || ch <= 0) return

        panelW = panelW.coerceIn(MIN_PANEL_W, 1f)
        panelH = panelH.coerceIn(MIN_PANEL_H, 1f)
        panelX = panelX.coerceIn(0f, 1f - panelW)
        panelY = panelY.coerceIn(0f, 1f - panelH)
        panel?.let { p ->
            val lp = p.layoutParams as FrameLayout.LayoutParams
            lp.width = (panelW * cw).toInt()
            lp.height = (panelH * ch).toInt()
            lp.leftMargin = (panelX * cw).toInt()
            lp.topMargin = (panelY * ch).toInt()
            p.layoutParams = lp
        }

        camW = camW.coerceIn(MIN_PANEL_W, 1f)
        camH = camH.coerceIn(MIN_PANEL_H, 1f)
        camX = camX.coerceIn(0f, 1f - camW)
        camY = camY.coerceIn(0f, 1f - camH)
        cameraPanel?.let { p ->
            val lp = p.layoutParams as FrameLayout.LayoutParams
            lp.width = (camW * cw).toInt()
            lp.height = (camH * ch).toInt()
            lp.leftMargin = (camX * cw).toInt()
            lp.topMargin = (camY * ch).toInt()
            p.layoutParams = lp
        }

        val barW = dp(BUTTON_DP * 2 + BUTTON_GAP_DP)
        val barH = dp(BUTTON_DP)
        val maxX = max(0f, (cw - barW).toFloat() / cw)
        val maxY = max(0f, (ch - barH).toFloat() / ch)
        buttonX = buttonX.coerceIn(0f, maxX)
        buttonY = buttonY.coerceIn(0f, maxY)
        bar?.let { b ->
            val lp = b.layoutParams as FrameLayout.LayoutParams
            lp.leftMargin = (buttonX * cw).toInt()
            lp.topMargin = (buttonY * ch).toInt()
            b.layoutParams = lp
        }
    }

    private fun save() {
        prefs.edit()
            .putFloat(KEY_BUTTON_X, buttonX)
            .putFloat(KEY_BUTTON_Y, buttonY)
            .putFloat(KEY_PANEL_X, panelX)
            .putFloat(KEY_PANEL_Y, panelY)
            .putFloat(KEY_PANEL_W, panelW)
            .putFloat(KEY_PANEL_H, panelH)
            .putFloat(KEY_CAM_X, camX)
            .putFloat(KEY_CAM_Y, camY)
            .putFloat(KEY_CAM_W, camW)
            .putFloat(KEY_CAM_H, camH)
            .putBoolean(KEY_OPEN, panelOpen)
            .apply()
        AppLog.i("ObdOverlay: layout saved")
    }

    // ---- Helpers ----

    /** Tap, long press and (when allowed) drag, from one touch listener. Always keeps the touch. */
    private class DragTouch(
        private val onTap: () -> Unit,
        private val onLongPress: () -> Unit,
        private val onDrag: (Float, Float) -> Unit,
        private val dragAllowed: () -> Boolean
    ) : View.OnTouchListener {
        private val handler = Handler(Looper.getMainLooper())
        private var lastX = 0f
        private var lastY = 0f
        private var downX = 0f
        private var downY = 0f
        private var moved = false
        private var longFired = false
        private val longPress = Runnable {
            longFired = true
            onLongPress()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, ev: MotionEvent): Boolean {
            val slop = ViewConfiguration.get(v.context).scaledTouchSlop
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    lastX = ev.rawX; lastY = ev.rawY
                    moved = false
                    longFired = false
                    handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && (abs(ev.rawX - downX) > slop || abs(ev.rawY - downY) > slop)) {
                        moved = true
                        handler.removeCallbacks(longPress)
                    }
                    if (moved && dragAllowed()) onDrag(ev.rawX - lastX, ev.rawY - lastY)
                    lastX = ev.rawX; lastY = ev.rawY
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (!moved && !longFired) onTap()
                }
                MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(longPress)
            }
            return true
        }
    }

    private fun lift(v: View, z: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            v.elevation = z
            v.translationZ = z
        }
    }

    private fun roundRect(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    companion object {
        private const val PREFS = "obd_overlay"
        private const val KEY_OPEN = "panel_open"
        private const val KEY_BUTTON_X = "button_x"
        private const val KEY_BUTTON_Y = "button_y"
        private const val KEY_PANEL_X = "panel_x"
        private const val KEY_PANEL_Y = "panel_y"
        private const val KEY_PANEL_W = "panel_w"
        private const val KEY_PANEL_H = "panel_h"
        private const val KEY_CAM_X = "cam_x"
        private const val KEY_CAM_Y = "cam_y"
        private const val KEY_CAM_W = "cam_w"
        private const val KEY_CAM_H = "cam_h"
        const val CAMERA_PERMISSION_REQUEST = 4711
        const val BLUETOOTH_PERMISSION_REQUEST = 4712
        private const val KEY_CAM_SOURCE = "cam_source"
        private const val CAM_USB = "usb"

        private const val BUTTON_DP = 48
        private const val BUTTON_GAP_DP = 8
        private const val BUTTON_RADIUS_DP = 10
        private const val CAMERA_RADIUS_DP = 20
        private const val MIN_PANEL_W = 0.15f
        private const val MIN_PANEL_H = 0.25f
        const val ALERT_COOLANT_C = 105

        private val COLOR_PANEL = Color.parseColor("#F2141218")
        private val COLOR_TILE = Color.parseColor("#26FFFFFF")
        private val COLOR_BUTTON = Color.parseColor("#CC2A2438")
        private val COLOR_BUTTON_ON = Color.parseColor("#E65B4A9E")
        private val COLOR_ACCENT = Color.parseColor("#A78BFA")
        private val COLOR_LABEL = Color.parseColor("#B3FFFFFF")
        private val COLOR_ALERT = Color.parseColor("#E6DC2626")
        private val COLOR_LIVE = Color.parseColor("#97C459")
        private val COLOR_WAIT = Color.parseColor("#FAC775")
        private val COLOR_ON_ACCENT = Color.parseColor("#26215C")
    }
}
