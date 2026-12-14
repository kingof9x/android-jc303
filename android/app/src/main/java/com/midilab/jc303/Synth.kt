// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * The app's side of the engine: the parameter values (mirrored to the native engine), the two mod
 * knob assignments, presets, overdrive models and tuning, and saving all of it between sessions.
 */
class Synth(private val context: Context) {
    val presets = PresetManager(context)
    val models = OverdriveModels(context)

    private val values = FloatArray(Params.all.size) { Params.all[it].default }
    val modKnobs = arrayOf("filterMorph", "filterFm")
    var currentProgram = 0
        private set
    var tuningName: String? = null
        private set
    private var tuningText: String? = null

    /** Errors to show the user (overdrive model, tuning), posted on the main thread. */
    var onMessage: ((String) -> Unit)? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val stateFile = File(context.filesDir, "state.json")

    fun init() {
        val nativeIds = NativeEngine.paramIds().toList()
        check(nativeIds == Params.all.map { it.id }) { "parameter table mismatch: $nativeIds" }

        models.refresh()
        presets.ensureFactory()
        restoreState()
        for (p in Params.all)
            NativeEngine.setParam(p.index, values[p.index])
        NativeEngine.markSeqOffsetsApplied()
        loadOverdriveModel(get("overdriveModelIndex").toInt())
        tuningText?.let { text -> NativeEngine.loadTuning(text, tuningName ?: "") }
    }

    operator fun get(id: String): Float = values[Params[id].index]
    fun get(p: Param): Float = values[p.index]

    fun set(p: Param, value: Float) {
        val v = p.clamp(value)
        if (values[p.index] == v) return
        values[p.index] = v
        NativeEngine.setParam(p.index, v)
        if (p.id == "overdriveModelIndex")
            loadOverdriveModel(v.toInt())
    }

    fun set(id: String, value: Float) = set(Params[id], value)
    fun setNormalised(p: Param, n: Float) = set(p, p.fromNormalised(n))

    /** The engine resets some sequencer params itself (a new pattern zeroes its offsets, MIDI Start
     *  selects Midi Clock): read those back. */
    fun pollNative() {
        for (id in POLLED) {
            val p = Params[id]
            values[p.index] = NativeEngine.getParam(p.index)
        }
    }

    // ── presets ─────────────────────────────────────────────────────────────
    fun loadProgram(index: Int) {
        val preset = presets.presets.getOrNull(index) ?: return
        currentProgram = index
        for (p in Params.all)
            if (Params.isPresetParameter(p.id))
                set(p, presets.valueFor(preset, p))
        setModKnob(0, preset.modKnob1)
        setModKnob(1, preset.modKnob2)
    }

    fun selectBank(name: String) {
        presets.loadBank(name)
        loadProgram(0)
    }

    private fun snapshot(name: String) =
        presets.capture(name, { p -> get(p) }, modKnobs[0], modKnobs[1])

    fun saveCurrentPreset(): Boolean = presets.save(currentProgram, snapshot(presets.presets.getOrNull(currentProgram)?.name ?: "Init"))

    fun createPreset(name: String): Boolean {
        if (name.isBlank()) return false
        val idx = presets.create(name, snapshot(name.trim()))
        if (idx >= 0) currentProgram = idx
        return idx >= 0
    }

    fun renameCurrentPreset(name: String): Boolean {
        if (name.isBlank()) return false
        val idx = presets.rename(currentProgram, name)
        if (idx >= 0) currentProgram = idx
        return idx >= 0
    }

    fun deleteCurrentPreset(): Boolean {
        val idx = presets.delete(currentProgram)
        if (idx < 0) return false
        loadProgram(idx.coerceAtLeast(0))
        return true
    }

    fun setModKnob(knob: Int, id: String) {
        if (Params.find(id) != null) modKnobs[knob] = id
    }

    // ── overdrive models ──────────────────────────────────────────────────────
    private fun loadOverdriveModel(index: Int) {
        val json = models.readJson(index) ?: return
        worker.execute {
            val error = NativeEngine.loadOverdriveModel(json)
            if (error != null) {
                Log.w(TAG, "overdrive model $index: $error")
                main.post { onMessage?.invoke("Overdrive model failed to load: $error") }
            }
        }
    }

    fun importOverdriveModel(name: String, json: String): String? {
        return try {
            val obj = JSONObject(json)
            val data = obj.getJSONObject("model_data")
            if (data.optInt("hidden_size") != 40 || data.optInt("input_size", 1) !in 1..2)
                return "Only GuitarML 40-unit LSTM models are supported"
            models.userDir.mkdirs()
            File(models.userDir, PresetManager.presetFileName(name.removeSuffix(".json"))).writeText(json)
            models.refresh()
            null
        } catch (e: Exception) {
            e.message ?: "invalid model"
        }
    }

    // ── tuning ─────────────────────────────────────────────────────────────
    fun loadTuning(name: String, text: String): String? {
        val error = NativeEngine.loadTuning(text, name)
        if (error == null) {
            tuningName = name.removeSuffix(".tun")
            tuningText = text
        }
        return error
    }

    fun resetTuning() {
        NativeEngine.resetTuning()
        tuningName = null
        tuningText = null
    }

    // ── state ─────────────────────────────────────────────────────────────
    fun saveState() {
        try {
            val obj = JSONObject()
            val v = JSONObject()
            for (p in Params.all) v.put(p.id, values[p.index].toDouble())
            obj.put("values", v)
            obj.put("modKnob1", modKnobs[0])
            obj.put("modKnob2", modKnobs[1])
            obj.put("bank", presets.bank)
            obj.put("program", currentProgram)
            obj.put("pattern", Base64.encodeToString(NativeEngine.getPattern(), Base64.NO_WRAP))
            tuningText?.let { obj.put("tuningName", tuningName); obj.put("tuningText", it) }
            obj.put("wasp", Base64.encodeToString(NativeEngine.waspSave(), Base64.NO_WRAP))
            val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
            tmp.writeText(obj.toString())
            tmp.renameTo(stateFile)
        } catch (e: Exception) {
            Log.w(TAG, "saving state failed", e)
        }
    }

    private fun restoreState() {
        if (!stateFile.isFile) return
        try {
            val obj = JSONObject(stateFile.readText())
            obj.optJSONObject("values")?.let { v ->
                for (p in Params.all)
                    if (v.has(p.id)) values[p.index] = p.clamp(v.getDouble(p.id).toFloat())
            }
            setModKnob(0, obj.optString("modKnob1", "filterMorph"))
            setModKnob(1, obj.optString("modKnob2", "filterFm"))
            presets.loadBank(obj.optString("bank", "factory"))
            currentProgram = obj.optInt("program", 0).coerceIn(0, presets.presets.size - 1)
            obj.optString("pattern").takeIf { it.isNotEmpty() }?.let {
                NativeEngine.setPattern(Base64.decode(it, Base64.NO_WRAP))
            }
            obj.optString("wasp").takeIf { it.isNotEmpty() }?.let {
                NativeEngine.waspLoad(Base64.decode(it, Base64.NO_WRAP))
            }
            if (obj.has("tuningText")) {
                tuningText = obj.getString("tuningText")
                tuningName = obj.optString("tuningName", "Custom")
            }
        } catch (e: Exception) {
            Log.w(TAG, "restoring state failed", e)
        }
    }

    companion object {
        private const val TAG = "JC303"
        private val POLLED = listOf("seqTranspose", "seqShift", "seqPitchRotate", "seqSyncMode")
    }
}
