// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import kotlin.math.roundToInt

/**
 * The LCD menu: a port of src/gui/shared/MenuPage.h. Four pages (Presets, Overdrive,
 * Modifications, Sequencer); << >> move between rows, - + and the menu knob change the row,
 * and touching the row opens its picker. Rows hide and grey out by the same rules.
 */
class Menu(private val synth: Synth) {
    enum class Type { VALUE, SELECT, ACTION }

    class Item(
        val id: String,
        val label: String,
        val type: Type,
        var step: Float = 0f,
        val valueNames: List<String> = emptyList(),
        val hiddenWhenId: String = "",
        val hiddenWhenIndex: Int = -1,
        val shownFromIndex: Int = 0,
        val needsMod: Boolean = false,
        val shownUntilIndex: Int = Int.MAX_VALUE,
        val alsoHiddenWhenId: String = "",
        val alsoHiddenWhenIndex: Int = -1,
        val alsoShownFromIndex: Int = 0,
        val alsoHiddenAtIndices: List<Int> = emptyList(),
        var showParamText: Boolean = false,
        val wrapAtParam: String = "",
        val labelAndValue: Boolean = false,
    )

    class Page(val title: String, val items: List<Item>)

    /** Hooks to the host activity for the actions that need dialogs. */
    interface Actions {
        fun pickFromList(title: String, options: List<String>, selected: Int, onPick: (Int) -> Unit)
        fun savePreset()
        fun newPreset()
        fun renamePreset()
        fun deletePreset()
    }

    var actions: Actions? = null

    val pages: List<Page> = buildPages()
    var currentPage = 0
        private set
    private val cursors = IntArray(pages.size)
    val cursor get() = cursors[currentPage]

    fun selectPage(index: Int) {
        currentPage = index.coerceIn(0, pages.size - 1)
        cursors[currentPage] = firstVisibleFrom(cursors[currentPage])
    }

    val currentItem: Item get() = pages[currentPage].items[cursor]
    val title: String get() = pages[currentPage].title

    private fun choiceIndex(id: String): Int = synth[id].roundToInt()

    fun isHidden(item: Item): Boolean {
        if (item.alsoHiddenWhenId.isNotEmpty()) {
            val also = choiceIndex(item.alsoHiddenWhenId)
            if (also == item.alsoHiddenWhenIndex || also < item.alsoShownFromIndex) return true
        }
        if (item.hiddenWhenId.isEmpty()) return false
        val index = choiceIndex(item.hiddenWhenId)
        return index == item.hiddenWhenIndex || index < item.shownFromIndex || index > item.shownUntilIndex ||
            index in item.alsoHiddenAtIndices
    }

    fun modsOn(): Boolean = synth["switchModState"] > 0.5f
    fun isEnabled(item: Item): Boolean = !item.needsMod || modsOn()

    /** Whether a mod knob bound to this parameter is live (its MOD-page row needs the MOD switch). */
    fun isParamEnabled(id: String): Boolean =
        pages.flatMap { it.items }.firstOrNull { it.id == id }?.let { isEnabled(it) } ?: true

    private fun firstVisibleFrom(start: Int): Int {
        val items = pages[currentPage].items
        if (!isHidden(items[start.coerceIn(0, items.size - 1)])) return start.coerceIn(0, items.size - 1)
        for (i in items.indices) if (!isHidden(items[(start + i) % items.size])) return (start + i) % items.size
        return 0
    }

    /** << / >> */
    fun indexStep(delta: Int) {
        val items = pages[currentPage].items
        var i = cursor
        do {
            i += if (delta < 0) -1 else 1
            if (i < 0 || i >= items.size) return
        } while (isHidden(items[i]))
        cursors[currentPage] = i
    }

    /** Keep the cursor off rows that became hidden (a model change hides its rows). */
    fun validateCursor() {
        if (isHidden(currentItem)) cursors[currentPage] = firstVisibleFrom(cursor)
    }

    // ── values ───────────────────────────────────────────────────────────────
    private fun param(item: Item): Param? = Params.find(item.id)

    /** - / + */
    fun valueStep(direction: Int) {
        val item = currentItem
        when (item.type) {
            Type.ACTION -> actionStep(item, direction)
            Type.SELECT -> {
                val p = param(item) ?: return
                synth.set(p, (synth.get(p) + direction).coerceIn(p.min, p.max))
            }
            Type.VALUE -> {
                if (!isEnabled(item)) return
                val p = param(item) ?: return
                val range = p.max - p.min
                val step = when {
                    item.step > 0f -> item.step
                    p.type == ParamType.INT || p.type == ParamType.BOOL || p.type == ParamType.CHOICE -> 1f
                    else -> range / 100f
                }
                if (item.wrapAtParam.isNotEmpty()) {
                    val span = synth[item.wrapAtParam].roundToInt().coerceAtLeast(1)
                    val v = ((synth.get(p).roundToInt() + direction) % span + span) % span
                    synth.set(p, v.toFloat())
                } else {
                    synth.set(p, synth.get(p) + direction * step)
                }
            }
        }
    }

