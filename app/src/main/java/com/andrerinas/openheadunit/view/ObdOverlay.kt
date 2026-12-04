package com.andrerinas.openheadunit.view

import android.annotation.SuppressLint
import android.content.Context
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
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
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
 * A small "OBD" button opens and closes the panel. A long press on the button enters edit mode:
 * then the button and the panel can be dragged, the corner of the panel resizes it, and a tap
 * on the button saves and leaves edit mode. Positions are kept as fractions of the screen, so
 * they survive rotation and resolution changes.
 *
 * Touches on the button and the open panel stay here and never reach Android Auto; everywhere
 * else Android Auto keeps working as before.
 */
class ObdOverlay(
    context: Context,
    private val source: ObdDataSource = DemoObdDataSource()
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var container: FrameLayout? = null
    private var button: TextView? = null
    private var panel: FrameLayout? = null
    private var editBar: TextView? = null
    private var resizeHandle: TextView? = null
    private var demoChip: TextView? = null
    private val tiles = ArrayList<Tile>()
    private var coolantTile: Tile? = null

    private var panelOpen = prefs.getBoolean(KEY_OPEN, false)
    private var editing = false
    private var visible = true
    private var alert = false
    private var density = 1f

    // Geometry as fractions of the container.
    private var buttonX = prefs.getFloat(KEY_BUTTON_X, 0.80f)
    private var buttonY = prefs.getFloat(KEY_BUTTON_Y, 0.885f)
    private var panelX = prefs.getFloat(KEY_PANEL_X, 0.625f)
    private var panelY = prefs.getFloat(KEY_PANEL_Y, 0.03f)
    private var panelW = prefs.getFloat(KEY_PANEL_W, 0.355f)
    private var panelH = prefs.getFloat(KEY_PANEL_H, 0.80f)

    private val layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
        if (r - l != oldR - oldL || b - t != oldB - oldT) applyGeometry()
    }

    val isAttached: Boolean get() = button != null

    fun attachTo(target: FrameLayout) {
        if (button != null) return
        container = target
        density = target.resources.displayMetrics.density
        val ctx = target.context

        val panelView = buildPanel(ctx)
        val buttonView = buildButton(ctx)
        panel = panelView
        button = buttonView

        target.addView(panelView, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        target.addView(buttonView, FrameLayout.LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP), Gravity.TOP or Gravity.START))
        target.addOnLayoutChangeListener(layoutListener)
        applyGeometry()
        refreshVisibility()

        source.start { reading -> show(reading) }
        AppLog.i("ObdOverlay: attached (demo=${source.isDemo})")
    }

    /** Below API 21 nothing elevates these views, so re-lift them after anything is added over them. */
    fun bringToFront() {
        panel?.bringToFront()
        button?.bringToFront()
    }

    fun setVisible(show: Boolean) {
        visible = show
        refreshVisibility()
    }

    fun release() {
        source.stop()
        container?.removeOnLayoutChangeListener(layoutListener)
        container?.removeView(panel)
        container?.removeView(button)
        panel = null
        button = null
        container = null
    }

    // ---- Building the views ----

    private fun buildButton(ctx: Context): TextView = TextView(ctx).apply {
        text = "OBD"
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(null, Typeface.BOLD)
        background = roundRect(COLOR_BUTTON, dp(BUTTON_DP) / 2f)
        lift(this, 95f)
        setOnTouchListener(DragTouch(
            onTap = { onButtonTap() },
            onLongPress = { setEditing(!editing) },
            onDrag = { dx, dy -> moveButton(dx, dy) },
            dragAllowed = { editing }
        ))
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
            visibility = if (source.isDemo) View.VISIBLE else View.GONE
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
            text = "Arraste para mover • canto ⤡ para redimensionar • toque em OBD para salvar"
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
            button?.background = roundRect(if (hot) COLOR_ALERT else COLOR_BUTTON, dp(BUTTON_DP) / 2f)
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
        refreshVisibility()
    }

    private fun setEditing(on: Boolean) {
        editing = on
        if (on) panelOpen = true
        editBar?.visibility = if (on) View.VISIBLE else View.GONE
        resizeHandle?.visibility = if (on) View.VISIBLE else View.GONE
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
        button?.visibility = if (visible) View.VISIBLE else View.GONE
        panel?.visibility = if (visible && panelOpen) View.VISIBLE else View.GONE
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

        val size = dp(BUTTON_DP)
        val maxX = max(0f, (cw - size).toFloat() / cw)
        val maxY = max(0f, (ch - size).toFloat() / ch)
        buttonX = buttonX.coerceIn(0f, maxX)
        buttonY = buttonY.coerceIn(0f, maxY)
        button?.let { b ->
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

        private const val BUTTON_DP = 48
        private const val MIN_PANEL_W = 0.15f
        private const val MIN_PANEL_H = 0.25f
        const val ALERT_COOLANT_C = 105

        private val COLOR_PANEL = Color.parseColor("#F2141218")
        private val COLOR_TILE = Color.parseColor("#26FFFFFF")
        private val COLOR_BUTTON = Color.parseColor("#CC2A2438")
        private val COLOR_ACCENT = Color.parseColor("#A78BFA")
        private val COLOR_LABEL = Color.parseColor("#B3FFFFFF")
        private val COLOR_ALERT = Color.parseColor("#E6DC2626")
    }
}
