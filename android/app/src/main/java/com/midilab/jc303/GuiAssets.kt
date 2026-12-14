// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import kotlin.math.max

/**
 * The midilabv2 theme's artwork (src/gui/midilabv2/resources), sliced into frames.
 * Filmstrips are cut into one bitmap per frame: an 8192 px tall strip is larger than some
 * phones' GPU texture limit.
 */
class GuiAssets(context: Context) {
    private val assets = context.assets

    val background: Bitmap = load("gui/jc-303-gui-background.png")
    val overlay: Bitmap = load("gui/jc-303-gui.png")
    val knobLarge: List<Bitmap> = frames(load("gui/knob_large_silver.png"))
    val knobMod: List<Bitmap> = frames(load("gui/jc303-mod-knob.png"))

    private val switchStrip = load("gui/switch.png")
    val switchFrames: List<Bitmap> = split(switchStrip, 2)
    val switchRed: Bitmap = glowFrame(switchStrip, 2, 0, 1, RED)

    private val seqButton1Strip = load("gui/sequencer-button1.png")
    val seqButton1: List<Bitmap> = split(seqButton1Strip, 2)
    val seqButton1Red: Bitmap = glowFrame(seqButton1Strip, 2, 0, 1, RED)
    val seqButton2: List<Bitmap> = split(load("gui/sequencer-button2.png"), 2)

    private val stepSelectorStrip = load("gui/sequencer_step_selector.png")
    /** off, on (white-blue), playing (red) */
    val stepSelector: List<Bitmap> = split(stepSelectorStrip, 3)
    val stepSelectorBlue: Bitmap = glowFrame(stepSelectorStrip, 3, 0, 1, BLUE)
    val stepSelectorAmber: Bitmap = glowFrame(stepSelectorStrip, 3, 0, 1, AMBER)

    val lcdFont: Typeface = Typeface.createFromAsset(assets, "fonts/PressStart2PRegular.ttf")

    private fun load(path: String): Bitmap = assets.open(path).use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })!!
    }

    /** A square-frame vertical filmstrip -> frames. */
    private fun frames(strip: Bitmap): List<Bitmap> {
        val w = strip.width
        val n = max(1, strip.height / w)
        return (0 until n).map { Bitmap.createBitmap(strip, 0, it * w, w, w) }
    }

    private fun split(strip: Bitmap, count: Int): List<Bitmap> {
        val h = strip.height / count
        return (0 until count).map { Bitmap.createBitmap(strip, 0, it * h, strip.width, h) }
    }

    /** makeGlowFrame from src/gui/midilabv2/GlowFrame.h: the OFF frame plus only the light the ON
     *  frame adds, tinted. */
    private fun glowFrame(strip: Bitmap, frameCount: Int, offFrame: Int, onFrame: Int, tint: FloatArray): Bitmap {
        val w = strip.width
        val h = strip.height / frameCount
        val off = IntArray(w * h)
        val on = IntArray(w * h)
        strip.getPixels(off, 0, w, 0, offFrame * h, w, h)
        strip.getPixels(on, 0, w, 0, onFrame * h, w, h)
        val out = IntArray(w * h)
        fun lum(c: Int) = 0.299f * Color.red(c) / 255f + 0.587f * Color.green(c) / 255f + 0.114f * Color.blue(c) / 255f
        for (i in out.indices) {
            val c0 = off[i]
            val c1 = on[i]
            val added = max(0f, lum(c1) - lum(c0))
            fun ch(v: Int, t: Float) = ((v / 255f + added * t).coerceIn(0f, 1f) * 255f).toInt()
            out[i] = Color.argb(Color.alpha(c1), ch(Color.red(c0), tint[0]), ch(Color.green(c0), tint[1]), ch(Color.blue(c0), tint[2]))
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    companion object {
        private val RED = floatArrayOf(1.0f, 0.2f, 0.15f)
        private val BLUE = floatArrayOf(0.25f, 0.55f, 1.0f)
        private val AMBER = floatArrayOf(1.0f, 0.62f, 0.1f)
    }
}