    /** The menu knob's position (0..1) for the current row. */
    fun knobValue(): Float {
        val item = currentItem
        return when (item.type) {
            Type.ACTION -> {
                val n = actionOptions(item).size
                if (n > 1) actionIndex(item).toFloat() / (n - 1) else 0f
            }
            else -> param(item)?.let { it.toNormalised(synth.get(it)) } ?: 0f
        }
    }

    /** The menu knob sweeps the current row's value (0..1). */
    fun setKnobValue(n: Float) {
        val item = currentItem
        when (item.type) {
            Type.ACTION -> {
                val options = actionOptions(item)
                if (options.size > 1) {
                    val target = (n * (options.size - 1)).roundToInt()
                    if (target != actionIndex(item)) actionJump(item, target)
                }
            }
            Type.SELECT -> param(item)?.let { synth.setNormalised(it, n) }
            Type.VALUE -> if (isEnabled(item)) param(item)?.let { synth.setNormalised(it, n) }
        }
    }

    /** Touching the row: open its picker or run its action. */
    fun activate() {
        val item = currentItem
        val a = actions ?: return
        when (item.type) {
            Type.ACTION -> when (item.id) {
                "preset", "bank" -> a.pickFromList(item.label, actionOptions(item), actionIndex(item)) { actionJump(item, it) }
                "save" -> a.savePreset()
                "new" -> a.newPreset()
                "rename" -> a.renamePreset()
                "delete" -> a.deletePreset()
                "seqUndo" -> NativeEngine.seqCommand(NativeEngine.CMD_UNDO)
            }
            Type.SELECT, Type.VALUE -> {
                if (!isEnabled(item)) return
                val p = param(item) ?: return
                val options = when {
                    item.id == "overdriveModelIndex" -> synth.models.names()
                    p.type == ParamType.CHOICE -> p.choices
                    item.valueNames.isNotEmpty() -> item.valueNames
                    p.type == ParamType.BOOL -> listOf("Off", "On")
                    else -> return
                }
                a.pickFromList(item.label, options, synth.get(p).roundToInt() - p.min.toInt()) {
                    synth.set(p, p.min + it)
                }
            }
        }
    }

    private fun actionOptions(item: Item): List<String> = when (item.id) {
        "preset" -> synth.presets.presets.map { it.name }
        "bank" -> synth.presets.banks()
        else -> emptyList()
    }

    private fun actionIndex(item: Item): Int = when (item.id) {
        "preset" -> synth.currentProgram
        "bank" -> synth.presets.banks().indexOf(synth.presets.bank).coerceAtLeast(0)
        else -> 0
    }

    private fun actionJump(item: Item, index: Int) {
        when (item.id) {
            "preset" -> synth.loadProgram(index)
            "bank" -> synth.presets.banks().getOrNull(index)?.let { synth.selectBank(it) }
        }
    }

    private fun actionStep(item: Item, direction: Int) {
        when (item.id) {
            "preset", "bank" -> {
                val n = actionOptions(item).size
                if (n > 0) actionJump(item, ((actionIndex(item) + direction) % n + n) % n)
            }
            "seqUndo" -> NativeEngine.seqCommand(if (direction < 0) NativeEngine.CMD_UNDO else NativeEngine.CMD_REDO)
            "save", "new", "rename", "delete" -> if (direction > 0) activate()
        }
    }

    // ── display ──────────────────────────────────────────────────────────────
    /** The row as the LCD shows it: (label, value). */
    fun rowText(): Pair<String, String> {
        val item = currentItem
        return when (item.type) {
            Type.ACTION -> when {
                item.id == "preset" -> (synth.presets.presets.getOrNull(synth.currentProgram)?.name ?: "") to ""
                item.labelAndValue -> item.label to (actionOptions(item).getOrNull(actionIndex(item)) ?: "")
                item.id == "seqUndo" -> item.label to "-/+"
                else -> item.label to ""
            }
            Type.SELECT -> {
                val names = if (item.id == "overdriveModelIndex") synth.models.names() else emptyList()
                item.label to (names.getOrNull(synth[item.id].roundToInt()) ?: "")
            }
            Type.VALUE -> item.label to displayValue(item)
        }
    }

