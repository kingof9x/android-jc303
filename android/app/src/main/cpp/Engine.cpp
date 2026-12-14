// SPDX-License-Identifier: GPL-3.0-or-later
#include "Engine.h"

#include <cmath>
#include <cstring>
#include <type_traits>

#include "dsp/tuning/TuningFileLoader.h"

using namespace rosic;

namespace jc303
{

namespace
{
// Same mappings as src/JC303.cpp, so the knobs mean the same thing on both
double decayMs (double v)       { return linToLin (v, 0.0, 1.0, 30.0, 3000.0); }
double attackMs (double v)      { return linToExp (v, 0.0, 1.0, 0.3, 3000.0); }
double slideMs (double v)       { return linToLin (v, 0.0, 1.0, 2.0, 360.0); }
double lfoRateHz (double v)     { return linToExp (v, 0.0, 1.0, 0.1, 20.0); }
double feedbackHpfHz (double v) { return linToExp (v, 0.0, 1.0, 350.0, 100.0); }
double accentSweepMs (double v) { return linToExp (v, 0.0, 1.0, 15.0, 2000.0); }

constexpr float bipolarDetentZone = 0.05f;
float bipolarDetent (float v)
{
    const float a = std::abs (v);
    return a < bipolarDetentZone ? 0.0f : std::copysign ((a - bipolarDetentZone) / (1.0f - bipolarDetentZone), v);
}
float tuningCents (float v) { return 700.0f * bipolarDetent (v); }

AcidSequencer303::SyncMode syncModeFor (float v)
{
    // the Android app has no host: 0 = Internal, 1 = Midi Clock
    return v > 0.5f ? AcidSequencer303::SyncMode::MidiClock : AcidSequencer303::SyncMode::Internal;
}
} // namespace

Engine::Engine()
{
    for (auto& v : params)
        v.store (0.0f);

    seq.onNoteEvent = [this] (const Acid303Event& ev)
    {
        if (pendingCount < kPendingMax)
            pendingNotes[pendingCount++] = { ev.type, ev.note, ev.velocity, ev.sampleOffset,
                                             ev.mute, ev.hammer, ev.reverse, ev.gateSamples };
    };
    mono.resize (maxFrames);
}

void Engine::prepare (double newSampleRate)
{
    sampleRate = newSampleRate;
    open303Core.setSampleRate (sampleRate);
    guitarML.prepare (sampleRate);
    wasp.prepare (sampleRate);
    overdriveMix.prepare (sampleRate);
    overdriveDisperser.prepare (sampleRate);
    preVcaOverdrive.prepare (sampleRate);

    seq.prepare (sampleRate, 960.0);
    seq.setSyncMode (syncModeFor (p (P_SEQ_SYNC_MODE)));
    seq.setStartMode ((AcidSequencer303::StartMode) (int) p (P_SEQ_START_MODE));
    seq.setTempo (p (P_SEQ_TEMPO));
    seq.setTrackLength ((uint8_t) std::lround (p (P_SEQ_LENGTH)));
    pendingCount = 0;
    recHeldNote = -1;
    sustainArmed = true;
    recWasOn = false;
    parametersNeedUpdate.store (true);
}

void Engine::PreVcaOverdrive::prepare (double sr)
{
    amp.prepare (sr);
    mix.prepare (sr);
    disperser.prepare (sr);
}

void Engine::PreVcaOverdrive::process (double* x, int numSamples)
{
    for (int i = 0; i < numSamples; ++i)
        buffer[i] = (float) x[i];
    disperser.process (buffer, numSamples);
    mix.pushDrySamples (buffer, numSamples);
    amp.process (buffer, numSamples);
    mix.mixWetSamples (buffer, numSamples);
    for (int i = 0; i < numSamples; ++i)
        x[i] = buffer[i];
}

//==============================================================================
void Engine::setParam (int index, float value)
{
    if (index < 0 || index >= NUM_PARAMS || ! std::isfinite (value))
        return;
    params[(size_t) index].store (value, std::memory_order_relaxed);

    switch (index)
    {
        // the sequencer's own setters are thread safe (atomics / its data lock)
        case P_SEQ_LENGTH:     seq.setTrackLength ((uint8_t) std::lround (value)); return;
        case P_SEQ_SYNC_MODE:  seq.setSyncMode (syncModeFor (value)); return;
        case P_SEQ_START_MODE: seq.setStartMode ((AcidSequencer303::StartMode) (int) value); return;
        case P_SEQ_TEMPO:      seq.setTempo (value); return;
        // read on the audio thread each block, or only used by the UI / generator
        case P_SEQ_TRANSPOSE: case P_SEQ_SHIFT: case P_SEQ_PITCH_ROTATE: case P_SEQ_PITCH_LENGTH:
        case P_SEQ_SWING: case P_SEQ_CPU_TIMING:
        case P_SEQ_GEN_FILL: case P_SEQ_GEN_ACCENT: case P_SEQ_GEN_SLIDE: case P_SEQ_GEN_TIE:
        case P_NUMBER_OF_TONES: case P_LOWER_NOTE: case P_RANGE_NOTE:
        case P_OVERDRIVE_MODEL_INDEX:   // the UI loads the model itself (loadOverdriveModel)
            return;
        default:
            parametersNeedUpdate.store (true, std::memory_order_release);
    }
}

float Engine::getParam (int index) const
{
    return (index >= 0 && index < NUM_PARAMS) ? p (index) : 0.0f;
}

void Engine::pushMidi (uint8_t b0, uint8_t b1, uint8_t b2)
{
    juce::SpinLock::ScopedLockType lock (midiWriteLock);
    const int w = midiWrite.load (std::memory_order_relaxed);
    const int next = (w + 1) % kMidiQueueSize;
    if (next == midiRead.load (std::memory_order_acquire))
        return;   // full: drop
    midiQueue[(size_t) w] = { b0, b1, b2 };
    midiWrite.store (next, std::memory_order_release);
}

bool Engine::loadOverdriveModel (const std::string& json, std::string& error)
{
    std::string error2;
    const bool ok = guitarML.loadModel (json, error);
    if (ok)
        preVcaOverdrive.amp.loadModel (json, error2);
    parametersNeedUpdate.store (true);
    return ok;
}

bool Engine::loadTuning (const std::string& tunText, const std::string& name, std::string& error)
{
    auto result = TuningFileLoader::parseTun (tunText);
    if (! result.ok)
    {
        error = result.error;
        return false;
    }
    open303Core.installPitchMap (result.table.getFrequencies());
    tuningCustom.store (true);
    (void) name;
    return true;
}

void Engine::resetTuning()
{
    TuningTable table;
    table.setEqualTemperament (440.0);
    open303Core.installPitchMap (table.getFrequencies());
    tuningCustom.store (false);
}

std::vector<uint8_t> Engine::getPatternData() const
{
    static_assert (std::is_trivially_copyable_v<TrackData303>);
    std::vector<uint8_t> out (sizeof (TrackData303));
    TrackData303 copy = seq.getTrackData();
    std::memcpy (out.data(), &copy, sizeof (TrackData303));
    return out;
}

bool Engine::setPatternData (const std::vector<uint8_t>& data)
{
    if (data.size() != sizeof (TrackData303))
        return false;
    TrackData303 track;
    std::memcpy (&track, data.data(), sizeof (TrackData303));
    seq.loadTrackData (track);
    return true;
}

void Engine::markSeqOffsetsApplied()
{
    appliedTranspose = (int) std::lround (p (P_SEQ_TRANSPOSE));
    appliedShift = (int) std::lround (p (P_SEQ_SHIFT));
    appliedPitchRotate = (int) std::lround (p (P_SEQ_PITCH_ROTATE));
}

//==============================================================================
void Engine::updateOpen303Parameters()
{
    setCoreParameter (P_WAVEFORM, p (P_WAVEFORM));
    setCoreParameter (P_TUNING, p (P_TUNING));
    setCoreParameter (P_CUTOFF, p (P_CUTOFF));
    setCoreParameter (P_RESONANCE, p (P_RESONANCE));
    setCoreParameter (P_ENVMOD, p (P_ENVMOD));
    setCoreParameter (P_ACCENT, p (P_ACCENT));
    setCoreParameter (P_VOLUME, p (P_VOLUME));
    setCoreParameter (P_REVERSE_GATE, p (P_REVERSE_GATE));
    // setDevilMod sets the decay range, so it runs before DECAY
    setDevilMod (p (P_SWITCH_MOD) > 0.5f);
    setCoreParameter (P_DECAY, p (P_DECAY));
    setCoreParameter (P_OVERDRIVE_LEVEL, p (P_OVERDRIVE_LEVEL));
    setCoreParameter (P_OVERDRIVE_DRY_WET, p (P_OVERDRIVE_DRY_WET));
    setCoreParameter (P_OVERDRIVE_DISPERSE, p (P_OVERDRIVE_DISPERSE));
}

void Engine::setCoreParameter (int index, float value)
{
    if (! std::isfinite (value))
        return;

    switch (index)
    {
        case P_WAVEFORM:     open303Core.setWaveform (linToLin (value, 0.0, 1.0, 0.0, 1.0)); break;
        case P_TUNING:       open303Core.setTuning (440.0 * std::pow (2.0, tuningCents (value) / 1200.0)); break;
        case P_CUTOFF:       open303Core.setCutoff (linToExp (value, 0.0, 1.0, Open303::CUTOFF_KNOB_MIN, Open303::CUTOFF_KNOB_MAX)); break;
        case P_RESONANCE:    open303Core.setResonance (linToLin (value, 0.0, 1.0, 0.0, 100.0)); break;
        case P_ENVMOD:       open303Core.setEnvMod (linToLin (value, 0.0, 1.0, 0.0, 100.0)); break;
        case P_DECAY:        open303Core.setDecay (linToExp (value, 0.0, 1.0, decayMin, decayMax)); break;
        case P_ACCENT:       open303Core.setAccent (linToLin (value, 0.0, 1.0, 0.0, 100.0)); break;
        case P_VOLUME:       open303Core.setVolume (linToLin (value, 0.0, 1.0, -60.0, 0.0)); break;
        case P_REVERSE_GATE: open303Core.setReverseGate (linToLin (value, 0.0, 1.0, 0.0, 1.0)); break;

        case P_OVERDRIVE_LEVEL:
            guitarML.setDriver (value);
            preVcaOverdrive.amp.setDriver (value);
            break;
        case P_OVERDRIVE_DRY_WET:
            overdriveMix.setWetMixProportion (value);
            preVcaOverdrive.mix.setWetMixProportion (value);
            break;
        case P_OVERDRIVE_DISPERSE:
            overdriveDisperser.setAmount (value);
            preVcaOverdrive.disperser.setAmount (value);
            break;

        case P_NORMAL_DECAY:    open303Core.setAmpDecay (decayMs (value)); break;
        case P_ACCENT_DECAY:    open303Core.setAccentDecay (decayMs (value)); break;
        case P_ACCENT_SWEEP:    open303Core.setAccentSweep (accentSweepMs (value)); break;
        case P_FEEDBACK_FILTER: open303Core.setFeedbackHighpass (feedbackHpfHz (value)); break;
        case P_SOFT_ATTACK:     open303Core.setNormalAttack (attackMs (value)); break;
        case P_SLIDE_TIME:      open303Core.setSlideTime (slideMs (value)); break;
        case P_SQR_DRIVER:
            open303Core.setTanhShaperDrive (linToLin (value, 0.0, 1.0, 25.0, 80.0));
            open303Core.setPulseSag (Open303::sagForSquareDrive (value));
            break;
        case P_FILTER_DRIVE:    open303Core.setFilterDrive (linToLin (value, 0.0, 1.0, 0.0, 16.0)); break;
        case P_FILTER_MORPH:    open303Core.setFilterMode (value); break;
        case P_BASS_COMP:       open303Core.setPassbandCompensation (value); break;
        case P_FILTER_FM:       open303Core.setFilterFmDepth (value); break;
        case P_RES_TRIM:        open303Core.setResonanceTrim (linToLin (value, 0.0, 1.0, 0.85, 1.15)); break;
        case P_FILTER_QUALITY:  open303Core.setFilterHiFi (value > 0.5f); break;
        case P_FILTER_TENSION:  open303Core.setFilterTension (bipolarDetent (value)); break;
        case P_FILTER_BIAS:     open303Core.setFilterBias (value); break;
        case P_FILTER_RAIL:     open303Core.setFilterRail (value); break;

        case P_LFO_WAVEFORM:    open303Core.setLfoWaveform ((int) value); break;
        case P_LFO_RATE:        open303Core.setLfoRate (lfoRateHz (value)); break;
        case P_LFO_DEPTH:       open303Core.setLfoDepth (value); break;
        case P_LFO_DESTINATION: open303Core.setLfoDestination ((int) value); break;
        case P_LFO_PHASE:       open303Core.setLfoPhase (value); break;
        case P_LFO_SYNC:        open303Core.setLfoKeySync (value > 0.5f); break;
        case P_LFO_CONTOUR:     open303Core.setLfoContour (value); break;

        case P_SUB_OSC_GAIN:    open303Core.setSubOscGain (value); break;
        case P_SUB_OSC_BLEND:   open303Core.setSubOscBlend (value); break;
        case P_SUPER_DETUNE:    open303Core.setSuperDetune (value); break;
        case P_SUPER_MIX:       open303Core.setSuperMix (value); break;
        case P_SHAPE_DRIFT:     open303Core.setPhaseshaperDrift (value); break;
        case P_SHAPER_SPLIT:    open303Core.setPhaseshaperSplit (value); break;
        default: break;
    }
}

void Engine::setDevilMod (bool on)
{
    if (on)
    {
        decayMin = 30.0;
        decayMax = 3000.0;
        setCoreParameter (P_DECAY, p (P_DECAY));
        for (int id : { P_NORMAL_DECAY, P_ACCENT_DECAY, P_ACCENT_SWEEP, P_FEEDBACK_FILTER, P_SOFT_ATTACK,
                        P_SLIDE_TIME, P_SQR_DRIVER })
            setCoreParameter (id, p (id));
        open303Core.setFilterType (static_cast<dfl::FilterType> ((int) p (P_FILTER_TYPE)));
        open303Core.setSquareModel (static_cast<SquareModel> ((int) p (P_SQUARE_MODEL)));
        for (int id : { P_FILTER_DRIVE, P_FILTER_MORPH, P_BASS_COMP, P_FILTER_FM, P_RES_TRIM, P_FILTER_QUALITY,
                        P_FILTER_TENSION, P_FILTER_BIAS, P_FILTER_RAIL, P_SUB_OSC_GAIN, P_SUB_OSC_BLEND })
            setCoreParameter (id, p (id));
        open303Core.setOscModel (static_cast<OscModel> ((int) p (P_OSC_MODEL)));
        open303Core.setJunoWaveform ((int) p (P_JUNO_WAVE));
        open303Core.setPhaseshaperMode ((int) p (P_SHAPER_MODE));
        for (int id : { P_SUPER_DETUNE, P_SUPER_MIX, P_SHAPE_DRIFT, P_SHAPER_SPLIT, P_LFO_WAVEFORM, P_LFO_RATE,
                        P_LFO_DEPTH, P_LFO_DESTINATION, P_LFO_PHASE, P_LFO_SYNC, P_LFO_CONTOUR })
            setCoreParameter (id, p (id));
        for (int i = 0; i < 3; ++i)
            updateModSlot (i);
        open303Core.setLfoOn (true);
        open303Core.setCircuitPulseShape (true);
    }
    else
    {
        open303Core.setFilterType (dfl::FILTER_TEEBEE);
        open303Core.setSquareModel (SQUARE_OPEN303);
        open303Core.setOscModel (OSC_TB303);
        open303Core.setLfoOn (false);
        open303Core.setCircuitPulseShape (false);
        decayMin = 200.0;
        decayMax = 2000.0;
        setCoreParameter (P_DECAY, p (P_DECAY));
        open303Core.setAmpDecay (1230.0);
        open303Core.setAccentDecay (200.0);
        open303Core.setAccentSweep (15.0);
        open303Core.setFeedbackHighpass (150.0);
        open303Core.setNormalAttack (3.0);
        open303Core.setSlideTime (60.0);
        open303Core.setTanhShaperDrive (36.9);
        open303Core.setSubOscGain (0.0);
    }
}

void Engine::updateModSlot (int index)
{
    // UI slot 2 (index 0) is hardwired to the envelope source and has no source parameter
    static constexpr int sources[3] = { -1, P_MOD_SLOT3_SOURCE, P_MOD_SLOT4_SOURCE };
    static constexpr int dests[3]   = { P_MOD_SLOT2_DEST, P_MOD_SLOT3_DEST, P_MOD_SLOT4_DEST };
    static constexpr int amounts[3] = { P_MOD_SLOT2_AMOUNT, P_MOD_SLOT3_AMOUNT, P_MOD_SLOT4_AMOUNT };
    open303Core.setModSlot (index + 1,
                            index == 0 ? MOD_SRC_ENV : (int) p (sources[index]),
                            (int) p (dests[index]),
                            p (amounts[index]));
}

//==============================================================================
void Engine::resetSeqOffsets (int mask)
{
    // a new or cleared pattern starts its offsets at 0; the UI reads the params back
    if (mask & OffsetTranspose)   { params[P_SEQ_TRANSPOSE].store (0.0f);    appliedTranspose = 0; }
    if (mask & OffsetShift)       { params[P_SEQ_SHIFT].store (0.0f);        appliedShift = 0; }
    if (mask & OffsetPitchRotate) { params[P_SEQ_PITCH_ROTATE].store (0.0f); appliedPitchRotate = 0; }
}

void Engine::applySeqRewrites()
{
    const int transpose = (int) std::lround (p (P_SEQ_TRANSPOSE));
    while (appliedTranspose != transpose)
    {
        const int dir = transpose > appliedTranspose ? 1 : -1;
        if (! seq.transposeNotes (dir))
            break;
        appliedTranspose += dir;
    }

    const int len = seq.getTrackLength();

    const int shift = (int) std::lround (p (P_SEQ_SHIFT));
    if (const int turn = AcidSequencer303::shortestTurn (shift - appliedShift, len); turn != 0)
        seq.shiftSteps (turn);
    appliedShift = shift;

    const int rotate = (int) std::lround (p (P_SEQ_PITCH_ROTATE));
    if (const int turn = AcidSequencer303::shortestTurn (rotate - appliedPitchRotate, len); turn != 0)
        seq.rotatePitches (turn);
    appliedPitchRotate = rotate;
}

void Engine::applySeqCommands()
{
    const int cmd = pendingSeqCommand.exchange (0, std::memory_order_acq_rel);
    if (cmd == 0)
        return;

    auto silence = [this] { for (int i = 0; i <= 127; ++i) open303Core.noteOn (i, 0, 0); };
    const auto u8 = [this] (int id) { return (uint8_t) std::lround (p (id)); };

    switch ((SeqCommand) cmd)
    {
        case SeqCommand::Play:
            if (waspActive.exchange (false))
                wasp.requestStop();
            seq.start();
            break;
        case SeqCommand::Stop: seq.stop(); break;
        case SeqCommand::Clear:
            seq.pushUndo();
            seq.clearTrack();
            resetSeqOffsets (OffsetTranspose | OffsetShift | OffsetPitchRotate);
            break;
        case SeqCommand::Generate:
            seq.pushUndo();
            sequencerMuted.store (true);
            silence();
            seq.acidRandomize (u8 (P_SEQ_GEN_FILL), u8 (P_SEQ_GEN_ACCENT), u8 (P_SEQ_GEN_SLIDE), u8 (P_SEQ_GEN_TIE),
                               u8 (P_NUMBER_OF_TONES), u8 (P_LOWER_NOTE), u8 (P_RANGE_NOTE));
            resetSeqOffsets (OffsetTranspose | OffsetShift | OffsetPitchRotate);
            sequencerMuted.store (false);
            break;
        case SeqCommand::GeneratePitches:
            seq.pushUndo();
            sequencerMuted.store (true);
            silence();
            seq.randomizePitches (u8 (P_NUMBER_OF_TONES), u8 (P_LOWER_NOTE), u8 (P_RANGE_NOTE));
            resetSeqOffsets (OffsetTranspose | OffsetPitchRotate);
            sequencerMuted.store (false);
            break;
        case SeqCommand::GenerateRhythm:
            seq.pushUndo();
            sequencerMuted.store (true);
            silence();
            seq.randomizeRhythm (u8 (P_SEQ_GEN_FILL), u8 (P_SEQ_GEN_ACCENT), u8 (P_SEQ_GEN_SLIDE), u8 (P_SEQ_GEN_TIE));
            resetSeqOffsets (OffsetShift | OffsetPitchRotate);
            sequencerMuted.store (false);
            break;
        case SeqCommand::Undo:
        case SeqCommand::Redo:
            sequencerMuted.store (true);
            silence();
            if ((SeqCommand) cmd == SeqCommand::Undo) seq.undo();
            else                                      seq.redo();
            sequencerMuted.store (false);
            break;
        case SeqCommand::None:
        default: break;
    }
}

void Engine::render303 (int begin, int end)
{
    const bool preVca = p (P_SWITCH_OVERDRIVE) > 0.5f && p (P_OVERDRIVE_PRE_VCA) > 0.5f;
    open303Core.setPreVcaInsert (preVca ? &preVcaOverdrive : nullptr);

    double block[Open303::maxBlockSize];
    for (int s = begin; s < end; s += Open303::maxBlockSize)
    {
        const int n = std::min (Open303::maxBlockSize, end - s);
        open303Core.renderBlock (block, n);
        for (int i = 0; i < n; ++i)
            mono[(size_t) (s + i)] = (float) block[i];
    }
}

void Engine::renderBlock (int numSamples)
{
    // drain the MIDI queue into this block (all at its start)
    midiIn.clear();
    for (int r = midiRead.load (std::memory_order_relaxed); r != midiWrite.load (std::memory_order_acquire);
         r = (r + 1) % kMidiQueueSize)
    {
        const auto& e = midiQueue[(size_t) r];
        midiIn.addEvent (juce::MidiMessage (e.b0, e.b1, e.b2), 0);
        midiRead.store ((r + 1) % kMidiQueueSize, std::memory_order_release);
    }

    pendingCount = 0;
    applySeqCommands();
    seq.setCpuTiming (p (P_SWITCH_MOD) > 0.5f && p (P_SEQ_CPU_TIMING) > 0.5f);
    applySeqRewrites();
    const auto pitchLen = (uint8_t) std::lround (p (P_SEQ_PITCH_LENGTH));
    if (seq.getPitchLength() != pitchLen)
        seq.setPitchLength (pitchLen);
    seq.setSwingPercent (p (P_SEQ_SWING));

    // an incoming MIDI Start while parked switches to Midi Clock sync, as on the desktop
    if (! seq.isRunning())
        for (const auto& meta : midiIn)
            if (meta.getMessage().isMidiStart())
            {
                seq.setSyncMode (AcidSequencer303::SyncMode::MidiClock);
                params[P_SEQ_SYNC_MODE].store (1.0f);
                break;
            }

    // MIDI clock for WASP
    int clockTicks = 0;
    bool clockStart = false, clockStop = false;
    for (const auto& meta : midiIn)
    {
        const auto& m = meta.getMessage();
        if (m.isMidiClock())                             ++clockTicks;
        else if (m.isMidiStart() || m.isMidiContinue()) clockStart = true;
        else if (m.isMidiStop())                         clockStop = true;
    }
    const bool waspOn = waspActive.load (std::memory_order_acquire);

    // no host here: the host-transport arguments are idle
    if (waspOn)
    {
        if (seq.isRunning())
            seq.stop();
    }
    else
    {
        seq.processBlock (midiIn, numSamples, false, 0.0, (double) seq.getTempo(), false, false);
    }

    wasp.process (numSamples, (double) seq.getTempo(), syncModeFor (p (P_SEQ_SYNC_MODE)) == AcidSequencer303::SyncMode::MidiClock,
                  clockTicks, waspOn && clockStart, waspOn && clockStop,
                  [this] (const wasp::Player::Event& e)
                  {
                      if (pendingCount < kPendingMax)
                          pendingNotes[pendingCount++] = { e.velocity > 0 ? Acid303EventType::NoteOn : Acid303EventType::NoteOff,
                                                           e.note, e.velocity, e.sampleOffset, false, false, false, e.gateSamples };
                  });

    // sort the sequencer's events by sample position (insertion sort: 0..2 per block)
    for (int i = 1; i < pendingCount; ++i)
    {
        const PendingNote key = pendingNotes[i];
        int j = i - 1;
        while (j >= 0 && pendingNotes[j].sampleOffset > key.sampleOffset)
        {
            pendingNotes[j + 1] = pendingNotes[j];
            --j;
        }
        pendingNotes[j + 1] = key;
    }

    auto dispatchSeqNote = [this] (const PendingNote& ev)
    {
        if (ev.type == Acid303EventType::NoteOn)
        {
            if (! sequencerMuted.load (std::memory_order_acquire))
                open303Core.noteOn (ev.note, ev.velocity, 0, ev.mute, ev.hammer, ev.reverse, ev.gateSamples);
        }
        else
        {
            open303Core.noteOn (ev.note, 0, 0);
        }
    };

    int currentSample = 0;
    int seqIdx = 0;

    // external MIDI first (all at sample 0), with the desktop's rec-mode handling
    for (const auto& meta : midiIn)
    {
        const auto& message = meta.getMessage();

        if (message.isPitchWheel())
            open303Core.setPitchBend (12.0 * (message.getPitchWheelValue() - 8192) / 8192.0);

        const bool recOnNow = seq.isRecOn();
        if (recOnNow && ! recWasOn)
        {
            recHeldNote = -1;
            sustainArmed = true;
        }
        recWasOn = recOnNow;

        if (recOnNow)
        {
            if (message.isNoteOn())
            {
                const bool legato = recHeldNote >= 0 && recHeldNote != message.getNoteNumber();
                seq.recNote ((uint8_t) message.getNoteNumber(),
                             message.getVelocity() >= SEQ303_ACCENT_VELOCITY_THRESHOLD, legato);
                recHeldNote = message.getNoteNumber();
            }
            else if (message.isNoteOff() && message.getNoteNumber() == recHeldNote)
            {
                recHeldNote = -1;
            }
            else if (message.isController() && message.getControllerNumber() == 64)
            {
                if (message.getControllerValue() == 127 && sustainArmed)
                {
                    seq.recRest();
                    sustainArmed = false;
                }
                else if (message.getControllerValue() == 0)
                {
                    sustainArmed = true;
                }
            }
        }

        const bool thru = noteThru.load (std::memory_order_relaxed);
        if (message.isNoteOn() && thru)
            open303Core.noteOn (message.getNoteNumber(), message.getVelocity(), 0);
        else if (message.isNoteOff() && thru)
            open303Core.noteOn (message.getNoteNumber(), 0, 0);
        else if (message.isAllNotesOff())
            for (int i = 0; i <= 127; ++i)
                open303Core.noteOn (i, 0, 0);
    }

    while (seqIdx < pendingCount)
    {
        const PendingNote& ev = pendingNotes[seqIdx];
        const int evPos = std::clamp (ev.sampleOffset, 0, numSamples - 1);
        if (evPos > currentSample)
        {
            render303 (currentSample, evPos);
            currentSample = evPos;
        }
        dispatchSeqNote (ev);
        ++seqIdx;
    }

    render303 (currentSample, numSamples);

    // GuitarML overdrive after the VCA (the pre-VCA mode runs inside render303)
    if (p (P_SWITCH_OVERDRIVE) > 0.5f && p (P_OVERDRIVE_PRE_VCA) <= 0.5f)
    {
        float* x = mono.data();
        overdriveDisperser.process (x, numSamples);
        overdriveMix.pushDrySamples (x, numSamples);
        guitarML.process (x, numSamples);
        overdriveMix.mixWetSamples (x, numSamples);
    }
}

void Engine::process (float* out, int numFrames, int numChannels)
{
    if (parametersNeedUpdate.exchange (false, std::memory_order_acq_rel))
        updateOpen303Parameters();

    // the LFO moves the overdrive dry/wet mix (both insert points) once per block
    if (p (P_SWITCH_OVERDRIVE) > 0.5f)
    {
        const float wet = std::clamp (p (P_OVERDRIVE_DRY_WET) + (float) open303Core.getLfoOverdriveMod(), 0.0f, 1.0f);
        overdriveMix.setWetMixProportion (wet);
        preVcaOverdrive.mix.setWetMixProportion (wet);
    }

    // the sequencer's tempo drives the reverse gate's length prediction (no host tempo here)
    open303Core.setReverseTempo ((double) seq.getTempo());

    for (int start = 0; start < numFrames; start += DryWetMixer::maxBlock)
    {
        const int n = std::min (DryWetMixer::maxBlock, numFrames - start);
        renderBlock (n);
        float* dst = out + (size_t) start * (size_t) numChannels;
        for (int i = 0; i < n; ++i)
        {
            const float s = std::isfinite (mono[(size_t) i]) ? mono[(size_t) i] : 0.0f;
            for (int ch = 0; ch < numChannels; ++ch)
                dst[(size_t) i * (size_t) numChannels + (size_t) ch] = s;
        }
    }
}

} // namespace jc303
