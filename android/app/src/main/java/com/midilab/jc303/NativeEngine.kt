// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

/** The native JC303 engine (android/app/src/main/cpp/jni_bridge.cpp). One per process. */
object NativeEngine {
    init {
        System.loadLibrary("jc303")
    }

    // sequencer commands, as Engine::SeqCommand
    const val CMD_PLAY = 1
    const val CMD_STOP = 2
    const val CMD_GENERATE = 3
    const val CMD_CLEAR = 4
    const val CMD_GENERATE_PITCHES = 5
    const val CMD_GENERATE_RHYTHM = 6
    const val CMD_UNDO = 7
    const val CMD_REDO = 8

    // step flags for setStepFlag
    const val FLAG_REST = 0
    const val FLAG_ACCENT = 1
    const val FLAG_SLIDE = 2
    const val FLAG_TIE = 3
    const val FLAG_MUTE = 4
    const val FLAG_HAMMER = 5
    const val FLAG_REVERSE = 6

    /** Layout of getSeqState's array (see jni_bridge.cpp). */
    const val SEQ_STATE_SIZE = 21
    const val STATE_CURRENT_STEP = 16
    const val STATE_PITCH_PLAYHEAD = 17
    const val STATE_LENGTH = 18
    const val STATE_FLAGS = 19
    const val STATE_REC_STEP = 20

    @JvmStatic external fun paramIds(): Array<String>
    @JvmStatic external fun startAudio(): Boolean
    @JvmStatic external fun stopAudio()
    @JvmStatic external fun sampleRate(): Int
    @JvmStatic external fun setParam(index: Int, value: Float)
    @JvmStatic external fun getParam(index: Int): Float
    @JvmStatic external fun pushMidi(b0: Int, b1: Int, b2: Int)
    @JvmStatic external fun seqCommand(command: Int)
    @JvmStatic external fun getSeqState(out: IntArray)
    @JvmStatic external fun setStepFlag(step: Int, flag: Int, on: Boolean)
    @JvmStatic external fun setStepNote(step: Int, note: Int)
    @JvmStatic external fun setRecState(on: Boolean, step: Int)
    @JvmStatic external fun setRecStep(step: Int)
    @JvmStatic external fun recNoteKeepFlags(note: Int)
    @JvmStatic external fun recRest()
    @JvmStatic external fun setReversePlayback(on: Boolean)
    /** null on success, else the error. Blocks briefly: call off the UI thread. */
    @JvmStatic external fun loadOverdriveModel(json: String): String?
    /** null on success, else the error. */
    @JvmStatic external fun loadTuning(text: String, name: String): String?
    @JvmStatic external fun resetTuning()
    @JvmStatic external fun getPattern(): ByteArray
    @JvmStatic external fun setPattern(data: ByteArray): Boolean
    @JvmStatic external fun markSeqOffsetsApplied()

    // ── WASP sequencer (UI thread) ──────────────────────────────────────────
    @JvmStatic external fun waspParamIds(): Array<String>
    @JvmStatic external fun waspScaleNames(): Array<String>
    @JvmStatic external fun waspDivisionNames(): Array<String>
    @JvmStatic external fun waspGet(param: Int): Int
    @JvmStatic external fun waspSet(param: Int, value: Int)
    @JvmStatic external fun waspGenerate()
    @JvmStatic external fun waspLocked(layer: Int): Boolean
    @JvmStatic external fun waspSetLock(layer: Int, on: Boolean)
    @JvmStatic external fun waspStep(layer: Int, step: Int): Int
    @JvmStatic external fun waspSetStep(layer: Int, step: Int, value: Int)
    @JvmStatic external fun waspRendered(out: IntArray)
    @JvmStatic external fun waspPlayState(out: IntArray)
    @JvmStatic external fun waspTransport(play: Boolean)
    @JvmStatic external fun waspSlotFull(slot: Int): Boolean
    @JvmStatic external fun waspSlotOp(op: Int, slot: Int): Boolean
    @JvmStatic external fun waspChain(): IntArray
    @JvmStatic external fun waspSetChain(chain: IntArray)
    @JvmStatic external fun waspChainPlay(on: Boolean)
    @JvmStatic external fun waspNote(note: Int, on: Boolean)
    @JvmStatic external fun waspPoll()
    @JvmStatic external fun waspSave(): ByteArray
    @JvmStatic external fun waspLoad(data: ByteArray): Boolean
}