    fun displayValue(item: Item): String {
        val p = param(item) ?: return ""
        val v = synth.get(p)
        if (p.type == ParamType.CHOICE) return p.valueText(v)
        if (item.valueNames.isNotEmpty() && p.type == ParamType.INT)
            return item.valueNames.getOrElse(v.roundToInt().coerceIn(0, item.valueNames.size - 1)) { "" }
        if (item.showParamText) return p.valueText(v)
        return when (p.type) {
            ParamType.FLOAT -> if (p.min < 0f) p.valueText(v) else (p.toNormalised(v) * 100f).roundToInt().toString()
            ParamType.INT -> v.roundToInt().toString()
            ParamType.BOOL -> if (v >= 0.5f) "1" else "0"
            ParamType.CHOICE -> p.valueText(v)
        }
    }

    /** Short labels for the mod knobs, as on the desktop. */
    fun assignableLabel(id: String): String =
        (SHORT_NAMES[id] ?: pages.flatMap { it.items }.firstOrNull { it.id == id }?.label ?: id).uppercase()

    /** The MOD-page row a mod knob can grab (value rows of the Modifications page), or null. */
    fun assignableCurrentItem(): String? {
        if (pages[currentPage].title != "Modifications") return null
        val item = currentItem
        return if (item.type == Type.VALUE && Params.find(item.id) != null) item.id else null
    }

