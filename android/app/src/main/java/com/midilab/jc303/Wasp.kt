// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

/**
 * The WASP sequencer's parameters, as android/app/src/main/cpp/Wasp.h lists them (the order is
 * checked against the native table at startup). Values are integers.
 */
object Wasp {
    class P(val id: String, val label: String, val min: Int, val max: Int, val default: Int, val text: (Int) -> String = { it.toString() }) {
        var index = -1
        fun norm(v: Int) = if (max == min) 0f else (v - min).toFloat() / (max - min)
        fun fromNorm(n: Float) = (min + Math.round(n.coerceIn(0f, 1f) * (max - min)))
    }

    val scaleNames: List<String> by lazy { NativeEngine.waspScaleNames().toList() }
    val divisionNames: List<String> by lazy { NativeEngine.waspDivisionNames().toList() }
    private val noteNames = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val autoGenNames = arrayOf("Off", "1 bar", "2 bars", "4 bars", "8 bars", "16 bars")
    private fun signed(v: Int) = if (v > 0) "+$v" else v.toString()

    val TYPE = P("type", "TYPE", 1, 16, 8)
    val DENSITY = P("density", "DENSITY", 1, 16, 10)
    val STEPS = P("steps", "STEPS", 1, 16, 16)
    val OFFSET = P("offset", "OFFSET", 0, 15, 0)
    val ACCENT = P("accent", "ACCENT", 0, 100, 40)
    val GATE = P("gate", "GATE", 1, 200, 100) { "$it%" }
    val ROOT = P("root", "ROOT", 0, 11, 0) { noteNames[it.coerceIn(0, 11)] }
    val SCALE_ON = P("scaleOn", "SCALE", 0, 1, 1) { if (it == 1) "On" else "Off" }
    val SCALE = P("scale", "SCALE", 0, 21, 2) { scaleNames.getOrElse(it) { "?" } }
    val TRANSPOSE = P("transpose", "TRANSP", -36, 48, 0) { signed(it) + " st" }
    val DIRECTION = P("direction", "DIR", 0, 2, 0) { arrayOf("FWD", "BWD", "PEND")[it.coerceIn(0, 2)] }
    val SWING = P("swing", "SWING", 0, 100, 0)
    val JITTER = P("jitter", "JITTER", 0, 100, 0) { "$it%" }
    val DIVISION = P("division", "DIV", 0, 7, 2) { divisionNames.getOrElse(it) { "?" } }
    val RESET = P("reset", "RESET", 0, 16, 0) { if (it == 0) "Off" else if (it == 1) "1 bar" else "$it bars" }
    val AUTOGEN = P("autoGen", "AUTO GEN", 0, 5, 0) { autoGenNames[it.coerceIn(0, 5)] }
    val OCT_LOW = P("octLow", "OCT LO", -1, 0, -1) { signed(it) }
    val OCT_HIGH = P("octHigh", "OCT HI", 0, 2, 1) { signed(it) }
    val TIE_MODE = P("tieMode", "TIES", 0, 1, 0) { if (it == 1) "On" else "Off" }
    val MODE = P("mode", "MODE", 0, 1, 0) { if (it == 1) "ARP" else "ALGO" }
    val ROOT_MIDI = P("rootFromMidi", "ROOT MIDI", 0, 1, 0) { if (it == 1) "On" else "Off" }
    val ARP_TRIGGER = P("arpTrigger", "NEW ON", 0, 3, 0) { arrayOf("Off", "Always", "Change", "Once")[it.coerceIn(0, 3)] }
    val CHAIN_ADVANCE = P("chainAdvance", "ADVANCE", 0, 1, 0) { if (it == 1) "Sequence" else "Bar" }

    val all = listOf(TYPE, DENSITY, STEPS, OFFSET, ACCENT, GATE, ROOT, SCALE_ON, SCALE, TRANSPOSE, DIRECTION, SWING,
        JITTER, DIVISION, RESET, AUTOGEN, OCT_LOW, OCT_HIGH, TIE_MODE, MODE, ROOT_MIDI, ARP_TRIGGER, CHAIN_ADVANCE)

    const val LAYER_NOTE = 0
    const val LAYER_ACCENT = 1
    const val LAYER_GATE = 2
    const val LAYER_OCTAVE = 3

    const val SLOT_STORE = 0
    const val SLOT_RECALL = 1
    const val SLOT_COPY = 2
    const val SLOT_PASTE = 3
    const val SLOT_CLEAR = 4

    fun init() {
        val ids = NativeEngine.waspParamIds().toList()
        check(ids == all.map { it.id }) { "WASP parameter table mismatch: $ids" }
        all.forEachIndexed { i, p -> p.index = i }
    }

    operator fun get(p: P): Int = NativeEngine.waspGet(p.index)
    operator fun set(p: P, v: Int) = NativeEngine.waspSet(p.index, v.coerceIn(p.min, p.max))

    fun slotName(slot: Int) = "${'A' + slot / 16}${slot % 16 + 1}"
    fun noteName(note: Int) = noteNames[note % 12] + (note / 12 - 2)
}
