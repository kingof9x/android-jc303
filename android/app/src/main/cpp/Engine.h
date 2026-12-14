// SPDX-License-Identifier: GPL-3.0-or-later
//
// The JC303 audio engine for Android: a JUCE-free port of the desktop plugin's processor
// (src/JC303.cpp). It drives the same Open303 core, Aciduino sequencer and GuitarML overdrive,
// with the same parameter mappings, so a preset sounds the same on both.

#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <string>
#include <vector>

#include "Params.h"
#include "NeuralOverdrive.h"
#include "Wasp.h"

#include "dsp/open303/rosic_Open303.h"
#include "dsp/tuning/TuningTable.h"
#include "sequencer/AcidSequencer303.h"

namespace jc303
{

class Engine
{
public:
    enum class SeqCommand : int { None = 0, Play, Stop, Generate, Clear, GeneratePitches, GenerateRhythm, Undo, Redo };

    Engine();

    /** Before the stream starts (or after it stopped). */
    void prepare (double sampleRate);

    /** Audio thread. out is interleaved, numChannels >= 1. */
    void process (float* out, int numFrames, int numChannels);

    // ── parameters (any thread) ──────────────────────────────────────────────
    void  setParam (int index, float value);
    float getParam (int index) const;

    // ── MIDI from the UI or a MIDI device (any thread; a lock-free queue to the audio thread) ──
    void pushMidi (uint8_t b0, uint8_t b1, uint8_t b2);

    // ── sequencer ────────────────────────────────────────────────────────────
    void seqCommand (SeqCommand c) { pendingSeqCommand.store ((int) c, std::memory_order_release); }
    AcidSequencer303& sequencer() { return seq; }

    // ── WASP: the alternative sequencer (one of the two plays at a time) ─────
    wasp::Player& waspPlayer() { return wasp; }
    /** Play WASP (stops the Aciduino sequencer) or stop it. */
    void waspTransport (bool play)
    {
        if (play) { waspActive.store (true); pendingSeqCommand.store ((int) SeqCommand::Stop); wasp.requestStart(); }
        else      wasp.requestStop();
    }
    bool isWaspActive() const { return waspActive.load(); }
    /** Off while WASP takes the notes from MIDI input (Arp, root from MIDI). */
    void setNoteThru (bool on) { noteThru.store (on); }

    // ── overdrive models (never the audio thread) ───────────────────────────
    bool loadOverdriveModel (const std::string& json, std::string& error);

    // ── tuning (never the audio thread) ─────────────────────────────────────
    bool loadTuning (const std::string& tunText, const std::string& name, std::string& error);
    void resetTuning();
    bool isCustomTuning() const { return tuningCustom.load(); }

    // ── pattern state, for saving between sessions ──────────────────────────
    std::vector<uint8_t> getPatternData() const;
    bool setPatternData (const std::vector<uint8_t>& data);
    /** A restored pattern already carries its Transpose / Shift / Pitch Rot offsets: mark the current
        values as applied. Call before the audio starts. */
    void markSeqOffsetsApplied();

private:
    void updateOpen303Parameters();
    void setCoreParameter (int index, float value);
    void setDevilMod (bool on);
    void updateModSlot (int index);
    void applySeqCommands();
    void applySeqRewrites();
    void render303 (int begin, int end);
    void renderBlock (int numSamples);
    float p (int index) const { return params[(size_t) index].load (std::memory_order_relaxed); }

    rosic::Open303 open303Core;
    AcidSequencer303 seq;
    wasp::Player wasp;
    std::atomic<bool> waspActive { false }, noteThru { true };

    // overdrive after the VCA (default) and before it (Pre VCA)
    NeuralOverdrive guitarML;
    DryWetMixer overdriveMix;
    Disperser overdriveDisperser;

    class PreVcaOverdrive : public rosic::Open303::PreVcaInsert
    {
    public:
        void prepare (double sampleRate);
        void process (double* x, int numSamples) override;
        NeuralOverdrive amp;
        DryWetMixer mix;
        Disperser disperser;
    private:
        float buffer[rosic::Open303::maxBlockSize] {};
    } preVcaOverdrive;

    std::array<std::atomic<float>, NUM_PARAMS> params;
    std::atomic<bool> parametersNeedUpdate { true };

    double sampleRate = 48000.0;
    double decayMin = 200.0, decayMax = 2000.0;

    static constexpr int maxFrames = 4096;
    std::vector<float> mono;

    struct PendingNote
    {
        Acid303EventType type;
        uint8_t note, velocity;
        int sampleOffset;
        bool mute, hammer, reverse;
        double gateSamples;
    };
    static constexpr int kPendingMax = 64;
    PendingNote pendingNotes[kPendingMax];
    int pendingCount = 0;
    std::atomic<bool> sequencerMuted { false };
    std::atomic<int> pendingSeqCommand { 0 };

    // MIDI input ring buffer (single consumer: the audio thread; producers serialised by a spin lock)
    struct MidiEvent { uint8_t b0, b1, b2; };
    static constexpr int kMidiQueueSize = 1024;
    std::array<MidiEvent, kMidiQueueSize> midiQueue {};
    std::atomic<int> midiWrite { 0 }, midiRead { 0 };
    juce::SpinLock midiWriteLock;
    juce::MidiBuffer midiIn;

    // rec-mode live state (audio thread)
    int recHeldNote = -1;
    bool sustainArmed = true, recWasOn = false;

    void resetSeqOffsets (int mask);
    enum SeqOffset : int { OffsetTranspose = 1, OffsetShift = 2, OffsetPitchRotate = 4 };
    int appliedTranspose = 0, appliedShift = 0, appliedPitchRotate = 0;   // audio thread

    std::atomic<bool> tuningCustom { false };
};

} // namespace jc303
