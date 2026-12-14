// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * The parameter list of the desktop plugin (src/JC303.cpp): same IDs, ranges, defaults, choice
 * names and value text, in the order of the native Params.h. Presets address parameters by ID.
 */
enum class ParamType { FLOAT, INT, BOOL, CHOICE }

class Param(
    val id: String,
    val name: String,
    val type: ParamType,
    val min: Float,
    var max: Float,
    val default: Float,
    val choices: List<String> = emptyList(),
    val interval: Float = 0f,
    /** The parameter's own value text (JUCE getCurrentValueAsText), when it has one. */
    val text: ((Float) -> String)? = null,
) {
    var index: Int = -1
        internal set

    fun clamp(v: Float): Float {
        var x = v.coerceIn(min, max)
        when (type) {
            ParamType.INT, ParamType.CHOICE -> x = x.roundToInt().toFloat()
            ParamType.BOOL -> x = if (x >= 0.5f) 1f else 0f
            ParamType.FLOAT -> if (interval > 0f) x = min + ((x - min) / interval).roundToInt() * interval
        }
        return x.coerceIn(min, max)
    }

    fun toNormalised(v: Float): Float = if (max > min) ((v - min) / (max - min)).coerceIn(0f, 1f) else 0f
    fun fromNormalised(n: Float): Float = clamp(min + n.coerceIn(0f, 1f) * (max - min))

    /** JUCE's text for the value: choice name, On/Off, integer, or the custom formatter. */
    fun valueText(v: Float): String = when {
        type == ParamType.CHOICE -> choices.getOrElse(v.roundToInt().coerceIn(0, choices.size - 1)) { "" }
        type == ParamType.BOOL -> if (v >= 0.5f) "On" else "Off"
        type == ParamType.INT -> v.roundToInt().toString()
        text != null -> text.invoke(v)
        else -> String.format("%.2f", v)
    }
}

object Params {
    // Shared helpers, as in src/JC303.cpp
    fun linToExp(x: Double, inMin: Double, inMax: Double, outMin: Double, outMax: Double): Double {
        val t = (x - inMin) / (inMax - inMin)
        return outMin * exp(ln(outMax / outMin) * t)
    }
    fun linToLin(x: Double, inMin: Double, inMax: Double, outMin: Double, outMax: Double): Double =
        outMin + (outMax - outMin) * (x - inMin) / (inMax - inMin)

    private const val BIPOLAR_DETENT = 0.05f
    fun bipolarDetent(v: Float): Float {
        val a = abs(v)
        return if (a < BIPOLAR_DETENT) 0f else sign(v) * (a - BIPOLAR_DETENT) / (1f - BIPOLAR_DETENT)
    }
    fun signedPercent(v: Float): String {
        val pct = (v * 100f).roundToInt()
        return (if (pct > 0) "+" else "") + pct + "%"
    }

    private fun units(toUnits: (Double) -> Double, unit: String): (Float) -> String = { v ->
        val x = (toUnits(v.toDouble()) * 10.0).roundToInt() / 10.0
        (if (x == floor(x)) x.toInt().toString() else String.format("%.1f", x)) + unit
    }
    private val decayMs: (Double) -> Double = { linToLin(it, 0.0, 1.0, 30.0, 3000.0) }
    private val attackMs: (Double) -> Double = { linToExp(it, 0.0, 1.0, 0.3, 3000.0) }
    private val slideMs: (Double) -> Double = { linToLin(it, 0.0, 1.0, 2.0, 360.0) }
    private val lfoRateHz: (Double) -> Double = { linToExp(it, 0.0, 1.0, 0.1, 20.0) }
    private val feedbackHpfHz: (Double) -> Double = { linToExp(it, 0.0, 1.0, 350.0, 100.0) }
    private val bipolar: (Float) -> String = { signedPercent(it) }

    val modSourceNames = listOf("Off", "LFO", "Env", "Accent", "Key", "Random", "Cutoff", "Env+")
    val modDestinationNames = listOf(
        "Cutoff", "Volume", "Pitch", "Pulse Width", "Resonance", "Overdrive", "Filter FM",
        "Env Mod", "Decay", "Accent", "Waveform", "LFO Rate", "LFO Depth", "Filter Morph",
    )

