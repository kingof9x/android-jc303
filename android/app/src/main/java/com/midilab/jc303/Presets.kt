// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * JSON presets, one file per sound, as on the desktop (src/Presets.cpp): banks are folders under
 * <app files>/presets, "factory" is seeded from the app's assets on first run, init.json sorts first
 * and the rest in natural file-name order. Every edit is written atomically and reloads the bank.
 */
class Preset(
    val name: String,
    val values: Map<String, Any>,
    val modKnob1: String = "filterMorph",
    val modKnob2: String = "filterFm",
    val file: File? = null,
)

class PresetManager(private val context: Context) {
    val root = File(context.filesDir, "presets")
    var bank = "factory"
        private set
    var presets: List<Preset> = emptyList()
        private set

    fun banks(): List<String> {
        val others = root.listFiles()?.filter { it.isDirectory && it.name != "factory" }?.map { it.name }?.sorted() ?: emptyList()
        return listOf("factory") + others
    }

    fun bankDir(name: String = bank) = File(root, name)

    fun ensureFactory() {
        val dir = bankDir("factory")
        if (!dir.isDirectory) {
            dir.mkdirs()
            val assets = context.assets
            for (name in assets.list("presets/factory") ?: emptyArray()) {
                if (!name.endsWith(".json")) continue
                assets.open("presets/factory/$name").use { input ->
                    File(dir, name).outputStream().use { input.copyTo(it) }
                }
            }
        }
        loadBank(bank)
    }

    fun loadBank(name: String) {
        bank = if (bankDir(name).isDirectory) name else "factory"
        val list = bankDir().listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { readPreset(it) } ?: emptyList()
        presets = list.sortedWith { a, b ->
            val ia = a.file?.nameWithoutExtension == "init"
            val ib = b.file?.nameWithoutExtension == "init"
            when {
                ia && !ib -> -1
                ib && !ia -> 1
                else -> naturalCompare(a.file?.nameWithoutExtension ?: "", b.file?.nameWithoutExtension ?: "")
            }
        }.ifEmpty { listOf(Preset("Open303 Clean", emptyMap())) }
    }

    fun readPreset(file: File): Preset? = try {
        val obj = JSONObject(file.readText())
        val values = mutableMapOf<String, Any>()
        obj.optJSONObject("values")?.let { v -> v.keys().forEach { k -> values[k] = v.get(k) } }
        Preset(
            obj.optString("name", file.nameWithoutExtension),
            values,
            obj.optString("modKnob1", "filterMorph"),
            obj.optString("modKnob2", "filterFm"),
            file,
        )
    } catch (e: Exception) {
        null
    }

    /** The plain value a preset gives a parameter, or its default (every sound param not listed resets). */
    fun valueFor(preset: Preset, param: Param): Float {
        val v = preset.values[param.id] ?: return param.default
        return when (v) {
            is String -> param.choices.indexOf(v).takeIf { it >= 0 }?.toFloat() ?: param.default
            is Boolean -> if (v) 1f else 0f
            is Number -> param.clamp(v.toFloat())
            else -> param.default
        }
    }

    fun capture(name: String, values: (Param) -> Float, knob1: String, knob2: String): JSONObject {
        val obj = JSONObject()
        obj.put("name", name)
        obj.put("modKnob1", knob1)
        obj.put("modKnob2", knob2)
        val v = JSONObject()
        for (p in Params.all) {
            if (!Params.isPresetParameter(p.id)) continue
            val x = values(p)
            when (p.type) {
                ParamType.CHOICE -> v.put(p.id, p.valueText(x))
                ParamType.BOOL -> v.put(p.id, x >= 0.5f)
                ParamType.INT -> v.put(p.id, Math.round(x))
                ParamType.FLOAT -> v.put(p.id, x.toDouble())
            }
        }
        obj.put("values", v)
        return obj
    }

    private fun writeAtomic(target: File, json: JSONObject): Boolean = try {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(json.toString(2))
        tmp.renameTo(target)
    } catch (e: Exception) {
        false
    }

    fun save(index: Int, json: JSONObject): Boolean {
        val current = presets.getOrNull(index) ?: return false
        val target = current.file ?: File(bankDir(), presetFileName(current.name))
        json.put("name", current.name)
        val ok = writeAtomic(target, json)
        loadBank(bank)
        return ok
    }

    /** Returns the new preset's index, or -1. */
    fun create(name: String, json: JSONObject): Int {
        val used = uniqueName(name.trim())
        json.put("name", used)
        if (!writeAtomic(File(bankDir(), presetFileName(used)), json)) return -1
        loadBank(bank)
        return presets.indexOfFirst { it.name == used }
    }

    fun rename(index: Int, newName: String): Int {
        val current = presets.getOrNull(index) ?: return -1
        val file = current.file ?: return -1
        if (newName.trim() == current.name) return index
        val used = uniqueName(newName.trim())
        val json = JSONObject(file.readText())
        json.put("name", used)
        val target = File(bankDir(), presetFileName(used))
        if (!writeAtomic(target, json)) return -1
        if (target.absolutePath != file.absolutePath) file.delete()
        loadBank(bank)
        return presets.indexOfFirst { it.name == used }
    }

    fun delete(index: Int): Int {
        val current = presets.getOrNull(index) ?: return -1
        val file = current.file ?: return -1
        file.delete()
        loadBank(bank)
        return minOf(index, presets.size - 1)
    }

    private fun uniqueName(base: String): String {
        val names = presets.map { it.name }.toSet()
        val files = bankDir().list()?.toSet() ?: emptySet()
        fun free(n: String) = n !in names && presetFileName(n) !in files
        if (free(base)) return base
        var i = 1
        while (!free("$base ($i)")) i++
        return "$base ($i)"
    }

    companion object {
        /** "Dice Acid" -> "dice_acid.json", as the desktop names files. */
        fun presetFileName(name: String): String {
            var file = name.lowercase().map { c ->
                if (c == '_' || c == '-' || c in 'a'..'z' || c in '0'..'9') c else '_'
            }.joinToString("")
            file = file.trim('_')
            while (file.contains("__")) file = file.replace("__", "_")
            if (file.isEmpty()) file = "preset"
            return "$file.json"
        }

        fun naturalCompare(a: String, b: String): Int {
            val re = Regex("(\\d+)|(\\D+)")
            val pa = re.findAll(a.lowercase()).map { it.value }.toList()
            val pb = re.findAll(b.lowercase()).map { it.value }.toList()
            for (i in 0 until minOf(pa.size, pb.size)) {
                val x = pa[i]
                val y = pb[i]
                val c = if (x[0].isDigit() && y[0].isDigit()) {
                    x.toBigInteger().compareTo(y.toBigInteger())
                } else x.compareTo(y)
                if (c != 0) return c
            }
            return pa.size - pb.size
        }
    }
}
