// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast

class MainActivity : Activity(), Menu.Actions, PanelView.Host, WaspView.Host {

    private lateinit var synth: Synth
    private lateinit var menu: Menu
    private lateinit var panel: PanelView
    private lateinit var waspView: WaspView
    private lateinit var midi: MidiInput
    private var refreshing = false

    private val refresh = object : Runnable {
        override fun run() {
            if (!refreshing) return
            synth.pollNative()
            NativeEngine.waspPoll()
            if (waspView.visibility == View.VISIBLE) {
                waspView.refresh()
                waspView.invalidate()
            } else {
                panel.refreshSeqState()
                panel.invalidate()
            }
            panel.postDelayed(this, 30)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        synth = Synth(applicationContext)
        synth.onMessage = { toast(it) }
        synth.init()
        menu = Menu(synth)
        menu.actions = this
        Wasp.init()
        val gui = GuiAssets(this)
        panel = PanelView(this, synth, menu, gui)
        panel.host = this
        waspView = WaspView(this, synth, gui)
        waspView.host = this
        waspView.visibility = View.GONE
        setContentView(FrameLayout(this).apply {
            addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(waspView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        })
        midi = MidiInput(applicationContext)
        midi.onNote = { note, on -> NativeEngine.waspNote(note, on) }
        if (intent?.getBooleanExtra("wasp", false) == true) showWasp()
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!NativeEngine.startAudio()) toast("Could not open the audio output")
        midi.start()
        refreshing = true
        panel.post(refresh)
    }

    override fun onStop() {
        refreshing = false
        midi.stop()
        NativeEngine.stopAudio()
        super.onStop()
    }

    override fun onPause() {
        synth.saveState()
        super.onPause()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // ── Menu.Actions ─────────────────────────────────────────────────────────
    override fun pickFromList(title: String, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
        if (options.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), selected.coerceIn(-1, options.size - 1)) { d, which ->
                onPick(which)
                d.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askName(title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(initial)
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) onOk(name)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun currentPresetName() = synth.presets.presets.getOrNull(synth.currentProgram)?.name ?: "Init"

    override fun savePreset() {
        AlertDialog.Builder(this)
            .setTitle("Save preset")
            .setMessage("Overwrite \"${currentPresetName()}\" with the current sound?")
            .setPositiveButton("Save") { _, _ -> toast(if (synth.saveCurrentPreset()) "Saved" else "Could not save the preset") }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun newPreset() = askName("New preset", currentPresetName()) {
        if (!synth.createPreset(it)) toast("Could not create the preset")
    }

    override fun renamePreset() = askName("Rename preset", currentPresetName()) {
        if (!synth.renameCurrentPreset(it)) toast("Could not rename the preset")
    }

    override fun deletePreset() {
        AlertDialog.Builder(this)
            .setTitle("Delete preset")
            .setMessage("Delete \"${currentPresetName()}\"?")
            .setPositiveButton("Delete") { _, _ -> if (!synth.deleteCurrentPreset()) toast("Could not delete the preset") }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ── WASP ─────────────────────────────────────────────────────────────────
    override fun showWasp() {
        waspView.refresh()
        waspView.visibility = View.VISIBLE
        panel.visibility = View.GONE
    }

    override fun back() {
        panel.visibility = View.VISIBLE
        waspView.visibility = View.GONE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (waspView.visibility == View.VISIBLE) back()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun showSlotMenu(slot: Int) {
        val full = NativeEngine.waspSlotFull(slot)
        val items = mutableListOf("Store current pattern here")
        if (full) items += listOf("Recall", "Copy", "Add to chain", "Clear")
        items += "Paste"
        AlertDialog.Builder(this)
            .setTitle("Slot ${Wasp.slotName(slot)}" + if (full) "" else " (empty)")
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "Store current pattern here" -> NativeEngine.waspSlotOp(Wasp.SLOT_STORE, slot)
                    "Recall" -> NativeEngine.waspSlotOp(Wasp.SLOT_RECALL, slot)
                    "Copy" -> NativeEngine.waspSlotOp(Wasp.SLOT_COPY, slot)
                    "Paste" -> if (!NativeEngine.waspSlotOp(Wasp.SLOT_PASTE, slot)) toast("Copy a slot first")
                    "Clear" -> NativeEngine.waspSlotOp(Wasp.SLOT_CLEAR, slot)
                    "Add to chain" -> {
                        val chain = NativeEngine.waspChain().toMutableList()
                        if (chain.size < 32) { chain += slot; NativeEngine.waspSetChain(chain.toIntArray()) }
                    }
                }
                waspView.invalidate()
            }
            .show()
    }

    // ── PanelView.Host ───────────────────────────────────────────────────────
    override fun showTuningMenu() {
        val options = mutableListOf("Load .tun file…")
        if (synth.tuningName != null) options += "Reset to 12-TET"
        AlertDialog.Builder(this)
            .setTitle("Tuning" + (synth.tuningName?.let { ": $it" } ?: ""))
            .setItems(options.toTypedArray()) { _, which ->
                if (which == 0) openDocument(REQ_TUNING) else synth.resetTuning()
            }
            .show()
    }

    override fun showGenerateMenu() {
        AlertDialog.Builder(this)
            .setTitle("Generate")
            .setItems(arrayOf("Pattern (pitches + rhythm)", "Pitches only (keep rhythm)", "Rhythm only (keep pitches)")) { _, which ->
                NativeEngine.seqCommand(when (which) {
                    1 -> NativeEngine.CMD_GENERATE_PITCHES
                    2 -> NativeEngine.CMD_GENERATE_RHYTHM
                    else -> NativeEngine.CMD_GENERATE
                })
            }
            .show()
    }

    override fun showOverdriveMenu() {
        AlertDialog.Builder(this)
            .setTitle("Overdrive model")
            .setItems(arrayOf("Choose model…", "Import model (.json)…")) { _, which ->
                if (which == 0) {
                    val p = Params["overdriveModelIndex"]
                    pickFromList("Model", synth.models.names(), synth.get(p).toInt()) { synth.set(p, it.toFloat()) }
                } else openDocument(REQ_MODEL)
            }
            .show()
    }

    private fun openDocument(request: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, request)
        } catch (e: Exception) {
            toast("No file picker available")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        val name = displayName(uri)
        val text = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }?.takeIf { it.size < 8 shl 20 }?.decodeToString()
        } catch (e: Exception) { null }
        if (text == null) { toast("Could not read $name"); return }
        when (requestCode) {
            REQ_TUNING -> synth.loadTuning(name, text)?.let { toast("Tuning not loaded: $it") }
            REQ_MODEL -> {
                val error = synth.importOverdriveModel(name.removeSuffix(".json"), text)
                toast(error?.let { "Model not imported: $it" } ?: "Imported ${name.removeSuffix(".json")}")
            }
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment ?: "file"
    }

    companion object {
        private const val REQ_TUNING = 1
        private const val REQ_MODEL = 2
    }
}
