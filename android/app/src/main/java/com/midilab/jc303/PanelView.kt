// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The JC303 panel, laid out at the desktop editor's coordinates (930 x 540, from
 * src/gui/midilabv2/Gui.cpp setControlsLayout) and scaled to fit the screen in landscape.
 *
 * Touch equivalents of the desktop's mouse gestures:
 *   drag a knob (up/right = more), double-tap resets it to its default;
 *   long-press = the desktop's Shift-click (reverse step, mute, hammer, reverse play, mod knob assign),
 *   long-press a step LED = right-click (pattern length), long-press TUNING = its right-click menu,
 *   long-press gen = Shift / Alt gen; long-press DRIVE = pick / import an overdrive model; swipe up/down on the keyboard = mouse wheel (octave).
 */
@SuppressLint("ViewConstructor")
class PanelView(context: Context, private val synth: Synth, private val menu: Menu, private val gui: GuiAssets) : View(context) {

    interface Host {
        fun showTuningMenu()
        fun showGenerateMenu()
        fun showOverdriveMenu()
        fun showWasp()
    }

    var host: Host? = null

    private val seqState = IntArray(NativeEngine.SEQ_STATE_SIZE)
    var selectedStep = 0
        private set

    // ── layout (desktop coordinates) ─────────────────────────────────────────
    private val W = 930f
    private val H = 540f
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f

