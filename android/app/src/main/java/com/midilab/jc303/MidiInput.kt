// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.content.Context
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper

/**
 * Opens every MIDI source on the system (USB, Bluetooth already paired, virtual) and feeds
 * its messages into the engine, like the desktop plugin's MIDI input: notes, pitch bend,
 * CCs and MIDI clock / start / stop / continue.
 */
class MidiInput(private val context: Context) {
    private val manager: MidiManager? =
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_MIDI))
            context.getSystemService(Context.MIDI_SERVICE) as? MidiManager else null
    private val handler = Handler(Looper.getMainLooper())
    private val open = HashMap<Int, Pair<MidiDevice, List<Pair<MidiOutputPort, MidiReceiver>>>>()

    /** One parser per port, so running status from two devices never interleaves. */
    /** Note on / off, on the main thread (WASP's arp and root-from-MIDI). */
    var onNote: ((note: Int, on: Boolean) -> Unit)? = null

    private inner class Parser : MidiReceiver() {
        private var status = 0
        private val data = IntArray(2)
        private var count = 0

        override fun onSend(msg: ByteArray, offset: Int, length: Int, timestamp: Long) {
            for (i in offset until offset + length) {
                val b = msg[i].toInt() and 0xff
                when {
                    b >= 0xf8 -> NativeEngine.pushMidi(b, 0, 0)          // realtime: clock, start, stop...
                    b >= 0xf0 -> { status = 0; count = 0 }                 // system common / sysex: ignore
                    b >= 0x80 -> { status = b; count = 0 }
                    status != 0 -> {
                        data[count++] = b
                        val needed = when (status and 0xf0) { 0xc0, 0xd0 -> 1; else -> 2 }
                        if (count == needed) {
                            NativeEngine.pushMidi(status, data[0], if (needed == 2) data[1] else 0)
                            val kind = status and 0xf0
                            if (kind == 0x90 || kind == 0x80) {
                                val note = data[0]
                                val on = kind == 0x90 && data[1] > 0
                                handler.post { onNote?.invoke(note, on) }
                            }
                            count = 0                                    // running status
                        }
                    }
                }
            }
        }
    }

    private val callback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) = openDevice(device)
        override fun onDeviceRemoved(device: MidiDeviceInfo) = closeDevice(device.id)
    }

    fun start() {
        val m = manager ?: return
        @Suppress("DEPRECATION")
        m.devices.forEach { openDevice(it) }
        @Suppress("DEPRECATION")
        m.registerDeviceCallback(callback, handler)
    }

    fun stop() {
        manager?.unregisterDeviceCallback(callback)
        open.keys.toList().forEach { closeDevice(it) }
    }

    private fun openDevice(info: MidiDeviceInfo) {
        val m = manager ?: return
        if (info.outputPortCount == 0 || open.containsKey(info.id)) return
        m.openDevice(info, { device ->
            if (device == null) return@openDevice
            val ports = (0 until info.outputPortCount).mapNotNull { device.openOutputPort(it) }
                .map { port -> Parser().also { port.connect(it) }.let { port to it } }
            open[info.id] = device to ports
        }, handler)
    }

    private fun closeDevice(id: Int) {
        val (device, ports) = open.remove(id) ?: return
        ports.forEach { (port, parser) -> runCatching { port.disconnect(parser); port.close() } }
        runCatching { device.close() }
    }
}
