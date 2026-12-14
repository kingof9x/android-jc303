// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The WASP sequencer screen: MAIN (generate and shape), EDIT (step editor with layer locks) and
 * SLOTS (pattern memory and the chain). Drawn at 930 x 540 and scaled to fit, like the panel.
 */
@SuppressLint("ViewConstructor")
class WaspView(context: Context, private val synth: Synth, private val gui: GuiAssets) : View(context) {

    interface Host {
        fun back()
        fun pickFromList(title: String, options: List<String>, selected: Int, onPick: (Int) -> Unit)
        fun showSlotMenu(slot: Int)
    }

    var host: Host? = null

    private val W = 930f
    private val H = 540f
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f

    // ── colours ──────────────────────────────────────────────────────────────
    private val BG = 0xff17181b.toInt()
    private val PANEL = 0xff212328.toInt()
    private val LINE = 0xff34373d.toInt()
    private val AMBER = 0xffe8b800.toInt()
    private val AMBER_DIM = 0xff5c4a10.toInt()
    private val TEXT = 0xffd8d8d8.toInt()
    private val LABEL = 0xff9a9ea6.toInt()
    private val LCD = 0xff9bea81.toInt()
    private val BLUE = 0xff4a8cff.toInt()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); color = LABEL }
    private val lcd = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = gui.lcdFont; color = LCD }

    // ── state from the engine ────────────────────────────────────────────────
    private val rendered = IntArray(17)
    private val playState = IntArray(8)
    private fun running() = playState[0] == 1 && playState[6] == 1

    var page = 0
        private set
    private var layer = Wasp.LAYER_NOTE
    private var bank = 0
    var selectedSlot = 0
        private set
    private val keyboardHeld = sortedSetOf<Int>()

    fun refresh() {
        NativeEngine.waspRendered(rendered)
        NativeEngine.waspPlayState(playState)
    }

    // ── controls ─────────────────────────────────────────────────────────────
    private abstract inner class Control(val rect: RectF) {
        open fun visible() = true
        open fun hit(x: Float, y: Float) = visible() && rect.contains(x, y)
        abstract fun draw(c: Canvas)
        open fun down(x: Float, y: Float) {}
        open fun move(x: Float, y: Float, dx: Float, dy: Float) {}
        open fun up(x: Float, y: Float, tap: Boolean) {}
        open fun longPress(): Boolean = false
        open fun doubleTap() {}
        open val wantsDrag = false
        var pressed = false
    }

    private open inner class Knob(
        x: Float, y: Float, size: Float, val p: Wasp.P, val big: Boolean = false,
        val pageOf: Int, val choices: (() -> List<String>)? = null,
    ) : Control(RectF(x, y, x + size, y + size)) {
        override val wantsDrag = true
        override fun visible() = page == pageOf
        private var dragValue = 0f

        override fun draw(c: Canvas) {
            val v = Wasp[p]
            val frames = gui.knobLarge
            val idx = ceil(p.norm(v) * (frames.size - 1)).toInt().coerceIn(0, frames.size - 1)
            c.drawBitmap(frames[idx], null, rect, bmpPaint)
            label.textSize = if (big) 15f else 11f
            label.textAlign = Paint.Align.CENTER
            label.color = LABEL
            c.drawText(p.label, rect.centerX(), rect.top - 7f, label)
            lcd.textSize = if (big) 13f else 9f
            lcd.textAlign = Paint.Align.CENTER
            lcd.color = LCD
            c.drawText(p.text(v), rect.centerX(), rect.bottom + (if (big) 20f else 15f), lcd)
        }

        override fun down(x: Float, y: Float) { dragValue = p.norm(Wasp[p]) }
        override fun move(x: Float, y: Float, dx: Float, dy: Float) {
            dragValue = (dragValue + (dx - dy) / (if (big) 300f else 220f)).coerceIn(0f, 1f)
            val v = p.fromNorm(dragValue)
            if (v != Wasp[p]) Wasp[p] = v
        }
        override fun up(x: Float, y: Float, tap: Boolean) {
            val list = choices?.invoke() ?: return
            if (tap) host?.pickFromList(p.label, list, Wasp[p] - p.min) { Wasp[p] = p.min + it }
        }
        override fun doubleTap() { Wasp[p] = p.default }
    }

    private open inner class Button(
        rect: RectF, val text: () -> String, val pageOf: Int = -1,
        val lit: () -> Boolean = { false }, val onTap: () -> Unit, val onLong: (() -> Unit)? = null,
    ) : Control(rect) {
        override fun visible() = pageOf < 0 || page == pageOf
        override fun draw(c: Canvas) {
            val on = lit()
            paint.style = Paint.Style.FILL
            paint.color = if (pressed) AMBER_DIM else if (on) AMBER else PANEL
            c.drawRoundRect(rect, 7f, 7f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.2f
            paint.color = if (on) AMBER else LINE
            c.drawRoundRect(rect, 7f, 7f, paint)
            paint.style = Paint.Style.FILL
            label.textSize = 13f
            label.textAlign = Paint.Align.CENTER
            label.color = if (on) Color.BLACK else TEXT
            c.drawText(text(), rect.centerX(), rect.centerY() + 5f, label)
            label.color = LABEL
        }
        override fun down(x: Float, y: Float) { pressed = true }
        override fun up(x: Float, y: Float, tap: Boolean) { pressed = false; if (tap) onTap() }
        override fun longPress(): Boolean { val l = onLong ?: return false; pressed = false; l(); return true }
    }

    /** A labelled chip that cycles (or toggles) a parameter. */
    private inner class Chip(x: Float, y: Float, w: Float, val p: Wasp.P, pageOf: Int) :
        Button(RectF(x, y, x + w, y + 34f), { p.label + "  " + p.text(Wasp[p]) }, pageOf,
            { p.max - p.min == 1 && Wasp[p] == p.max },
            { Wasp[p] = if (Wasp[p] >= p.max) p.min else Wasp[p] + 1 })

    private val controls = mutableListOf<Control>()

    init {
        buildHeader()
        buildMain()
        buildEdit()
        buildSlots()
    }

    // ── header ───────────────────────────────────────────────────────────────
    private fun buildHeader() {
        controls += Button(RectF(12f, 10f, 96f, 46f), { "< 303" }, onTap = { host?.back() })
        controls += object : Button(RectF(212f, 10f, 276f, 46f), { "" }, lit = { running() },
            onTap = { NativeEngine.waspTransport(!running()) }) {
            override fun draw(c: Canvas) {
                super.draw(c)
                paint.color = if (running()) Color.BLACK else AMBER
                if (running()) {
                    c.drawRect(rect.centerX() - 8f, rect.centerY() - 8f, rect.centerX() + 8f, rect.centerY() + 8f, paint)
                } else {
                    val path = Path().apply {
                        moveTo(rect.centerX() - 7f, rect.centerY() - 10f)
                        lineTo(rect.centerX() + 10f, rect.centerY())
                        lineTo(rect.centerX() - 7f, rect.centerY() + 10f)
                        close()
                    }
                    c.drawPath(path, paint)
                }
            }
        }
        controls += Button(RectF(286f, 10f, 316f, 46f), { "<" }, onTap = { nudgeTempo(-1) })
        controls += object : Control(RectF(318f, 10f, 420f, 46f)) {
            override val wantsDrag = true
            private var acc = 0f
            override fun draw(c: Canvas) {
                lcd.textSize = 14f
                lcd.textAlign = Paint.Align.CENTER
                lcd.color = LCD
                c.drawText("${synth["seqTempo"].toInt()}", rect.centerX(), rect.centerY() + 2f, lcd)
                label.textSize = 9f
                label.textAlign = Paint.Align.CENTER
                c.drawText("BPM  (drag)", rect.centerX(), rect.bottom - 2f, label)
            }
            override fun down(x: Float, y: Float) { acc = 0f }
            override fun move(x: Float, y: Float, dx: Float, dy: Float) {
                acc += dx - dy
                while (abs(acc) >= 4f) { nudgeTempo(if (acc > 0) 1 else -1); acc -= if (acc > 0) 4f else -4f }
            }
        }
        controls += Button(RectF(422f, 10f, 452f, 46f), { ">" }, onTap = { nudgeTempo(1) })
        controls += Button(RectF(466f, 10f, 566f, 46f), { Wasp.MODE.text(Wasp[Wasp.MODE]) }, lit = { Wasp[Wasp.MODE] == 1 },
            onTap = { Wasp[Wasp.MODE] = 1 - Wasp[Wasp.MODE]; if (Wasp[Wasp.MODE] == 0) releaseKeyboard() })
        val tabs = listOf("MAIN", "EDIT", "SLOTS")
        tabs.forEachIndexed { i, t ->
            controls += Button(RectF(590f + i * 110f, 10f, 694f + i * 110f, 46f), { t }, lit = { page == i }, onTap = { page = i })
        }
    }

    private fun nudgeTempo(d: Int) {
        val p = Params["seqTempo"]
        synth.set(p, synth.get(p) + d)
    }

    // ── MAIN ─────────────────────────────────────────────────────────────────
    private fun buildMain() {
        controls += Knob(40f, 100f, 120f, Wasp.TYPE, big = true, pageOf = 0)
        controls += Knob(190f, 100f, 120f, Wasp.DENSITY, big = true, pageOf = 0)

        // GENERATE
        controls += object : Control(RectF(340f, 86f, 500f, 246f)) {
            override fun visible() = page == 0
            override fun draw(c: Canvas) {
                val cx = rect.centerX()
                val cy = rect.centerY()
                val r = rect.width() / 2f
                val hex = Path()
                for (i in 0 until 6) {
                    val a = Math.toRadians(60.0 * i - 90.0)
                    val px = cx + r * cos(a).toFloat()
                    val py = cy + r * sin(a).toFloat()
                    if (i == 0) hex.moveTo(px, py) else hex.lineTo(px, py)
                }
                hex.close()
                paint.style = Paint.Style.FILL
                paint.color = if (pressed) AMBER else 0xff2a2410.toInt()
                c.drawPath(hex, paint)
                c.save()
                c.clipPath(hex)
                paint.color = if (pressed) Color.BLACK else AMBER_DIM
                var y = rect.top + 20f
                while (y < rect.bottom) {   // stripes
                    c.drawRect(rect.left, y, rect.right, y + 9f, paint)
                    y += 26f
                }
                c.restore()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                paint.color = AMBER
                c.drawPath(hex, paint)
                paint.style = Paint.Style.FILL
                lcd.textSize = 15f
                lcd.textAlign = Paint.Align.CENTER
                lcd.color = if (pressed) Color.BLACK else AMBER
                c.drawText("GENERATE", cx, cy + 6f, lcd)
                lcd.color = LCD
            }
            override fun down(x: Float, y: Float) { pressed = true }
            override fun up(x: Float, y: Float, tap: Boolean) {
                pressed = false
                if (tap) { NativeEngine.waspGenerate(); performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
            }
        }

        controls += Knob(552f, 120f, 70f, Wasp.STEPS, pageOf = 0)
        controls += Knob(642f, 120f, 70f, Wasp.OFFSET, pageOf = 0)
        controls += Knob(732f, 120f, 70f, Wasp.ACCENT, pageOf = 0)
        controls += Knob(822f, 120f, 70f, Wasp.GATE, pageOf = 0)

        val noteNames = (0..11).map { Wasp.ROOT.text(it) }
        val row = listOf<Pair<Wasp.P, (() -> List<String>)?>>(
            Wasp.ROOT to { noteNames }, Wasp.SCALE to { Wasp.scaleNames }, Wasp.TRANSPOSE to null,
            Wasp.DIVISION to { Wasp.divisionNames }, Wasp.SWING to null, Wasp.JITTER to null,
            Wasp.RESET to null, Wasp.AUTOGEN to { (0..5).map { Wasp.AUTOGEN.text(it) } },
            Wasp.OCT_LOW to null, Wasp.OCT_HIGH to null,
        )
        row.forEachIndexed { i, (p, ch) ->
            controls += Knob(44f + i * 86f, 300f, 50f, p, pageOf = 0, choices = ch)
        }

        // the playing pattern
        controls += object : Control(RectF(40f, 404f, 600f, 470f)) {
            override fun visible() = page == 0
            override fun draw(c: Canvas) = drawPatternStrip(c, rect)
        }
        val chips = listOf(Wasp.DIRECTION, Wasp.SCALE_ON, Wasp.TIE_MODE, Wasp.ROOT_MIDI, Wasp.ARP_TRIGGER)
        chips.forEachIndexed { i, p -> controls += Chip(40f + i * 113f, 484f, 107f, p, 0) }

        controls += Keyboard(RectF(630f, 404f, 900f, 518f))
    }

    private fun drawPatternStrip(c: Canvas, r: RectF) {
        val len = rendered[16]
        val w = r.width() / 16f
        val playing = running()
        for (i in 0 until 16) {
            val cell = RectF(r.left + i * w + 1f, r.top, r.left + (i + 1) * w - 1f, r.bottom)
            val v = rendered[i]
            val active = v and (1 shl 16) != 0
            paint.style = Paint.Style.FILL
            paint.color = when {
                i >= len -> 0xff121314.toInt()
                playing && i == playState[1] -> AMBER
                active -> 0xff2c2e33.toInt()
                else -> 0xff1c1d20.toInt()
            }
            c.drawRoundRect(cell, 4f, 4f, paint)
            if (i < len && active) {
                val onPlayhead = playing && i == playState[1]
                lcd.textSize = 8f
                lcd.textAlign = Paint.Align.CENTER
                lcd.color = if (onPlayhead) Color.BLACK else LCD
                c.drawText(Wasp.noteName(v and 0xff), cell.centerX(), cell.top + 24f, lcd)
                if (v and (1 shl 18) != 0) {   // accent
                    paint.color = if (onPlayhead) Color.BLACK else AMBER
                    c.drawCircle(cell.centerX(), cell.top + 40f, 4f, paint)
                }
                if (v and (1 shl 17) != 0) {   // slide
                    paint.color = if (onPlayhead) Color.BLACK else BLUE
                    c.drawRect(cell.left + 4f, cell.bottom - 10f, cell.right + 2f, cell.bottom - 6f, paint)
                }
            }
        }
        lcd.color = LCD
    }

    /** One octave: sets the root (ALGO), or holds notes for the arp (ARP; tap again to release). */
    private inner class Keyboard(rect: RectF) : Control(rect) {
        private val whites = intArrayOf(0, 2, 4, 5, 7, 9, 11)
        private val blacks = intArrayOf(1, 3, -1, 6, 8, 10)
        override fun visible() = page == 0

        private fun keyRect(s: Int): RectF {
            val ww = rect.width() / 7f
            val wi = whites.indexOf(s)
            if (wi >= 0) return RectF(rect.left + wi * ww, rect.top, rect.left + (wi + 1) * ww, rect.bottom)
            val bi = blacks.indexOf(s)
            val cx = rect.left + (bi + 1) * ww
            return RectF(cx - ww * 0.33f, rect.top, cx + ww * 0.33f, rect.top + rect.height() * 0.6f)
        }

        private fun lit(s: Int): Boolean =
            if (Wasp[Wasp.MODE] == 1) keyboardHeld.any { it % 12 == s } else Wasp[Wasp.ROOT] == s

        override fun draw(c: Canvas) {
            paint.style = Paint.Style.FILL
            for (s in whites) {
                val k = keyRect(s)
                paint.color = if (lit(s)) AMBER else 0xffe6e6e6.toInt()
                c.drawRect(k.left + 1f, k.top, k.right - 1f, k.bottom, paint)
            }
            for (s in blacks) if (s >= 0) {
                paint.color = if (lit(s)) 0xff9a7a00.toInt() else 0xff101010.toInt()
                c.drawRect(keyRect(s), paint)
            }
            label.textSize = 10f
            label.textAlign = Paint.Align.LEFT
            label.color = LABEL
            c.drawText(if (Wasp[Wasp.MODE] == 1) "ARP NOTES (tap to hold / release)" else "ROOT", rect.left, rect.top - 5f, label)
        }

        override fun up(x: Float, y: Float, tap: Boolean) {
            if (!tap) return
            var s = -1
            for (b in blacks) if (b >= 0 && keyRect(b).contains(x, y)) s = b
            if (s < 0) for (w in whites) if (keyRect(w).contains(x, y)) s = w
            if (s < 0) return
            if (Wasp[Wasp.MODE] == 1) {
                val note = 48 + s
                if (keyboardHeld.remove(note)) NativeEngine.waspNote(note, false)
                else { keyboardHeld += note; NativeEngine.waspNote(note, true) }
            } else {
                Wasp[Wasp.ROOT] = s
            }
        }
    }

    private fun releaseKeyboard() {
        for (n in keyboardHeld) NativeEngine.waspNote(n, false)
        keyboardHeld.clear()
    }

    // ── EDIT ─────────────────────────────────────────────────────────────────
    private val layerNames = listOf("NOTE", "ACCENT", "GATE", "OCTAVE")
    private val layerMin = intArrayOf(0, 0, 0, -1)
    private val layerMax = intArrayOf(24, 2, 3, 2)
    private val rowNames = listOf(
        emptyList(), listOf("high", "low", "-"), listOf("long", "mid", "short", "rest"), listOf("+2", "+1", "0", "-1"),
    )

    private fun buildEdit() {
        for (i in 0 until 4) {
            controls += object : Control(RectF(40f + i * 150f, 62f, 182f + i * 150f, 98f)) {
                override fun visible() = page == 1
                private val dot get() = RectF(rect.right - 30f, rect.top, rect.right, rect.bottom)
                override fun draw(c: Canvas) {
                    val sel = layer == i
                    paint.style = Paint.Style.FILL
                    paint.color = if (sel) 0xff2f3036.toInt() else PANEL
                    c.drawRoundRect(rect, 7f, 7f, paint)
                    if (sel) { paint.color = AMBER; c.drawRect(rect.left + 8f, rect.bottom - 4f, rect.right - 8f, rect.bottom - 1f, paint) }
                    label.textSize = 13f
                    label.textAlign = Paint.Align.LEFT
                    label.color = if (sel) TEXT else LABEL
                    c.drawText(layerNames[i], rect.left + 12f, rect.centerY() + 5f, label)
                    // filled dot: Generate renews this layer; ring: locked
                    val locked = NativeEngine.waspLocked(i)
                    paint.color = AMBER
                    paint.style = if (locked) Paint.Style.STROKE else Paint.Style.FILL
                    paint.strokeWidth = 2f
                    c.drawCircle(dot.centerX(), dot.centerY(), 6f, paint)
                    paint.style = Paint.Style.FILL
                    label.color = LABEL
                }
                override fun up(x: Float, y: Float, tap: Boolean) {
                    if (!tap) return
                    if (dot.contains(x, y)) NativeEngine.waspSetLock(i, !NativeEngine.waspLocked(i)) else layer = i
                }
                override fun longPress(): Boolean { NativeEngine.waspSetLock(i, !NativeEngine.waspLocked(i)); return true }
            }
        }
        controls += object : Control(RectF(650f, 62f, 900f, 98f)) {
            override fun visible() = page == 1
            override fun draw(c: Canvas) {
                lcd.textSize = 9f
                lcd.textAlign = Paint.Align.RIGHT
                lcd.color = LCD
                val which = if (layer == Wasp.LAYER_NOTE || layer == Wasp.LAYER_OCTAVE) "TYPE ${Wasp[Wasp.TYPE]}" else "DENSITY ${Wasp[Wasp.DENSITY]}"
                c.drawText("EDITING $which", rect.right, rect.centerY() - 2f, lcd)
                label.textSize = 10f
                label.textAlign = Paint.Align.RIGHT
                c.drawText("dot = lock / unlock for GENERATE", rect.right, rect.bottom - 2f, label)
            }
        }
        controls += Grid(RectF(70f, 108f, 900f, 496f))
    }

    private inner class Grid(rect: RectF) : Control(rect) {
        override val wantsDrag = true
        override fun visible() = page == 1
        private val colW get() = rect.width() / 16f
        private fun rows() = layerMax[layer] - layerMin[layer] + 1
        private fun rowH() = rect.height() / rows()
        private fun valueAt(y: Float) = layerMax[layer] - ((y - rect.top) / rowH()).toInt().coerceIn(0, rows() - 1)
        private fun stepAt(x: Float) = ((x - rect.left) / colW).toInt().coerceIn(0, 15)
        private var lastStep = -1

        override fun draw(c: Canvas) {
            val rows = rows()
            val rh = rowH()
            val steps = Wasp[Wasp.STEPS]
            val offset = Wasp[Wasp.OFFSET]
            val scaleMask = scaleMask()
            paint.style = Paint.Style.FILL
            for (r in 0 until rows) {
                val v = layerMax[layer] - r
                val inScale = layer == Wasp.LAYER_NOTE && scaleMask != 0 && (scaleMask shr ((v + Wasp[Wasp.ROOT]) % 12)) and 1 == 1
                paint.color = if (inScale) 0xff26282d.toInt() else 0xff1b1c1f.toInt()
                c.drawRect(rect.left, rect.top + r * rh, rect.right, rect.top + (r + 1) * rh - 0.5f, paint)
                if (layer == Wasp.LAYER_NOTE && v % 12 == 0 || layer != Wasp.LAYER_NOTE) {
                    label.textSize = if (layer == Wasp.LAYER_NOTE) 9f else 11f
                    label.textAlign = Paint.Align.RIGHT
                    label.color = LABEL
                    val name = if (layer == Wasp.LAYER_NOTE) "+$v" else rowNames[layer][r]
                    c.drawText(name, rect.left - 6f, rect.top + r * rh + rh / 2f + 4f, label)
                }
            }
            val playSrc = if (running() && playState[1] >= 0) (playState[1] + offset) % 16 else -1
            for (s in 0 until 16) {
                val x0 = rect.left + s * colW
                val inWindow = ((s - offset + 16) % 16) < steps
                if (s % 4 == 0) { paint.color = LINE; c.drawRect(x0, rect.top, x0 + 1f, rect.bottom, paint) }
                if (!inWindow) { paint.color = 0x99000000.toInt(); c.drawRect(x0, rect.top, x0 + colW, rect.bottom, paint) }
                if (s == playSrc) { paint.color = 0x33e8b800; c.drawRect(x0, rect.top, x0 + colW, rect.bottom, paint) }
                val v = NativeEngine.waspStep(layer, s)
                val r = layerMax[layer] - v
                val gateRest = layer == Wasp.LAYER_GATE && v == 0
                paint.color = if (gateRest) 0xff3a3c42.toInt() else if (inWindow) AMBER else AMBER_DIM
                val cell = RectF(x0 + 3f, rect.top + r * rh + 2f, x0 + colW - 3f, rect.top + (r + 1) * rh - 2f)
                if (layer == Wasp.LAYER_GATE && v > 0) cell.right = x0 + 3f + (colW - 6f) * (0.35f + 0.3f * (v - 1)).coerceAtMost(1f)
                c.drawRoundRect(cell, 4f, 4f, paint)
            }
            // what plays, under each column
            val len = rendered[16]
            lcd.textSize = 7f
            lcd.textAlign = Paint.Align.CENTER
            lcd.color = LCD
            for (i in 0 until len) {
                val v = rendered[i]
                if (v and (1 shl 16) == 0) continue
                val src = (i + offset) % 16
                c.drawText(Wasp.noteName(v and 0xff), rect.left + src * colW + colW / 2f, rect.bottom + 14f, lcd)
            }
        }

        private fun paintAt(x: Float, y: Float, force: Boolean) {
            if (!rect.contains(x, y) && !force) return
            val s = stepAt(x)
            val v = valueAt(y)
            if (force || s != lastStep || NativeEngine.waspStep(layer, s) != v) {
                NativeEngine.waspSetStep(layer, s, v)
                lastStep = s
            }
        }
        override fun down(x: Float, y: Float) { lastStep = -1; paintAt(x, y, false) }
        override fun move(x: Float, y: Float, dx: Float, dy: Float) { paintAt(x, y, false) }
    }

    private fun scaleMask(): Int {
        if (Wasp[Wasp.MODE] == 1 || Wasp[Wasp.SCALE_ON] == 0) return 0
        return SCALE_MASKS.getOrElse(Wasp[Wasp.SCALE]) { 0xFFF }
    }

    // ── SLOTS ────────────────────────────────────────────────────────────────
    private fun buildSlots() {
        for (b in 0 until 8) {
            controls += Button(RectF(40f + b * 62f, 62f, 96f + b * 62f, 94f), { ('A' + b).toString() }, 2,
                lit = { bank == b }, onTap = { bank = b })
        }
        controls += object : Control(RectF(560f, 62f, 900f, 94f)) {
            override fun visible() = page == 2
            override fun draw(c: Canvas) {
                label.textSize = 10f
                label.textAlign = Paint.Align.RIGHT
                label.color = LABEL
                c.drawText("tap: recall (empty: store here)   hold: store / copy / paste / clear", rect.right, rect.centerY() + 4f, label)
            }
        }
        for (i in 0 until 16) {
            val col = i % 8
            val row = i / 8
            controls += object : Control(RectF(40f + col * 108f, 104f + row * 60f, 140f + col * 108f, 156f + row * 60f)) {
                override fun visible() = page == 2
                private val slot get() = bank * 16 + i
                override fun draw(c: Canvas) {
                    val full = NativeEngine.waspSlotFull(slot)
                    val current = playState[3] == slot
                    paint.style = Paint.Style.FILL
                    paint.color = if (current) AMBER else if (full) 0xff5a4c1c.toInt() else PANEL
                    c.drawRoundRect(rect, 7f, 7f, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = if (slot == selectedSlot) 2.5f else 1f
                    paint.color = if (slot == selectedSlot) TEXT else LINE
                    c.drawRoundRect(rect, 7f, 7f, paint)
                    paint.style = Paint.Style.FILL
                    label.textSize = 15f
                    label.textAlign = Paint.Align.CENTER
                    label.color = if (current) Color.BLACK else if (full) TEXT else LABEL
                    c.drawText(Wasp.slotName(slot), rect.centerX(), rect.centerY() + 5f, label)
                    label.color = LABEL
                }
                override fun up(x: Float, y: Float, tap: Boolean) {
                    if (!tap) return
                    selectedSlot = slot
                    NativeEngine.waspSlotOp(if (NativeEngine.waspSlotFull(slot)) Wasp.SLOT_RECALL else Wasp.SLOT_STORE, slot)
                }
                override fun longPress(): Boolean { selectedSlot = slot; host?.showSlotMenu(slot); return true }
            }
        }

        // the chain
        controls += object : Control(RectF(40f, 232f, 140f, 266f)) {
            override fun visible() = page == 2
            override fun draw(c: Canvas) {
                label.textSize = 16f
                label.textAlign = Paint.Align.LEFT
                label.color = TEXT
                c.drawText("CHAIN", rect.left, rect.centerY() + 6f, label)
                label.color = LABEL
            }
        }
        controls += Button(RectF(140f, 232f, 280f, 266f), { if (playState[4] == 1) "STOP CHAIN" else "PLAY CHAIN" }, 2,
            lit = { playState[4] == 1 }, onTap = { NativeEngine.waspChainPlay(playState[4] != 1) })
        controls += Chip(290f, 232f, 170f, Wasp.CHAIN_ADVANCE, 2)
        controls += Button(RectF(470f, 232f, 610f, 266f), { "+ ADD ${Wasp.slotName(selectedSlot)}" }, 2, onTap = {
            val chain = NativeEngine.waspChain().toMutableList()
            if (chain.size < CHAIN_CELLS) { chain += selectedSlot; NativeEngine.waspSetChain(chain.toIntArray()) }
        })
        controls += Button(RectF(620f, 232f, 720f, 266f), { "CLEAR" }, 2, onTap = {
            NativeEngine.waspChainPlay(false)
            NativeEngine.waspSetChain(IntArray(0))
        })
        for (i in 0 until CHAIN_CELLS) {
            val col = i % 8
            val row = i / 8
            controls += object : Control(RectF(40f + col * 108f, 278f + row * 62f, 140f + col * 108f, 330f + row * 62f)) {
                override fun visible() = page == 2
                override fun draw(c: Canvas) {
                    val chain = chainCache
                    val e = chain.getOrNull(i)
                    val playingHere = playState[4] == 1 && playState[5] == i
                    paint.style = Paint.Style.FILL
                    paint.color = when {
                        playingHere -> AMBER
                        e != null && e >= 0 -> 0xff3b3420.toInt()
                        else -> 0xff1b1c1f.toInt()
                    }
                    c.drawRoundRect(rect, 7f, 7f, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1f
                    paint.color = LINE
                    c.drawRoundRect(rect, 7f, 7f, paint)
                    paint.style = Paint.Style.FILL
                    label.textSize = 14f
                    label.textAlign = Paint.Align.CENTER
                    label.color = if (playingHere) Color.BLACK else if (e != null && e >= 0) TEXT else 0xff4a4d54.toInt()
                    c.drawText(if (e != null && e >= 0) Wasp.slotName(e) else if (e != null) "-" else "${i + 1}", rect.centerX(), rect.centerY() + 5f, label)
                    label.color = LABEL
                }
                override fun up(x: Float, y: Float, tap: Boolean) {
                    if (!tap) return
                    val chain = NativeEngine.waspChain().toMutableList()
                    while (chain.size <= i) chain += -1
                    chain[i] = selectedSlot
                    NativeEngine.waspSetChain(chain.toIntArray())
                }
                override fun longPress(): Boolean {
                    val chain = NativeEngine.waspChain().toMutableList()
                    if (i < chain.size) {
                        chain.removeAt(i)
                        NativeEngine.waspSetChain(chain.toIntArray())
                    }
                    return true
                }
            }
        }
    }

    private var chainCache = IntArray(0)

    // ── drawing and touch ────────────────────────────────────────────────────
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        scale = min(w / W, h / H)
        offX = (w - W * scale) / 2f
        offY = (h - H * scale) / 2f
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xff0b0b0c.toInt())
        canvas.save()
        canvas.translate(offX, offY)
        canvas.scale(scale, scale)
        paint.style = Paint.Style.FILL
        paint.color = BG
        canvas.drawRect(0f, 0f, W, H, paint)
        // header band with stripes behind the title
        paint.color = 0xff0f0f10.toInt()
        canvas.drawRect(0f, 0f, W, 56f, paint)
        paint.color = AMBER
        for (i in 0 until 4) canvas.drawRect(104f + i * 9f, 14f, 108f + i * 9f, 42f, paint)
        lcd.textSize = 18f
        lcd.textAlign = Paint.Align.LEFT
        lcd.color = AMBER
        canvas.drawText("WASP", 140f, 37f, lcd)
        lcd.color = LCD
        paint.color = LINE
        canvas.drawRect(0f, 56f, W, 57f, paint)

        if (page == 2) chainCache = NativeEngine.waspChain()
        for (ctl in controls) if (ctl.visible()) ctl.draw(canvas)
        canvas.restore()
    }

    private class Touch(val control: Any, var lastX: Float, var lastY: Float, val downX: Float, val downY: Float, val downTime: Long) {
        var moved = false
        var longFired = false
    }

    private val touches = HashMap<Int, Touch>()
    private var lastTapControl: Any? = null
    private var lastTapTime = 0L

    private val longPressCheck = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            for ((_, t) in touches) {
                if (!t.moved && !t.longFired && now - t.downTime >= 450L) {
                    t.longFired = true
                    if ((t.control as Control).longPress()) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    invalidate()
                }
            }
            if (touches.isNotEmpty()) postDelayed(this, 50)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        fun vx(i: Int) = (event.getX(i) - offX) / scale
        fun vy(i: Int) = (event.getY(i) - offY) / scale
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                val x = vx(i)
                val y = vy(i)
                val ctl = controls.lastOrNull { it.hit(x, y) }
                if (ctl != null) {
                    touches[event.getPointerId(i)] = Touch(ctl, x, y, x, y, SystemClock.uptimeMillis())
                    ctl.down(x, y)
                    removeCallbacks(longPressCheck)
                    postDelayed(longPressCheck, 50)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val t = touches[event.getPointerId(i)] ?: continue
                    val x = vx(i)
                    val y = vy(i)
                    val ctl = t.control as Control
                    if (!t.moved && (abs(x - t.downX) > 4f || abs(y - t.downY) > 4f)) t.moved = true
                    if (t.moved && !t.longFired && ctl.wantsDrag) ctl.move(x, y, x - t.lastX, y - t.lastY)
                    t.lastX = x
                    t.lastY = y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val i = event.actionIndex
                val t = touches.remove(event.getPointerId(i))
                if (t != null) {
                    val ctl = t.control as Control
                    val tap = !t.moved && !t.longFired && event.actionMasked != MotionEvent.ACTION_CANCEL
                    ctl.up(vx(i), vy(i), tap)
                    ctl.pressed = false
                    if (tap) {
                        val now = SystemClock.uptimeMillis()
                        if (lastTapControl === ctl && now - lastTapTime < 300L) { ctl.doubleTap(); lastTapControl = null }
                        else { lastTapControl = ctl; lastTapTime = now }
                    }
                }
            }
        }
        refresh()
        invalidate()
        return true
    }

    companion object {
        private const val CHAIN_CELLS = 32
        /** As kScales in Wasp.cpp. */
        private val SCALE_MASKS = intArrayOf(
            0xFFF, 0xAB5, 0x5AD, 0x9AD, 0xAAD, 0x6AD, 0x5AB, 0xAD5, 0x6B5, 0x56B, 0x4A9, 0x295,
            0x4E9, 0x555, 0x6DB, 0xB6D, 0x5B3, 0x9CD, 0x9B3, 0x1A3, 0x18D, 0x48B,
        )
    }
}