    companion object {
        val SHORT_NAMES = mapOf(
            "filterType" to "Fltr Model", "filterMorph" to "Fltr Morph", "filterQuality" to "Fltr Qlty",
            "filterTension" to "Fltr Tens", "filterDrive" to "Fltr Sat", "filterBias" to "Fltr Bias",
            "filterRail" to "Fltr Rail", "filterFm" to "Fltr FM", "resTrim" to "Fltr Res", "bassComp" to "Fltr Bass",
            "feedbackFilter" to "Fltr Fdbk", "oscModel" to "Osc Model", "squareModel" to "Sqr Model",
            "sqrDriver" to "Sqr Drive", "junoWave" to "Juno Wave", "superDetune" to "Sup Detune",
            "superMix" to "Super Mix", "shaperMode" to "Shpr Mode", "shapeDrift" to "Shpr Drift",
            "shaperSplit" to "Fmt Split", "subOscGain" to "Sub Osc", "subOscBlend" to "Sub Octave",
            "normalDecay" to "Norm Decay", "accentDecay" to "Acc Decay", "accentSweep" to "Acc Sweep",
            "softAttack" to "Soft Atk", "slideTime" to "Slide Time", "lfoRate" to "LFO Rate",
            "lfoDepth" to "LFO Depth", "lfoWaveform" to "LFO Wave", "lfoDestination" to "LFO Dest",
            "lfoPhase" to "LFO Phase", "lfoSync" to "LFO Sync", "lfoContour" to "LFO Cntr",
            "modSlot2Dest" to "Env Dest", "modSlot2Amount" to "Env Amount", "modSlot3Source" to "Mod3 Src",
            "modSlot3Dest" to "Mod3 Dst", "modSlot3Amount" to "Mod3 Amt", "modSlot4Source" to "Mod4 Src",
            "modSlot4Dest" to "Mod4 Dst", "modSlot4Amount" to "Mod4 Amt",
        )

        private fun buildPages(): List<Page> {
            val pst = Page("Presets", listOf(
                Item("preset", "Preset", Type.ACTION),
                Item("bank", "Bank", Type.ACTION, labelAndValue = true),
                Item("save", "Save", Type.ACTION),
                Item("new", "New", Type.ACTION),
                Item("rename", "Rename", Type.ACTION),
                Item("delete", "Delete", Type.ACTION),
            ))

            val ovd = Page("Overdrive", listOf(
                Item("overdriveModelIndex", "Model", Type.SELECT),
                Item("overdrivePreVca", "Pre VCA", Type.VALUE, showParamText = true),
                Item("overdriveDisperse", "Disperse", Type.VALUE, showParamText = true),
            ))

            val mod = mutableListOf(
                Item("filterType", "Filter Model", Type.VALUE, 1f, needsMod = true),
                Item("filterMorph", "Filter Morph", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true),
                Item("resTrim", "Res Trim", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true, shownUntilIndex = 1),
                Item("filterQuality", "Filter Quality", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true, shownUntilIndex = 1),
                Item("filterTension", "Filter Tension", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true, shownUntilIndex = 1,
                    alsoHiddenWhenId = "filterQuality", alsoHiddenWhenIndex = 0),
                Item("filterDrive", "Filter Saturation", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true),
                Item("filterBias", "Saturation Bias", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true,
                    alsoHiddenAtIndices = listOf(3, 6)),
                Item("filterRail", "Saturation Rail", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true, shownUntilIndex = 1,
                    alsoHiddenWhenId = "filterQuality", alsoHiddenWhenIndex = 0),
                Item("bassComp", "Bass Comp", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true, shownUntilIndex = 1),
                Item("filterFm", "Filter FM", Type.VALUE, hiddenWhenId = "filterType", hiddenWhenIndex = 0, needsMod = true),
                Item("oscModel", "Osc Model", Type.VALUE, 1f, needsMod = true),
                Item("squareModel", "Square Model", Type.VALUE, 1f, hiddenWhenId = "oscModel", needsMod = true, shownUntilIndex = 0),
                Item("sqrDriver", "Square Drive", Type.VALUE, hiddenWhenId = "oscModel", needsMod = true, shownUntilIndex = 0),
                Item("junoWave", "Juno Wave", Type.VALUE, 1f, hiddenWhenId = "oscModel", shownFromIndex = 1, needsMod = true, shownUntilIndex = 1),
                Item("superDetune", "Super Detune", Type.VALUE, hiddenWhenId = "oscModel", shownFromIndex = 1, needsMod = true, shownUntilIndex = 1),
                Item("superMix", "Super Mix", Type.VALUE, hiddenWhenId = "oscModel", shownFromIndex = 1, needsMod = true, shownUntilIndex = 1),
                Item("shaperMode", "Shaper Mode", Type.VALUE, 1f, hiddenWhenId = "oscModel", shownFromIndex = 2, needsMod = true, shownUntilIndex = 2),
                Item("shapeDrift", "Shape Drift", Type.VALUE, hiddenWhenId = "oscModel", shownFromIndex = 2, needsMod = true, shownUntilIndex = 2,
                    alsoHiddenWhenId = "shaperMode", alsoHiddenWhenIndex = 0),
                Item("shaperSplit", "Formant Split", Type.VALUE, hiddenWhenId = "oscModel", shownFromIndex = 2, needsMod = true, shownUntilIndex = 2,
                    alsoHiddenWhenId = "shaperMode", alsoShownFromIndex = 2),
                Item("subOscGain", "Sub Osc", Type.VALUE, needsMod = true),
                Item("subOscBlend", "Sub Octave -2/-1", Type.VALUE, needsMod = true),
            )
            val modIds = listOf(
                "normalDecay" to "Normal decay", "accentDecay" to "Accent decay", "accentSweep" to "Accent sweep",
                "feedbackFilter" to "Filter Feedback", "softAttack" to "Soft attack", "slideTime" to "Slide time",
                "lfoRate" to "LFO rate", "lfoDepth" to "LFO depth", "lfoWaveform" to "LFO wave", "lfoDestination" to "LFO dest",
                "lfoPhase" to "LFO phase", "lfoSync" to "LFO key sync", "lfoContour" to "LFO contour",
                "modSlot2Dest" to "Env dest", "modSlot2Amount" to "Env amount",
                "modSlot3Source" to "Mod 3 source", "modSlot3Dest" to "Mod 3 dest", "modSlot3Amount" to "Mod 3 amount",
                "modSlot4Source" to "Mod 4 source", "modSlot4Dest" to "Mod 4 dest", "modSlot4Amount" to "Mod 4 amount",
            )
            for ((id, label) in modIds) mod += Item(id, label, Type.VALUE, needsMod = true)
            for (it in mod) {
                if (it.id in setOf("normalDecay", "accentDecay", "accentSweep", "softAttack", "slideTime", "lfoRate",
                        "feedbackFilter", "lfoContour") || it.id.endsWith("Amount"))
                    it.showParamText = true
                if (it.id == "lfoWaveform" || it.id == "lfoDestination" || it.id.endsWith("Source") || it.id.endsWith("Dest"))
                    it.step = 1f
            }

            val seq = Page("Sequencer", listOf(
                Item("seqLength", "Length", Type.VALUE),
                Item("seqTempo", "Tempo", Type.VALUE),
                Item("seqSyncMode", "Sync Mode", Type.VALUE, 1f),
                Item("seqStartMode", "Start Mode", Type.VALUE, 1f),
                Item("seqTranspose", "Transpose", Type.VALUE, 1f),
                Item("seqShift", "Shift", Type.VALUE, 1f, wrapAtParam = "seqLength"),
                Item("seqPitchRotate", "Pitch Rot", Type.VALUE, 1f, wrapAtParam = "seqLength"),
                Item("seqPitchLength", "Pitch Len", Type.VALUE, 1f, valueNames = listOf("Off") + (1..16).map { it.toString() }),
                Item("seqSwing", "Swing", Type.VALUE, 0.5f, showParamText = true),
                Item("seqCpuTiming", "CPU Timing", Type.VALUE, 1f, showParamText = true),
                Item("seqUndo", "Undo", Type.ACTION),
            ))
            return listOf(pst, ovd, Page("Modifications", mod), seq)
        }
    }
}