    private fun f(id: String, name: String, def: Float, min: Float = 0f, max: Float = 1f, text: ((Float) -> String)? = null) =
        Param(id, name, ParamType.FLOAT, min, max, def, text = text)
    private fun i(id: String, name: String, min: Int, max: Int, def: Int) =
        Param(id, name, ParamType.INT, min.toFloat(), max.toFloat(), def.toFloat())
    private fun b(id: String, name: String, def: Boolean) =
        Param(id, name, ParamType.BOOL, 0f, 1f, if (def) 1f else 0f)
    private fun c(id: String, name: String, choices: List<String>, def: Int) =
        Param(id, name, ParamType.CHOICE, 0f, (choices.size - 1).toFloat(), def.toFloat(), choices)

    /** In the order of the native parameter enum (android/app/src/main/cpp/Params.h). */
    val all: List<Param> = listOf(
        f("waveform", "Waveform", 1f),
        f("tuning", "Tuning", 0f, -1f, 1f) { v ->
            val cents = (700f * bipolarDetent(v)).roundToInt()
            (if (cents > 0) "+" else "") + cents + " ct"
        },
        f("cutoff", "Cutoff", 0f),
        f("resonance", "Resonance", 0.92f),
        f("envmod", "EnvMod", 0f),
        f("decay", "Decay", 0.29f),
        f("accent", "Accent", 0.78f),
        f("volume", "Volume", 0.75f),
        b("reverseGate", "Reverse Gate", false),
        f("normalDecay", "Normal Decay", 0.3f, text = units(decayMs, " ms")),
        f("accentDecay", "Accent Decay", 0.03f, text = units(decayMs, " ms")),
        f("accentSweep", "Accent Sweep", 0f) { v ->
            val ms = linToExp(v.toDouble(), 0.0, 1.0, 15.0, 2000.0)
            if (ms < 1000.0) "${ms.roundToInt()} ms" else String.format("%.2f s", ms / 1000.0)
        },
        f("feedbackFilter", "Filt. FeedBack", 0.63f, text = units(feedbackHpfHz, " Hz")),
        f("softAttack", "Soft Attack", 0.26f, text = units(attackMs, " ms")),
        f("slideTime", "Slide time", 0.33f, text = units(slideMs, " ms")),
        f("sqrDriver", "Square Drive", 0.25f),
        b("switchModState", "Switch Mod", false),
        c("lfoWaveform", "LFO Wave", listOf("Triangle", "Saw Up", "Saw Down", "Square", "Random", "Pink Noise"), 0),
        f("lfoRate", "LFO Rate", 0.25f, text = units(lfoRateHz, " Hz")),
        f("lfoDepth", "LFO Depth", 0f),
        c("lfoDestination", "LFO Destination", modDestinationNames, 0),
        f("lfoPhase", "LFO Phase", 0f),
        b("lfoSync", "LFO Key Sync", false),
        f("lfoContour", "LFO Contour", 0f, -1f, 1f, bipolar),
        c("modSlot2Dest", "Mod Slot 2 Destination", modDestinationNames, 0),
        f("modSlot2Amount", "Mod Slot 2 Amount", 0f, -1f, 1f, bipolar),
        c("modSlot3Source", "Mod Slot 3 Source", modSourceNames, 0),
        c("modSlot3Dest", "Mod Slot 3 Destination", modDestinationNames, 0),
        f("modSlot3Amount", "Mod Slot 3 Amount", 0f, -1f, 1f, bipolar),
        c("modSlot4Source", "Mod Slot 4 Source", modSourceNames, 0),
        c("modSlot4Dest", "Mod Slot 4 Destination", modDestinationNames, 0),
        f("modSlot4Amount", "Mod Slot 4 Amount", 0f, -1f, 1f, bipolar),
        i("overdriveModelIndex", "Overdrive Model Index", 0, OverdriveModels.BUILT_IN.size - 1, 1),
        f("overdriveLevel", "Drive", 0.15f),
        f("overdriveDryWet", "Dry/Wet", 0.35f),
        b("switchOverdriveState", "Switch Overdrive Mod", false),
        f("overdriveDisperse", "Overdrive Disperse", 0f) { v ->
            if (v <= 0f) "Off" else "${(150.0 * (3000.0 / 150.0).pow(v.toDouble())).roundToInt()} Hz"
        },
        b("overdrivePreVca", "Overdrive Pre-VCA", false),
        c("filterType", "Filter Model", listOf("TeeBee", "Spicy", "MissBehave", "JuneBug", "Wasabi", "Hornet", "SemiSweet", "Oddity"), 1),
        c("oscModel", "Osc Model", listOf("TB-303", "Alpha Juno", "Phaseshaper"), 0),
        c("junoWave", "Juno Wave", listOf("1 Saw", "2 Oct", "3 PW", "4 Hi Oct", "5 Dual"), 0),
        f("superDetune", "Super Detune", 0f),
        f("superMix", "Super Mix", 0.75f),
        c("shaperMode", "Shaper Mode", listOf("Tri Mod", "Ripple Saw", "Formant"), 0),
        f("shapeDrift", "Shape Drift", 0f),
        f("shaperSplit", "Formant Split", 0f),
        c("squareModel", "Square Model", listOf("Open303", "Circuit"), 1),
        f("filterDrive", "Filter Saturation", 0f),
        f("filterMorph", "Filter Morph", 0f),
        f("bassComp", "Bass Comp", 0f),
        f("filterFm", "Filter FM", 0f),
        f("resTrim", "Res Trim", 0.5f),
        c("filterQuality", "Filter Quality", listOf("Standard", "Hi-Fi"), 0),
        f("filterTension", "Filter Tension", 0f, -1f, 1f) { v -> signedPercent(bipolarDetent(v)) },
        f("filterBias", "Saturation Bias", 0.5f),
        f("filterRail", "Saturation Rail", 1f),
        f("seqGenerativeFill", "Seq Generative Fill", 80f, 0f, 100f),
        f("seqGenerativeAccentProbability", "Seq Generative Accent Prob", 50f, 0f, 100f),
        f("seqGenerativeSlideProbability", "Seq Generative Slide Prob", 30f, 0f, 100f),
        f("seqGenerativeTieProbability", "Seq Generative Tie Prob", 100f, 0f, 100f),
        f("numberOfTones", "Number Of Tones", 4f, 1f, 12f),
        f("lowerNote", "Lower Note", 24f, 24f, 127f),
        f("rangeNote", "Range Note", 48f, 0f, 127f),
        // no host on Android: Internal clock or external MIDI clock
        c("seqSyncMode", "Seq Sync Mode", listOf("Internal", "Midi Clock"), 0),
        c("seqStartMode", "Seq Start Mode", listOf("Transport", "Note Trigger"), 0),
        i("seqLength", "Seq Length", 1, 16, 16),
        i("seqTempo", "Seq Tempo BPM", 20, 300, 120),
        i("seqTranspose", "Seq Transpose", -24, 24, 0),
        i("seqShift", "Seq Shift", 0, 15, 0),
        i("seqPitchRotate", "Seq Pitch Rotate", 0, 15, 0),
        i("seqPitchLength", "Seq Pitch Length", 0, 16, 0),
        Param("seqSwing", "Seq Swing", ParamType.FLOAT, 50f, 75f, 50f, interval = 0.1f) { v -> String.format("%.1f%%", v) },
        b("seqCpuTiming", "Seq CPU Timing", true),
        f("subOscGain", "Sub Osc", 0f),
        f("subOscBlend", "Sub Octave -2/-1", 1f),
    ).also { list -> list.forEachIndexed { idx, p -> p.index = idx } }

    private val byId: Map<String, Param> = all.associateBy { it.id }
    operator fun get(id: String): Param = byId.getValue(id)
    fun find(id: String): Param? = byId[id]

    /** Presets are sounds: the sequencer, the generator and the tuning stay as they are. */
    fun isPresetParameter(id: String): Boolean =
        !id.startsWith("seq") && id != "numberOfTones" && id != "lowerNote" && id != "rangeNote" && id != "tuning"
}
