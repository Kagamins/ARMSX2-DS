package com.armsx2.dualscreen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer

/**
 * Draws a game HUD profile on the second screen: a minimap with a heading pointer, bars,
 * counters, contextual button glyphs, an inventory grid and plain buttons.
 *
 * A plain View drawing on a Canvas, for the reason SecondScreen gives for its own panel: it lives
 * in a Presentation, outside the Compose tree. It draws only when [setSlot] hands it new state or
 * a touch changes what is pressed, so an idle game costs no frames here.
 *
 * The view knows nothing about the emulator. It reads [DsState] and reports taps to [Host].
 */
class GameHudView(context: Context) : View(context) {

    interface Host {
        /** A widget asked for a profile action. [arg] is the tapped cell for grids, else 0. */
        fun fire(action: String, arg: Int)

        /** A hold-button went down or up; [code] is a NativeApp.setPadButton key code. */
        fun padButton(code: Int, down: Boolean)
    }

    var host: Host? = null
    val state = DsState()

    private var profile: DsCompiled? = null
    private var baseDir: File? = null
    private var renderers: List<Renderer> = emptyList()
    private var message: String = ""
    private var status: String = ""
    private var statusUntil = 0L
    private val content = RectF()
    private val bitmaps = HashMap<String, Bitmap?>()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT }
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private val tmp = RectF()
    private val vec = FloatArray(3)
    private val dp = resources.displayMetrics.density

    private var pressed: Renderer? = null
    private var pressedAt = 0L

    /** Show [p], or nothing when null. [dir] is where the profile's images are looked up. */
    fun setProfile(p: DsCompiled?, dir: File?) {
        pressed?.cancel()
        pressed = null
        profile = p
        baseDir = dir
        bitmaps.clear()
        state.attach(null)
        renderers = p?.widgets?.mapNotNull { build(it) } ?: emptyList()
        layoutWidgets()
        invalidate()
    }

    /** Shown in the middle of the view while there is nothing to draw, e.g. a profile error. */
    fun setMessage(m: String) {
        message = m
        invalidate()
    }

    /** A short line at the bottom for a few seconds, e.g. why a write was refused. */
    fun flash(s: String) {
        status = s
        statusUntil = SystemClock.uptimeMillis() + 3000
        invalidate()
    }

    fun setSlot(slot: ByteBuffer?) {
        state.attach(slot)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutWidgets()
    }

    /** Fit the profile's design canvas inside the view, centred, and place every widget on it. */
    private fun layoutWidgets() {
        val p = profile ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        var cw = vw
        var chh = vw / p.designAspect
        if (chh > vh) {
            chh = vh
            cw = vh * p.designAspect
        }
        content.set((vw - cw) / 2f, (vh - chh) / 2f, (vw + cw) / 2f, (vh + chh) / 2f)
        for (r in renderers) {
            val q = r.w.rect
            r.px.set(
                content.left + q[0] * cw, content.top + q[1] * chh,
                content.left + (q[0] + q[2]) * cw, content.top + (q[1] + q[3]) * chh,
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val p = profile
        if (p == null || !state.attached) {
            if (message.isNotEmpty()) centred(canvas, message, width / 2f, height / 2f, 15f * dp, TEXT_DIM)
            return
        }
        for (r in renderers) {
            if (state.holds(r.w.showWhen, p.channels)) r.draw(canvas)
        }
        if (status.isNotEmpty() && SystemClock.uptimeMillis() < statusUntil) {
            text.textAlign = Paint.Align.CENTER
            text.textSize = 13f * dp
            text.color = WARN
            canvas.drawText(status, width / 2f, height - 8f * dp, text)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val p = profile ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = renderers.lastOrNull {
                    it.interactive && it.px.contains(event.x, event.y) && state.holds(it.w.showWhen, p.channels)
                } ?: return false
                pressed = hit
                pressedAt = SystemClock.uptimeMillis()
                hit.down()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val r = pressed ?: return false
                pressed = null
                r.up(event.x, event.y, SystemClock.uptimeMillis() - pressedAt >= LONG_PRESS_MS)
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed?.cancel()
                pressed = null
                invalidate()
                return true
            }
        }
        return pressed != null
    }

    /** Releases whatever a finger is holding; called when the panel goes away. */
    fun releaseTouch() {
        pressed?.cancel()
        pressed = null
    }

    // ---- widgets ---------------------------------------------------------------------------

    private fun build(w: DsWidget): Renderer? = when (w.type) {
        "minimap" -> Minimap(w)
        "bar" -> Bar(w)
        "text", "counter" -> Counter(w)
        "glyph" -> Glyph(w)
        "grid" -> Grid(w)
        "button" -> Button(w)
        else -> null // a widget type from a newer profile: skip it, draw the rest
    }

    private fun channel(w: DsWidget, key: String): DsChannel? =
        if (w.props.has(key)) profile?.channels?.get(w.props.optString(key)) else null

    private class Tap(val action: String, val index: Boolean, val arg: Int)

    private fun tapOf(w: DsWidget, key: String): Tap? {
        if (!w.props.has(key)) return null
        val v = w.props.opt(key)
        if (v is JSONObject) {
            val arg = v.opt("arg")
            return Tap(v.optString("action"), arg == "index", if (arg is Number) arg.toInt() else 0)
        }
        return Tap(v.toString(), false, 0)
    }

    private abstract inner class Renderer(val w: DsWidget) {
        val px = RectF()
        open val interactive: Boolean = false
        abstract fun draw(c: Canvas)
        open fun down() {}
        open fun up(x: Float, y: Float, long: Boolean) {}
        open fun cancel() {}

        protected val onTap = tapOf(w, "on_tap")
        protected val onLong = tapOf(w, "on_long_press")

        protected fun fire(tap: Tap?, index: Int) {
            if (tap == null) return
            host?.fire(tap.action, if (tap.index) index else tap.arg)
        }

        protected fun frame(c: Canvas, fillColor: Int, strokeColor: Int) {
            val r = 6f * dp
            fill.color = fillColor
            c.drawRoundRect(px, r, r, fill)
            stroke.color = strokeColor
            stroke.strokeWidth = 1f * dp
            c.drawRoundRect(px, r, r, stroke)
        }
    }

    private inner class Minimap(w: DsWidget) : Renderer(w) {
        private val area = channel(w, "area")
        private val position = channel(w, "position")
        private val heading = channel(w, "heading")
        private val axisU = axis(w.props.optJSONArray("plane")?.optString(0, "x") ?: "x")
        private val axisV = axis(w.props.optJSONArray("plane")?.optString(1, "z") ?: "z")
        private val areas = w.props.optJSONObject("areas")
        private val flipV = w.props.optBoolean("flip_v", false)
        private val headingDeg = w.props.optString("heading_unit", "rad") == "deg"
        private val headingSign = if (w.props.optDouble("heading_sign", 1.0) < 0) -1.0 else 1.0
        private val headingOffset = Math.toRadians(w.props.optDouble("heading_offset_deg", 0.0))
        private val dest = RectF()
        override val interactive: Boolean get() = onTap != null || onLong != null

        private fun axis(name: String): Int = when (name.lowercase()) {
            "y" -> 1
            "z" -> 2
            else -> 0
        }

        override fun up(x: Float, y: Float, long: Boolean) {
            if (long && onLong != null) fire(onLong, 0) else fire(onTap, 0)
        }

        override fun draw(c: Canvas) {
            frame(c, PANEL, BORDER)
            val p = profile ?: return
            val areaId = state.int(area)
            // The area's own entry, else "default", else the widget itself carries the bounds.
            val cfg = areas?.optJSONObject(areaId?.toString() ?: "default") ?: areas?.optJSONObject("default") ?: w.props
            val lo = cfg.optJSONArray("world_min")
            val hi = cfg.optJSONArray("world_max")
            val bmp = bitmap(cfg.optString("image", ""))

            // The map keeps its own shape inside the widget.
            val pad = 4f * dp
            val bw = px.width() - 2 * pad
            val bh = px.height() - 2 * pad
            var mapAspect = 1f
            if (bmp != null && bmp.height > 0) {
                mapAspect = bmp.width.toFloat() / bmp.height
            } else if (lo != null && hi != null) {
                val du = Math.abs(hi.optDouble(0, 1.0) - lo.optDouble(0, 0.0))
                val dv = Math.abs(hi.optDouble(1, 1.0) - lo.optDouble(1, 0.0))
                if (du > 0 && dv > 0) mapAspect = (du / dv).toFloat()
            }
            var dw = bw
            var dh = bw / mapAspect
            if (dh > bh) {
                dh = bh
                dw = bh * mapAspect
            }
            dest.set(px.centerX() - dw / 2, px.centerY() - dh / 2, px.centerX() + dw / 2, px.centerY() + dh / 2)

            if (bmp != null) {
                c.drawBitmap(bmp, null, dest, image)
            } else {
                stroke.color = GRID
                stroke.strokeWidth = 1f * dp
                for (i in 1 until 8) {
                    val gx = dest.left + dest.width() * i / 8f
                    val gy = dest.top + dest.height() * i / 8f
                    c.drawLine(gx, dest.top, gx, dest.bottom, stroke)
                    c.drawLine(dest.left, gy, dest.right, gy, stroke)
                }
            }

            val areaName = areaId?.let { id -> area?.let { a -> p.enums[a.name]?.get(id) } }
            if (areaName != null) {
                text.textAlign = Paint.Align.LEFT
                text.textSize = 12f * dp
                text.color = TEXT_DIM
                c.drawText(areaName, px.left + 8f * dp, px.top + 16f * dp, text)
            }

            if (lo == null || hi == null || !state.vec3(position, vec)) return
            val u0 = lo.optDouble(0, 0.0)
            val v0 = lo.optDouble(1, 0.0)
            val du = hi.optDouble(0, 1.0) - u0
            val dv = hi.optDouble(1, 1.0) - v0
            if (du == 0.0 || dv == 0.0) return
            val u = ((vec[axisU] - u0) / du).toFloat().coerceIn(0f, 1f)
            var v = ((vec[axisV] - v0) / dv).toFloat().coerceIn(0f, 1f)
            if (flipV) v = 1f - v
            val mx = dest.left + u * dest.width()
            val my = dest.top + v * dest.height()

            val size = 9f * dp
            fill.color = ACCENT
            val h = state.num(heading)
            if (h.isNaN()) {
                c.drawCircle(mx, my, size * 0.6f, fill)
                return
            }
            // 0 points up the screen and angles grow clockwise; a profile lines its game up with
            // heading_unit, heading_sign and heading_offset_deg.
            val a = headingSign * (if (headingDeg) Math.toRadians(h) else h) + headingOffset
            val sin = Math.sin(a).toFloat()
            val cos = Math.cos(a).toFloat()
            path.rewind()
            path.moveTo(mx + sin * size * 1.4f, my - cos * size * 1.4f)
            path.lineTo(mx + cos * size * 0.7f - sin * size * 0.7f, my + sin * size * 0.7f + cos * size * 0.7f)
            path.lineTo(mx - sin * size * 0.2f, my + cos * size * 0.2f)
            path.lineTo(mx - cos * size * 0.7f - sin * size * 0.7f, my - sin * size * 0.7f + cos * size * 0.7f)
            path.close()
            c.drawPath(path, fill)
        }
    }

    private inner class Bar(w: DsWidget) : Renderer(w) {
        private val value = channel(w, "value")
        private val max = channel(w, "max")
        private val label = w.props.optString("label", "")
        private val color = parseColor(w.props.optString("color", ""), GOOD)

        override fun draw(c: Canvas) {
            val v = state.num(value)
            val m = if (max != null) state.num(max) else w.props.optDouble("max_value", 100.0)
            val known = !v.isNaN() && !m.isNaN() && m > 0
            val f = if (known) (v / m).toFloat().coerceIn(0f, 1f) else 0f

            val r = px.height() * 0.22f
            fill.color = PANEL
            c.drawRoundRect(px, r, r, fill)
            if (known) {
                tmp.set(px.left, px.top, px.left + px.width() * f, px.bottom)
                fill.color = if (f < 0.25f) BAD else color
                c.drawRoundRect(tmp, r, r, fill)
            }
            stroke.color = BORDER
            stroke.strokeWidth = 1f * dp
            c.drawRoundRect(px, r, r, stroke)

            text.textSize = px.height() * 0.55f
            text.color = if (known) TEXT else TEXT_DIM
            val base = px.centerY() + text.textSize * 0.35f
            text.textAlign = Paint.Align.LEFT
            c.drawText(label, px.left + px.height() * 0.3f, base, text)
            text.textAlign = Paint.Align.RIGHT
            c.drawText(if (known) "${v.toLong()}/${m.toLong()}" else "--", px.right - px.height() * 0.3f, base, text)
        }
    }

    private inner class Counter(w: DsWidget) : Renderer(w) {
        private val value = channel(w, "value")
        private val label = w.props.optString("label", "")

        override fun draw(c: Canvas) {
            frame(c, PANEL, BORDER)
            val p = profile ?: return
            val v = state.num(value)
            val shown = when {
                v.isNaN() -> "--"
                value != null && value.type.integer -> p.enums[value.name]?.get(v.toLong().toInt()) ?: v.toLong().toString()
                else -> String.format("%.1f", v)
            }
            text.textAlign = Paint.Align.CENTER
            text.textSize = px.height() * 0.24f
            text.color = TEXT_DIM
            c.drawText(label, px.centerX(), px.top + px.height() * 0.32f, text)
            text.textSize = px.height() * 0.40f
            text.color = TEXT
            c.drawText(shown, px.centerX(), px.top + px.height() * 0.80f, text)
        }
    }

    /** A contextual prompt: which face button does what right now. Hidden when there is none. */
    private inner class Glyph(w: DsWidget) : Renderer(w) {
        private val source = channel(w, "source")
        private val map = w.props.optJSONObject("map")
        private val hidden = HashSet<Int>().also { set ->
            val arr = w.props.optJSONArray("hide_on")
            if (arr != null) for (i in 0 until arr.length()) set.add(arr.optInt(i))
        }
        private var down = false
        override val interactive: Boolean get() = onTap != null && entry() != null

        private fun entry(): JSONObject? {
            val v = state.int(source) ?: return null
            if (v in hidden) return null
            return map?.optJSONObject(v.toString())
        }

        override fun down() {
            down = true
        }

        override fun cancel() {
            down = false
        }

        override fun up(x: Float, y: Float, long: Boolean) {
            down = false
            if (entry() != null) fire(onTap, 0)
        }

        override fun draw(c: Canvas) {
            val e = entry() ?: return
            frame(c, if (down) PRESSED else PANEL, ACCENT)
            val s = Math.min(px.height() * 0.5f, px.width() * 0.3f)
            val cx = px.left + px.height() * 0.5f
            icon(c, e.optString("icon", ""), cx, px.centerY(), s)
            text.textAlign = Paint.Align.LEFT
            text.textSize = Math.min(px.height() * 0.32f, 22f * dp)
            text.color = TEXT
            c.drawText(e.optString("label", ""), cx + s * 0.9f, px.centerY() + text.textSize * 0.35f, text)
        }
    }

    /** An array of records, e.g. inventory slots. */
    private inner class Grid(w: DsWidget) : Renderer(w) {
        private val source = channel(w, "source")
        private val selected = channel(w, "selected")
        private val columns = w.props.optInt("columns", 6).coerceIn(1, 16)
        private val rows = w.props.optInt("rows", 4).coerceIn(1, 16)
        private val iconField = source?.layout?.field(w.props.optString("icon_field", "item"))
        private val badgeField = source?.layout?.field(w.props.optString("badge_field", ""))
        private val names = w.props.optJSONObject("names")
        private val emptyValue = w.props.optInt("empty_value", 0)
        private var downIndex = -1
        override val interactive: Boolean get() = onTap != null

        private fun indexAt(x: Float, y: Float): Int {
            val col = ((x - px.left) / px.width() * columns).toInt()
            val row = ((y - px.top) / px.height() * rows).toInt()
            if (col < 0 || col >= columns || row < 0 || row >= rows) return -1
            return row * columns + col
        }

        override fun up(x: Float, y: Float, long: Boolean) {
            val i = indexAt(x, y)
            downIndex = -1
            val count = source?.layout?.count ?: 0
            if (i in 0 until count) fire(onTap, i)
        }

        override fun cancel() {
            downIndex = -1
        }

        override fun draw(c: Canvas) {
            val layout = source?.layout ?: return
            val cw = px.width() / columns
            val chh = px.height() / rows
            val sel = state.int(selected) ?: -1
            val gap = 2f * dp
            for (i in 0 until Math.min(layout.count, columns * rows)) {
                val col = i % columns
                val row = i / columns
                tmp.set(
                    px.left + col * cw + gap, px.top + row * chh + gap,
                    px.left + (col + 1) * cw - gap, px.top + (row + 1) * chh - gap,
                )
                fill.color = PANEL
                c.drawRoundRect(tmp, 4f * dp, 4f * dp, fill)
                stroke.color = if (i == sel) ACCENT else BORDER
                stroke.strokeWidth = (if (i == sel) 2f else 1f) * dp
                c.drawRoundRect(tmp, 4f * dp, 4f * dp, stroke)

                val item = state.field(source, i, iconField)
                if (item.isNaN() || item.toInt() == emptyValue) continue
                val id = item.toInt()
                val label = names?.optString(id.toString(), "")?.takeIf { it.isNotEmpty() } ?: id.toString()
                text.textAlign = Paint.Align.CENTER
                text.textSize = Math.min(chh * 0.30f, cw * 0.9f / Math.max(2, Math.min(label.length, 8)) * 1.6f)
                text.color = TEXT
                c.drawText(
                    if (label.length > 8) label.substring(0, 8) else label,
                    tmp.centerX(), tmp.centerY() + text.textSize * 0.35f, text,
                )
                val badge = state.field(source, i, badgeField)
                if (!badge.isNaN()) {
                    text.textAlign = Paint.Align.RIGHT
                    text.textSize = chh * 0.22f
                    text.color = TEXT_DIM
                    c.drawText(badge.toInt().toString(), tmp.right - 3f * dp, tmp.bottom - 3f * dp, text)
                }
            }
        }
    }

    /** A plain button: fires an action on tap, or holds a pad button while it is pressed. */
    private inner class Button(w: DsWidget) : Renderer(w) {
        private val label = w.props.optString("label", "")
        private val hold = DsProfileCompiler.PAD_BUTTONS[w.props.optString("hold", "").lowercase()]
        private var down = false
        override val interactive: Boolean get() = true

        override fun down() {
            down = true
            hold?.let { host?.padButton(it, true) }
        }

        override fun up(x: Float, y: Float, long: Boolean) {
            down = false
            if (hold != null) host?.padButton(hold, false)
            else if (long && onLong != null) fire(onLong, 0)
            else fire(onTap, 0)
        }

        override fun cancel() {
            if (down && hold != null) host?.padButton(hold, false)
            down = false
        }

        override fun draw(c: Canvas) {
            frame(c, if (down) PRESSED else PANEL, BORDER)
            text.textAlign = Paint.Align.CENTER
            text.textSize = Math.min(px.height() * 0.4f, 20f * dp)
            text.color = TEXT
            c.drawText(label, px.centerX(), px.centerY() + text.textSize * 0.35f, text)
        }
    }

    // ---- drawing helpers -------------------------------------------------------------------

    private fun centred(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int) {
        text.textAlign = Paint.Align.CENTER
        text.textSize = size
        text.color = color
        var line = y - (s.count { it == '\n' }) * size * 0.6f
        for (part in s.split('\n')) {
            c.drawText(part, x, line, text)
            line += size * 1.2f
        }
    }

    /** The four PlayStation face shapes, drawn rather than typed so no font has to carry them. */
    private fun icon(c: Canvas, name: String, cx: Float, cy: Float, s: Float) {
        stroke.strokeWidth = Math.max(2f * dp, s * 0.12f)
        val r = s * 0.5f
        when (name.lowercase()) {
            "cross" -> {
                stroke.color = FACE_CROSS
                c.drawLine(cx - r * 0.7f, cy - r * 0.7f, cx + r * 0.7f, cy + r * 0.7f, stroke)
                c.drawLine(cx - r * 0.7f, cy + r * 0.7f, cx + r * 0.7f, cy - r * 0.7f, stroke)
            }
            "circle" -> {
                stroke.color = FACE_CIRCLE
                c.drawCircle(cx, cy, r * 0.8f, stroke)
            }
            "square" -> {
                stroke.color = FACE_SQUARE
                c.drawRect(cx - r * 0.7f, cy - r * 0.7f, cx + r * 0.7f, cy + r * 0.7f, stroke)
            }
            "triangle" -> {
                stroke.color = FACE_TRIANGLE
                path.rewind()
                path.moveTo(cx, cy - r * 0.85f)
                path.lineTo(cx + r * 0.85f, cy + r * 0.65f)
                path.lineTo(cx - r * 0.85f, cy + r * 0.65f)
                path.close()
                c.drawPath(path, stroke)
            }
            else -> {
                text.textAlign = Paint.Align.CENTER
                text.textSize = s * 0.55f
                text.color = TEXT
                c.drawText(name.uppercase(), cx, cy + text.textSize * 0.35f, text)
            }
        }
    }

    /** Map art, looked up beside the profile file. A missing or unreadable file draws a grid. */
    private fun bitmap(name: String): Bitmap? {
        if (name.isEmpty()) return null
        if (bitmaps.containsKey(name)) return bitmaps[name]
        val dir = baseDir
        var bmp: Bitmap? = null
        if (dir != null) {
            try {
                val file = File(dir, name)
                // Stay inside the profile folder whatever the profile says.
                if (file.canonicalPath.startsWith(dir.canonicalPath + File.separator) && file.isFile) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
                    bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            } catch (e: Exception) {
                bmp = null
            } catch (e: OutOfMemoryError) {
                bmp = null
            }
        }
        bitmaps[name] = bmp
        return bmp
    }

    private fun parseColor(s: String, fallback: Int): Int =
        if (s.isEmpty()) fallback else try {
            Color.parseColor(s)
        } catch (e: IllegalArgumentException) {
            fallback
        }

    private companion object {
        const val LONG_PRESS_MS = 500L
        val PANEL = 0xFF10151D.toInt()
        val PRESSED = 0xFF22304A.toInt()
        val BORDER = 0xFF2A3445.toInt()
        val GRID = 0xFF1C2431.toInt()
        val TEXT = 0xFFE6EAF0.toInt()
        val TEXT_DIM = 0xFF9AA0A6.toInt()
        val ACCENT = 0xFF7FB2FF.toInt()
        val GOOD = 0xFF3FA36B.toInt()
        val BAD = 0xFFC2483D.toInt()
        val WARN = 0xFFE0B341.toInt()
        val FACE_CROSS = 0xFF7FB2FF.toInt()
        val FACE_CIRCLE = 0xFFE5766B.toInt()
        val FACE_SQUARE = 0xFFD98BC7.toInt()
        val FACE_TRIANGLE = 0xFF6FCBA5.toInt()
    }
}