    private val controls = mutableListOf<Control>()

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(28, 28, 28); typeface = Typeface.SANS_SERIF }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val lcdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff9bea81.toInt(); typeface = gui.lcdFont }
    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = gui.lcdFont; textAlign = Paint.Align.CENTER }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        buildControls()
        isHapticFeedbackEnabled = true
    }

    // ── controls ─────────────────────────────────────────────────────────────
    private abstract inner class Control(val rect: RectF) {
        open fun hit(x: Float, y: Float) = rect.contains(x, y)
        abstract fun draw(c: Canvas)
        open fun down(x: Float, y: Float) {}
        open fun move(x: Float, y: Float, dx: Float, dy: Float) {}
        open fun up(x: Float, y: Float, tap: Boolean) {}
        open fun longPress(): Boolean = false
        open fun doubleTap() {}
        open val wantsDrag = false
    }

    /** A rotary knob drawn from a filmstrip (KnobLookAndFeel / ModKnobLookAndFeel). */
    private open inner class Knob(
        x: Float, y: Float, size: Float,
        val frames: List<Bitmap>,
        val label: String?,
        val labelBelow: Boolean,
        val labelSize: Float,
        val paramId: () -> String?,
    ) : Control(RectF(x, y, x + size, y + size)) {
        override val wantsDrag = true
        open fun enabled() = true
        open fun labelText(): String? = label
        open fun value(): Float = paramId()?.let { Params.find(it) }?.let { it.toNormalised(synth.get(it)) } ?: 0f
        open fun setValue(n: Float) {
            if (!enabled()) return
            paramId()?.let { Params.find(it) }?.let { synth.setNormalised(it, n) }
        }
        private var dragValue = 0f

        override fun draw(c: Canvas) {
            val n = value().coerceIn(0f, 1f)
            val idx = ceil(n * (frames.size - 1)).toInt().coerceIn(0, frames.size - 1)
            bitmapPaint.alpha = if (enabled()) 255 else 89
            c.drawBitmap(frames[idx], null, RectF(rect.left - 1f, rect.top, rect.right - 1f, rect.bottom), bitmapPaint)
            bitmapPaint.alpha = 255
            labelText()?.takeIf { it.isNotEmpty() }?.let { text ->
                labelPaint.textSize = labelSize
                labelPaint.textAlign = Paint.Align.CENTER
                labelPaint.alpha = if (enabled()) 255 else 102
                val fm = labelPaint.fontMetrics
                val fontH = fm.descent - fm.ascent
                val top = if (labelBelow) rect.bottom + 6f else rect.top - fontH + 2f
                c.drawText(text, rect.centerX(), top - fm.ascent, labelPaint)
                labelPaint.alpha = 255
            }
        }

        override fun down(x: Float, y: Float) { dragValue = value() }

        override fun move(x: Float, y: Float, dx: Float, dy: Float) {
            // RotaryHorizontalVerticalDrag: up or right turns it up, 250 px for the full sweep
            dragValue = (dragValue + (dx - dy) / 250f).coerceIn(0f, 1f)
            setValue(dragValue)
        }

        override fun doubleTap() {
            paramId()?.let { Params.find(it) }?.let { if (enabled()) synth.set(it, it.default) }
        }
    }

    /** The image switch (switch.png): the MOD and OVERDRIVE on/off switches and the step note toggles. */
    private inner class ParamSwitch(x: Float, y: Float, w: Float, h: Float, val paramId: String) :
        Control(RectF(x, y, x + w, y + h)) {
        override fun draw(c: Canvas) {
            val on = synth[paramId] > 0.5f
            c.drawBitmap(gui.switchFrames[if (on) 1 else 0], null, rect, bitmapPaint)
        }
        override fun up(x: Float, y: Float, tap: Boolean) {
            if (tap) synth.set(paramId, if (synth[paramId] > 0.5f) 0f else 1f)
        }
    }

    /** SequencerStepSelector with a label: the LCD menu buttons. */
    private inner class MenuButton(x: Float, y: Float, w: Float, h: Float, val text: String,
                                   val lit: () -> Boolean, val onPress: () -> Unit) : Control(RectF(x, y, x + w, y + h)) {
        var pressed = false
        override fun draw(c: Canvas) {
            val state = if (pressed || lit()) 1 else 0
            c.drawBitmap(gui.stepSelector[state], null, RectF(rect.left, rect.top, rect.right, rect.bottom - 16f), bitmapPaint)
            labelPaint.textSize = 12f
            labelPaint.textAlign = Paint.Align.CENTER
            c.drawText(text, rect.centerX(), rect.bottom - 3f, labelPaint)
        }
        override fun down(x: Float, y: Float) {
            pressed = true
            onPress()
        }
        override fun up(x: Float, y: Float, tap: Boolean) { pressed = false }
    }

    private fun buildControls() {
        val medium = 60f
        val small = 30f

        // main knobs (row 1)
        val main = listOf(
            Triple("tuning", "TUNING", 45f), Triple("waveform", "WAVEFORM", 156f), Triple("cutoff", "CUTOFF FREQ", 267f),
            Triple("resonance", "RESONANCE", 378f), Triple("envmod", "ENVMOD", 489f), Triple("decay", "DECAY", 600f),
            Triple("accent", "ACCENT", 722f), Triple("volume", "VOLUME", 840f),
        )
        for ((id, label, x) in main) {
            if (id == "tuning") {
                controls += object : Knob(x, 80f, medium, gui.knobLarge, label, true, 16f, { id }) {
                    override fun longPress(): Boolean { host?.showTuningMenu(); return true }
                    override fun draw(c: Canvas) {
                        super.draw(c)
                        synth.tuningName?.let { name ->
                            labelPaint.textSize = 11f
                            labelPaint.textAlign = Paint.Align.CENTER
                            labelPaint.alpha = 191
                            c.drawText(name, rect.centerX(), rect.bottom + 24f + 11f, labelPaint)
                            labelPaint.alpha = 255
                        }
                    }
                }
            } else {
                controls += Knob(x, 80f, medium, gui.knobLarge, label, true, 16f) { id }
            }
        }

        // to the WASP sequencer (the strip beside the logo is free on the desktop panel)
        controls += object : Control(RectF(770f, 30f, 900f, 62f)) {
            var pressed = false
            override fun draw(c: Canvas) {
                fillPaint.style = Paint.Style.FILL
                fillPaint.color = if (pressed) 0xff3a3a1a.toInt() else 0xff1c1c1c.toInt()
                c.drawRoundRect(rect, 6f, 6f, fillPaint)
                fillPaint.color = 0xffe8b800.toInt()
                for (i in 0 until 5) {       // wasp stripes
                    val x = rect.left + 8f + i * 7f
                    c.drawRect(x, rect.top + 6f, x + 3.5f, rect.bottom - 6f, fillPaint)
                }
                lcdPaint.textSize = 12f
                lcdPaint.textAlign = Paint.Align.LEFT
                lcdPaint.color = 0xffe8b800.toInt()
                c.drawText("WASP >", rect.left + 48f, rect.centerY() + 6f, lcdPaint)
                lcdPaint.color = 0xff9bea81.toInt()
            }
            override fun down(x: Float, y: Float) { pressed = true }
            override fun up(x: Float, y: Float, tap: Boolean) { pressed = false; if (tap) host?.showWasp() }
        }

        // LCD menu
        controls += object : Control(RectF(60f, 210f, 320f, 340f)) {
            override fun draw(c: Canvas) = drawLcd(c, rect)
            override fun up(x: Float, y: Float, tap: Boolean) { if (tap && y > rect.top + 30f) menu.activate() }
        }

        // menu buttons: PST OVD MOD SEQ << >>, then - + centred on the menu knob
        val bw = 45f
        val bh = (45 * 34 / 62 + 16).toFloat()
        val navY = 285f
        val pagesLabels = listOf("PST", "OVD", "MOD", "SEQ")
        for (k in 0 until 4) {
            controls += MenuButton(50f + k * (bw + 2), navY, bw, bh, pagesLabels[k], { menu.currentPage == k }) { menu.selectPage(k) }
        }
        controls += MenuButton(50f + 4 * (bw + 2), navY, bw, bh, "<<", { false }) { menu.indexStep(-1) }
        controls += MenuButton(50f + 5 * (bw + 2), navY, bw, bh, ">>", { false }) { menu.indexStep(1) }
        val pairX = 376f + medium / 2 - bw - 1
        controls += MenuButton(pairX, navY, bw, bh, "-", { false }) { menu.valueStep(-1) }
        controls += MenuButton(pairX + bw + 2, navY, bw, bh, "+", { false }) { menu.valueStep(1) }

        // menu knob: sweeps the selected row
        controls += object : Knob(376f, 205f, medium, gui.knobLarge, null, true, 16f, { null }) {
            override fun value() = menu.knobValue()
            override fun setValue(n: Float) = menu.setKnobValue(n)
            override fun doubleTap() {}
        }

        // the two assignable mod knobs
        for (k in 0..1) {
            controls += object : Knob(if (k == 0) 487f else 608f, 205f, medium, gui.knobLarge, null, true, 16f, { synth.modKnobs[k] }) {
                override fun enabled() = menu.isParamEnabled(synth.modKnobs[k])
                override fun labelText() = menu.assignableLabel(synth.modKnobs[k])
                override fun longPress(): Boolean {
                    // the desktop's shift-click: grab the MOD page's selected row
                    val id = menu.assignableCurrentItem() ?: return false
                    if (synth.modKnobs[1 - k] == id) return false
                    synth.setModKnob(k, id)
                    return true
                }
            }
        }
        controls += ParamSwitch(563f, 220f, 30f, 30f, "switchModState")

        // overdrive
        controls += object : Knob(718f, 205f, medium, gui.knobLarge, "DRIVE", true, 16f, { "overdriveLevel" }) {
            override fun longPress(): Boolean { host?.showOverdriveMenu(); return true }
        }
        controls += Knob(838f, 205f, medium, gui.knobLarge, "DRY/WET", true, 16f) { "overdriveDryWet" }
        controls += ParamSwitch(794f, 220f, 30f, 30f, "switchOverdriveState")

        // generative knobs
        val gen = listOf("seqGenerativeFill" to "FILL", "seqGenerativeAccentProbability" to "ACC",
            "seqGenerativeSlideProbability" to "SLIDE", "seqGenerativeTieProbability" to "TIE",
            "numberOfTones" to "TONES", "lowerNote" to "LOW", "rangeNote" to "RANGE")
        gen.forEachIndexed { i, (id, label) ->
            controls += Knob(89f + i * 40f, 360f, small, gui.knobMod, label, false, 12f) { id }
        }

        // sequencer buttons
        val square = 55f * (48f / 78f)
        controls += SeqButton(45f, 358f, square, square, gui.seqButton2, "gen", labelLeft = true,
            onTap = { NativeEngine.seqCommand(NativeEngine.CMD_GENERATE) }, onLong = { host?.showGenerateMenu() })
        controls += PlayButton(470f, 350f, 55f, 50f)
        controls += SeqButton(535f, 350f, square, square, gui.seqButton2, "CLEAR",
            onTap = { NativeEngine.seqCommand(NativeEngine.CMD_CLEAR) })
        controls += SeqButton(578f, 350f, square, square, gui.seqButton2, "REC", lit = { recOn() },
            onTap = { NativeEngine.setRecState(!recOn(), selectedStep) })
        controls += SeqButton(621f, 350f, square, square, gui.seqButton2, "REST", onTap = { restPressed() })

        controls += Keyboard(672f, 335f, 210f, 66f)

        for (i in 0 until 16) controls += StepColumn(i)
    }

    // ── sequencer state helpers ──────────────────────────────────────────────
    private fun step(i: Int) = seqState[i]
    private fun stepNote(i: Int) = step(i) and 0xff
    private fun stepOn(i: Int) = step(i) and (1 shl 8) == 0
    private fun accentOn(i: Int) = step(i) and (1 shl 9) != 0
    private fun slideOn(i: Int) = step(i) and (1 shl 10) != 0
    private fun tieOn(i: Int) = step(i) and (1 shl 11) != 0
    private fun muteOn(i: Int) = step(i) and (1 shl 12) != 0
    private fun hammerOn(i: Int) = step(i) and (1 shl 13) != 0
    private fun reverseOn(i: Int) = step(i) and (1 shl 14) != 0
    private fun length() = seqState[NativeEngine.STATE_LENGTH].coerceIn(1, 16)
    private fun flags() = seqState[NativeEngine.STATE_FLAGS]
    private fun running() = flags() and 1 != 0
    private fun recOn() = flags() and 2 != 0
    private fun reversePlay() = flags() and 4 != 0
    private fun clockAlive() = flags() and 8 != 0
    private fun internalSync() = synth["seqSyncMode"] < 0.5f

    fun refreshSeqState() {
        NativeEngine.getSeqState(seqState)
        val len = length()
        selectedStep = ((selectedStep % len) + len) % len
        if (recOn()) selectedStep = seqState[NativeEngine.STATE_REC_STEP].coerceIn(0, 15)
    }

    private fun selectStep(step: Int) {
        val len = length()
        selectedStep = if (step < len) step else len - 1
        if (recOn()) NativeEngine.setRecStep(selectedStep)
    }

    private fun restPressed() {
        if (recOn()) {
            NativeEngine.recRest()
        } else {
            NativeEngine.setStepFlag(selectedStep, NativeEngine.FLAG_REST, true)
            selectedStep = (selectedStep + 1) % length()
        }
    }

    /** SwitchStepSeqButton: gen / CLEAR / REC / REST (sequencer-button2, stretched square). */
    private inner class SeqButton(
        x: Float, y: Float, w: Float, h: Float,
        val frames: List<Bitmap>, val label: String,
        val labelLeft: Boolean = false,
        val lit: () -> Boolean = { false },
        val onTap: () -> Unit, val onLong: (() -> Unit)? = null,
    ) : Control(RectF(x, y, x + w, y + h)) {
        var pressed = false
        override fun draw(c: Canvas) {
            c.drawBitmap(frames[if (pressed || lit()) 1 else 0], null, rect, bitmapPaint)
            labelPaint.textSize = 12f
            if (labelLeft) {
                labelPaint.textAlign = Paint.Align.RIGHT
                c.drawText(label, rect.left - 8f, rect.centerY() + 4f, labelPaint)
            } else {
                labelPaint.textAlign = Paint.Align.CENTER
                c.drawText(label, rect.centerX(), 350f + 55f * 48f / 78f + 6f + 12f, labelPaint)
            }
        }
        override fun down(x: Float, y: Float) { pressed = true }
        override fun up(x: Float, y: Float, tap: Boolean) {
            pressed = false
            if (tap) onTap()
        }
        override fun longPress(): Boolean {
            val l = onLong ?: return false
            pressed = false
            l()
            return true
        }
    }

    /** PLAY/STOP: sequencer-button1 drawn at its artwork's aspect; red while playing. */
    private inner class PlayButton(x: Float, y: Float, w: Float, h: Float) : Control(RectF(x, y, x + w, y + h)) {
        override fun draw(c: Canvas) {
            val faceH = min(gui.seqButton1[0].height * (rect.width() / gui.seqButton1[0].width), rect.height())
            val dst = RectF(rect.left, rect.top, rect.right, rect.top + faceH)
            val bmp = when {
                running() && reversePlay() -> gui.seqButton1Red
                running() -> gui.seqButton1[1]
                else -> gui.seqButton1[0]
            }
            c.drawBitmap(bmp, null, dst, bitmapPaint)
            labelPaint.textSize = 12f
            labelPaint.textAlign = Paint.Align.CENTER
            c.drawText("PLAY/STOP", rect.centerX(), 350f + 55f * 48f / 78f + 6f + 12f, labelPaint)
        }
        override fun up(x: Float, y: Float, tap: Boolean) {
            if (!tap) return
            if (running()) {
                NativeEngine.seqCommand(NativeEngine.CMD_STOP)
            } else if (internalSync() || clockAlive()) {
                NativeEngine.setReversePlayback(false)
                NativeEngine.seqCommand(NativeEngine.CMD_PLAY)
            }
        }
        override fun longPress(): Boolean {
            // shift-click: start in reverse, or flip the direction while running
            if (running()) {
                NativeEngine.setReversePlayback(!reversePlay())
            } else if (internalSync() || clockAlive()) {
                NativeEngine.setReversePlayback(true)
                NativeEngine.seqCommand(NativeEngine.CMD_PLAY)
            }
            return true
        }
    }

    /** One octave keyboard (SeqKeyboard): sets the selected step's note; in REC it records. */
    private inner class Keyboard(x: Float, y: Float, w: Float, h: Float) : Control(RectF(x, y, x + w, y + h)) {
        var startNote = 36
        private var swipe = 0f
        private var swiped = false
        private val whiteIdx = intArrayOf(0, 2, 4, 5, 7, 9, 11)
        private val blackIdx = intArrayOf(1, 3, -1, 6, 8, 10)
        override val wantsDrag = true

        fun shownNote(): Int {
            val raw = stepNote(selectedStep)
            return if (stepOn(selectedStep)) {
                startNote = ((raw / 12) * 12).coerceIn(24, 108)
                raw
            } else startNote + raw % 12
        }

        private fun keyRect(semitone: Int): RectF {
            val ww = rect.width() / 7f
            val wi = whiteIdx.indexOf(semitone)
            if (wi >= 0) return RectF(rect.left + wi * ww, rect.top, rect.left + (wi + 1) * ww, rect.bottom)
            val bi = blackIdx.indexOf(semitone)
            val cx = rect.left + (bi + 1) * ww
            val bw = ww * 0.7f
            return RectF(cx - bw / 2, rect.top, cx + bw / 2, rect.top + rect.height() * 0.6f)
        }

        override fun draw(c: Canvas) {
            val shown = shownNote()
            val hl = shown - startNote
            fillPaint.style = Paint.Style.FILL
            for (s in whiteIdx) {
                val r = keyRect(s)
                fillPaint.color = if (s == hl) 0xffc8c400.toInt() else Color.WHITE
                c.drawRect(r, fillPaint)
                fillPaint.color = Color.argb(90, 0, 0, 0)
                c.drawRect(r.right - 0.6f, r.top, r.right, r.bottom, fillPaint)
            }
            for (s in blackIdx) {
                if (s < 0) continue
                val r = keyRect(s)
                fillPaint.color = if (s == hl) 0xff8a8600.toInt() else Color.BLACK
                c.drawRect(r, fillPaint)
            }
            // octave name on the C key, DAW numbering (C3 = MIDI 60, step notes start at C0)
            labelPaint.textSize = 9f
            labelPaint.textAlign = Paint.Align.CENTER
            val c0 = keyRect(0)
            c.drawText(noteName(startNote), c0.centerX(), rect.bottom - 4f, labelPaint)
            fillPaint.color = Color.argb(120, 0, 0, 0)
            fillPaint.style = Paint.Style.STROKE
            fillPaint.strokeWidth = 1f
            c.drawRect(rect, fillPaint)
            fillPaint.style = Paint.Style.FILL
        }

        override fun down(x: Float, y: Float) { swipe = 0f; swiped = false }

        override fun move(x: Float, y: Float, dx: Float, dy: Float) {
            swipe += dy
            if (abs(swipe) > 22f) {
                // like the mouse wheel: transpose the selected step by an octave
                val dir = if (swipe < 0) 12 else -12
                swipe = 0f
                swiped = true
                val note = stepNote(selectedStep)
                val floor = min(24, note)
                NativeEngine.setStepNote(selectedStep, (note + dir).coerceIn(floor, 127))
                NativeEngine.getSeqState(seqState)
            }
        }

        override fun up(x: Float, y: Float, tap: Boolean) {
            if (swiped || !rect.contains(x, y)) return
            var semitone = -1
            for (s in blackIdx) if (s >= 0 && keyRect(s).contains(x, y)) semitone = s
            if (semitone < 0) for (s in whiteIdx) if (keyRect(s).contains(x, y)) semitone = s
            if (semitone < 0) return
            val note = startNote + semitone
            if (recOn()) NativeEngine.recNoteKeepFlags(note) else NativeEngine.setStepNote(selectedStep, note)
            NativeEngine.getSeqState(seqState)
        }
    }

    /** One sequencer column: LED (select / length), note toggle, accent and slide micro toggles. */
    private inner class StepColumn(val i: Int) : Control(RectF()) {
        val x = 44f + i * (45f + 8f)
        val led = RectF(x, 434f - 24f - 1f, x + 45f, 434f - 1f)
        val toggle = RectF(x, 434f, x + 45f, 479f)
        val accent = RectF(x, 481f, x + 45f, 495f)
        val slide = RectF(x, 497f, x + 45f, 511f)
        private var part = 0

        init { rect.set(x, led.top, x + 45f, slide.bottom) }

        override fun draw(c: Canvas) {
            val len = length()
            val playing = running()
            val blink = (SystemClock.uptimeMillis() / 250) % 2 == 1L
            val isCurrent = playing && i == seqState[NativeEngine.STATE_CURRENT_STEP]
            val isPitch = playing && i == seqState[NativeEngine.STATE_PITCH_PLAYHEAD]
            val ledBmp = when {
                isCurrent -> gui.stepSelector[2]
                isPitch -> gui.stepSelectorAmber
                (i == selectedStep && blink) || (i != selectedStep && i < len) -> gui.stepSelector[1]
                else -> gui.stepSelector[0]
            }
            c.drawBitmap(ledBmp, null, led, bitmapPaint)

            val noteOn = i < len && stepOn(i)
            c.drawBitmap(if (noteOn && reverseOn(i)) gui.switchRed else gui.switchFrames[if (noteOn) 1 else 0], null, toggle, bitmapPaint)
            notePaint.textSize = 9f
            notePaint.color = if (noteOn) Color.BLACK else 0xff7a7a7a.toInt()
            val fm = notePaint.fontMetrics
            c.drawText(noteName(stepNote(i)), toggle.centerX(), toggle.centerY() - (fm.ascent + fm.descent) / 2, notePaint)

            val accentState = if (i >= len) 0 else if (accentOn(i)) 1 else if (muteOn(i)) 3 else 0
            val slideState = when {
                i >= len -> 0
                !stepOn(i) -> if (tieOn(i)) 1 else 0
                slideOn(i) -> 1
                hammerOn(i) -> 3
                else -> 0
            }
            c.drawBitmap(microBitmap(accentState), null, accent, bitmapPaint)
            c.drawBitmap(microBitmap(slideState), null, slide, bitmapPaint)

            if (i == 0) {
                labelPaint.textSize = 12f
                labelPaint.textAlign = Paint.Align.RIGHT
                val right = x - 2f - 4f
                c.drawText("step", right, led.centerY() + 4f, labelPaint)
                c.drawText("rest", right, toggle.centerY() + 4f, labelPaint)
                c.drawText("accent", right, accent.centerY() + 4f, labelPaint)
                c.drawText("slide", right, slide.centerY() + 4f, labelPaint)
            }
        }

        private fun microBitmap(state: Int) = if (state == 3) gui.stepSelectorBlue else gui.stepSelector[state.coerceIn(0, 1)]

        private fun partAt(y: Float) = when {
            y < toggle.top -> 0
            y < accent.top -> 1
            y < slide.top -> 2
            else -> 3
        }

        override fun down(x: Float, y: Float) { part = partAt(y) }

        override fun up(x: Float, y: Float, tap: Boolean) {
            if (!tap) return
            when (part) {
                0 -> selectStep(i)
                1 -> {
                    val on = !(i < length() && stepOn(i))
                    NativeEngine.setStepFlag(i, NativeEngine.FLAG_REST, !on)
                    if (!on) NativeEngine.setStepFlag(i, NativeEngine.FLAG_REVERSE, false)
                }
                2 -> {
                    // click toggles off/on (from mute it goes off)
                    val state = if (accentOn(i)) 1 else if (muteOn(i)) 3 else 0
                    val next = if (state == 0) 1 else 0
                    NativeEngine.setStepFlag(i, NativeEngine.FLAG_ACCENT, next == 1)
                    NativeEngine.setStepFlag(i, NativeEngine.FLAG_MUTE, false)
                }
                3 -> {
                    if (stepOn(i)) {
                        val state = if (slideOn(i)) 1 else if (hammerOn(i)) 3 else 0
                        val next = if (state == 0) 1 else 0
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_SLIDE, next == 1)
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_HAMMER, false)
                    } else {
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_TIE, !tieOn(i))
                    }
                }
            }
            NativeEngine.getSeqState(seqState)
        }

        override fun longPress(): Boolean {
            when (part) {
                0 -> synth.set("seqLength", (i + 1).toFloat())   // right-click: pattern length
                1 -> {                                            // shift-click: reverse
                    if (stepOn(i)) {
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_REVERSE, !reverseOn(i))
                    } else {
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_REST, false)
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_REVERSE, true)
                    }
                }
                2 -> {                                            // shift-click: mute
                    val mute = !muteOn(i)
                    NativeEngine.setStepFlag(i, NativeEngine.FLAG_ACCENT, false)
                    NativeEngine.setStepFlag(i, NativeEngine.FLAG_MUTE, mute)
                }
                3 -> {                                            // shift-click: hammer (note steps)
                    if (stepOn(i)) {
                        val hammer = !hammerOn(i)
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_SLIDE, false)
                        NativeEngine.setStepFlag(i, NativeEngine.FLAG_HAMMER, hammer)
                    } else return false
                }
            }
            NativeEngine.getSeqState(seqState)
            return true
        }
    }

    // ── LCD ──────────────────────────────────────────────────────────────────
    private fun drawLcd(c: Canvas, r: RectF) {
        menu.validateCursor()
        val b = RectF(r.left + 4f, r.top + 4f, r.right - 4f, r.bottom - 4f)
        val lineH = (12f * 1.4f).roundToInt().toFloat()

        lcdPaint.textSize = 12f
        lcdPaint.textAlign = Paint.Align.LEFT
        lcdPaint.alpha = 255
        var fm = lcdPaint.fontMetrics
        c.drawText(menu.title, b.left + 4f, b.top + lineH / 2 - (fm.ascent + fm.descent) / 2, lcdPaint)

        val rowTop = b.top + lineH + 10f
        val (label, value) = menu.rowText()
        val item = menu.currentItem
        lcdPaint.alpha = if (menu.isEnabled(item)) 255 else 90
        // the largest font at which label and value fit side by side
        var size = 12f
        val avail = b.width() - 8f
        while (size > 6f) {
            lcdPaint.textSize = size
            if (lcdPaint.measureText(label) + lcdPaint.measureText(value) + 6f + 4f <= avail) break
            size -= 0.5f
        }
        fm = lcdPaint.fontMetrics
        val baseline = rowTop - fm.ascent
        c.drawText(label, b.left + 4f, baseline, lcdPaint)
        lcdPaint.textAlign = Paint.Align.RIGHT
        c.drawText(value, b.right - 4f, baseline, lcdPaint)
        lcdPaint.alpha = 255
    }

    // ── drawing ──────────────────────────────────────────────────────────────
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        scale = min(w / W, h / H)
        offX = (w - W * scale) / 2f
        offY = (h - H * scale) / 2f
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xff151515.toInt())
        canvas.save()
        canvas.translate(offX, offY)
        canvas.scale(scale, scale)
        val panel = RectF(0f, 0f, W, H)
        canvas.drawBitmap(gui.background, null, panel, bitmapPaint)
        canvas.drawBitmap(gui.overlay, null, panel, bitmapPaint)
        for (ctl in controls) ctl.draw(canvas)
        canvas.restore()
    }

    // ── touch ────────────────────────────────────────────────────────────────
    private class Touch(val control: Any, var lastX: Float, var lastY: Float, val downX: Float, val downY: Float, val downTime: Long) {
        var moved = false
        var longFired = false
    }

    private val touches = HashMap<Int, Touch>()
    private var lastTapControl: Any? = null
    private var lastTapTime = 0L

    private fun toVirtual(x: Float, y: Float) = floatArrayOf((x - offX) / scale, (y - offY) / scale)

    private val longPressCheck = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            for ((_, t) in touches) {
                if (!t.moved && !t.longFired && now - t.downTime >= LONG_PRESS_MS) {
                    t.longFired = true
                    if ((t.control as Control).longPress())
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
            }
            if (touches.isNotEmpty()) postDelayed(this, 50)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val (vx, vy) = toVirtual(event.getX(idx), event.getY(idx)).let { it[0] to it[1] }
                val ctl = controls.lastOrNull { it.hit(vx, vy) }
                if (ctl != null) {
                    touches[event.getPointerId(idx)] = Touch(ctl, vx, vy, vx, vy, SystemClock.uptimeMillis())
                    ctl.down(vx, vy)
                    removeCallbacks(longPressCheck)
                    postDelayed(longPressCheck, 50)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val t = touches[event.getPointerId(i)] ?: continue
                    val (vx, vy) = toVirtual(event.getX(i), event.getY(i)).let { it[0] to it[1] }
                    val ctl = t.control as Control
                    if (!t.moved && (abs(vx - t.downX) > TOUCH_SLOP || abs(vy - t.downY) > TOUCH_SLOP)) t.moved = true
                    if (t.moved && !t.longFired && ctl.wantsDrag) ctl.move(vx, vy, vx - t.lastX, vy - t.lastY)
                    t.lastX = vx
                    t.lastY = vy
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val idx = event.actionIndex
                val t = touches.remove(event.getPointerId(idx))
                if (t != null) {
                    val (vx, vy) = toVirtual(event.getX(idx), event.getY(idx)).let { it[0] to it[1] }
                    val ctl = t.control as Control
                    val tap = !t.moved && !t.longFired && event.actionMasked != MotionEvent.ACTION_CANCEL
                    ctl.up(vx, vy, tap)
                    if (tap) {
                        val now = SystemClock.uptimeMillis()
                        if (lastTapControl === ctl && now - lastTapTime < DOUBLE_TAP_MS) {
                            ctl.doubleTap()
                            lastTapControl = null
                        } else {
                            lastTapControl = ctl
                            lastTapTime = now
                        }
                    }
                }
            }
        }
        invalidate()
        return true
    }

    companion object {
        private const val LONG_PRESS_MS = 450L
        private const val DOUBLE_TAP_MS = 300L
        private const val TOUCH_SLOP = 4f   // desktop pixels

        private val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        /** DAW octave numbering: MIDI 60 = C3, the lowest step note 24 = C0. */
        fun noteName(note: Int): String = NOTE_NAMES[note % 12] + (note / 12 - 2)
    }
}
