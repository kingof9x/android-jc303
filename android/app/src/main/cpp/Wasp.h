// SPDX-License-Identifier: GPL-3.0-or-later
//
// WASP: an algorithmic acid-line sequencer for JC303.
//
// One Generate builds 16 note patterns and 16 matching accent, gate and octave patterns.
// TYPE picks the note and octave pattern (from random intervals at 1 to acid phrasing at 16);
// DENSITY picks the gate and accent pattern (from sparse at 1 to every step at 16): 256 lines
// per Generate. Each layer can be locked so Generate leaves it alone, and edited step by step.
//
// Model: owned by the UI thread (parameters, the pattern bank, slots, the chain). It renders the
// playable 16 steps and hands them to the Player.
// Player: owned by the audio thread. It clocks the steps (division, swing, jitter, direction,
// polymeter reset), and turns them into note events, with 303 slides and ties.

#pragma once

#include <array>
#include <chrono>
#include <atomic>
#include <cstdint>
#include <functional>
#include <random>
#include <string>
#include <vector>

#include <JuceHeader.h>

namespace wasp
{

constexpr int kSteps = 16;
constexpr int kVariants = 16;
constexpr int kLayers = 4;
constexpr int kSlots = 128;          // 8 banks of 16
constexpr int kChainMax = 64;

enum Layer : int { LayerNote = 0, LayerAccent, LayerGate, LayerOctave };

// keep in step with WaspParams.kt
#define WASP_PARAM_LIST(X) \
    X (TYPE,          "type",          1,   16,   8)  \
    X (DENSITY,       "density",       1,   16,   10) \
    X (STEPS,         "steps",         1,   16,   16) \
    X (OFFSET,        "offset",        0,   15,   0)  \
    X (ACCENT,        "accent",        0,   100,  40) \
    X (GATE,          "gate",          1,   200,  100) \
    X (ROOT,          "root",          0,   11,   0)  \
    X (SCALE_ON,      "scaleOn",       0,   1,    1)  \
    X (SCALE,         "scale",         0,   21,   2)  \
    X (TRANSPOSE,     "transpose",     -36, 48,   0)  \
    X (DIRECTION,     "direction",     0,   2,    0)  \
    X (SWING,         "swing",         0,   100,  0)  \
    X (JITTER,        "jitter",        0,   100,  0)  \
    X (DIVISION,      "division",      0,   7,    2)  \
    X (RESET,         "reset",         0,   16,   0)  \
    X (AUTOGEN,       "autoGen",       0,   5,    0)  \
    X (OCT_LOW,       "octLow",        -1,  0,    -1) \
    X (OCT_HIGH,      "octHigh",       0,   2,    1)  \
    X (TIE_MODE,      "tieMode",       0,   1,    0)  \
    X (MODE,          "mode",          0,   1,    0)  \
    X (ROOT_MIDI,     "rootFromMidi",  0,   1,    0)  \
    X (ARP_TRIGGER,   "arpTrigger",    0,   3,    0)  \
    X (CHAIN_ADVANCE, "chainAdvance",  0,   1,    0)

enum Param : int
{
#define WASP_ENUM(name, id, lo, hi, def) P_##name,
    WASP_PARAM_LIST (WASP_ENUM)
#undef WASP_ENUM
    NUM_PARAMS
};

struct ParamInfo { const char* id; int lo, hi, def; };
extern const ParamInfo kParamInfo[NUM_PARAMS];

/** Scales as semitone masks over one octave (bit 0 = root). */
struct ScaleInfo { const char* name; uint16_t mask; };
extern const ScaleInfo kScales[];
constexpr int kNumScales = 22;

/** Divisions: beats per step and MIDI clock ticks per step. */
struct DivisionInfo { const char* name; double beats; int ticks; };
extern const DivisionInfo kDivisions[8];

/** Auto-generate intervals in bars (0 = off). */
extern const int kAutoGenBars[6];

// ── pattern data ─────────────────────────────────────────────────────────────
struct Bank
{
    // note: semitones above the root (0..24); accent: 0 none, 1 low, 2 high;
    // gate: 0 rest, 1 short, 2 medium, 3 long (slides into the next note); octave: -1..+2
    int8_t v[kLayers][kVariants][kSteps] {};
};

struct State
{
    int params[NUM_PARAMS] {};
    Bank bank;
};

struct RenderedStep
{
    uint8_t note = 0, velocity = 0;
    bool active = false, slide = false, accent = false;
    float gate = 0.5f;            // fraction of a step
};

struct Rendered
{
    int length = 16;
    RenderedStep step[kSteps];
};

// ── audio thread ─────────────────────────────────────────────────────────────
class Player
{
public:
    struct Event { int sampleOffset; uint8_t note, velocity; double gateSamples; };   // velocity 0 = note off
    using Sink = std::function<void (const Event&)>;

    // UI thread
    void publishLive (const Rendered& r);
    /** Swap r in at a boundary: mode 1 = next bar (every barMultiple bars), 2 = end of the sequence. */
    void publishQueued (const Rendered& r, int mode, int barMultiple, uint32_t serial);
    void cancelQueued() { queuedMode.store (0, std::memory_order_release); }
    void requestStart() { startRequest.store (true, std::memory_order_release); }
    void requestStop()  { stopRequest.store (true, std::memory_order_release); }
    void setTiming (int division, int swing, int jitter, int direction, int resetBars)
    {
        tDivision.store (division); tSwing.store (swing); tJitter.store (jitter);
        tDirection.store (direction); tReset.store (resetBars);
    }

    // readable from any thread
    bool isRunning() const      { return running.load (std::memory_order_acquire); }
    int  currentStep() const    { return playStep.load (std::memory_order_relaxed); }
    int  barCount() const       { return bars.load (std::memory_order_relaxed); }
    uint32_t consumedSerial() const { return consumed.load (std::memory_order_acquire); }
    bool hasQueued() const      { return queuedMode.load (std::memory_order_acquire) != 0; }

    // audio thread
    void prepare (double sampleRate);
    /** clockTicks: MIDI clock pulses that arrived at the start of this block (midiClock mode). */
    void process (int numSamples, double tempo, bool midiClock, int clockTicks, bool clockStart, bool clockStop,
                  const Sink& sink);
    void allNotesOff (const Sink& sink, int at = 0);

private:
    void fireStep (int at, double stepLen, const Sink& sink);
    void pullLive();
    bool pullQueued();
    int positionFor (int counter, int length) const;

    double sr = 48000.0;
    Rendered cur;
    juce::SpinLock lock;
    Rendered liveBuf, queuedBuf;
    std::atomic<bool> liveReady { false };
    std::atomic<int> queuedMode { 0 }, queuedBars { 1 };
    std::atomic<uint32_t> queuedSerial { 0 }, consumed { 0 };

    std::atomic<bool> startRequest { false }, stopRequest { false }, running { false };
    std::atomic<int> tDivision { 2 }, tSwing { 0 }, tJitter { 0 }, tDirection { 0 }, tReset { 0 };
    std::atomic<int> playStep { -1 }, bars { 0 };

    // audio-thread state
    double nextGrid = 0.0;        // samples from the block start to the next (unswung) step
    int64_t k = 0;                // steps since start
    int counter = 0;              // position counter in the pattern (jitter and resets move it)
    int heldNote = -1, lastPos = -1;
    bool holding = false;         // the held note slides into the next step
    double offAt = -1.0;          // a scheduled note-off, in samples from the block start
    int tickCount = 0;
    double tickSamples = 0.0, samplesSinceTick = 0.0;
    std::minstd_rand rng { 0x5eed };
};

// ── UI thread ────────────────────────────────────────────────────────────────
class Model
{
public:
    explicit Model (Player& p);

    int  get (int param) const { return state.params[param]; }
    void set (int param, int value);

    void generate();
    bool locked (int layer) const { return locks[layer]; }
    void setLock (int layer, bool on) { locks[layer] = on; }

    /** The 16 values the editor shows for a layer: the patterns TYPE and DENSITY select. */
    int  stepValue (int layer, int step) const;
    void setStepValue (int layer, int step, int value);
    const Rendered& rendered() const { return render; }

    // slots and the chain
    bool slotFull (int i) const { return slots[(size_t) i].full; }
    void storeSlot (int i);
    void recallSlot (int i);
    void copySlot (int i);
    bool pasteSlot (int i);
    void clearSlot (int i);
    int  currentSlot() const { return activeSlot; }
    std::vector<int>& chain() { return chainSteps; }
    void chainPlay (bool on);
    bool chainPlaying() const { return chainOn; }
    int  chainPosition() const { return chainPos; }

    // notes from MIDI or the on-screen keyboard (arp pitches, root from MIDI)
    void noteOn (int note);
    void noteOff (int note);
    void allNotesOff() { held.clear(); rerender(); }
    bool notesConsumed() const { return state.params[P_MODE] == 1 || state.params[P_ROOT_MIDI] == 1; }

    /** Call regularly from the UI thread: chain steps and auto-generate. */
    void poll();
    void onStart();

    std::vector<uint8_t> save() const;
    bool load (const std::vector<uint8_t>& data);

    /** Pure rendering, for tests. */
    static Rendered renderState (const State& s, const std::vector<int>& heldNotes);
    static void generateInto (State& s, const bool locks[kLayers], uint32_t seed);

private:
    enum QueueKind { QueueSlot, QueueChain, QueueAutoGen };
    void rerender();
    void queueState (const State& s, int mode, int barMultiple, QueueKind kind);
    int  nextChainEntry (int from) const;

    Player& player;
    State state;
    Rendered render;
    bool locks[kLayers] {};
    std::vector<int> held;        // sorted

    struct Slot { bool full = false; State state; };
    std::array<Slot, kSlots> slots;
    Slot clipboard;
    int activeSlot = -1;

    std::vector<int> chainSteps;  // slot index or -1
    bool chainOn = false;
    int chainPos = 0;

    State queued;
    bool queuePending = false;
    QueueKind queuedKind = QueueSlot;
    int queuedMode = 1, queuedBarMultiple = 1, queuedSlot = -1, queuedChainPos = 0;
    uint32_t serial = 0;
    std::mt19937 seeder { std::random_device{}() };

    bool chordDirty = false, chordIsNew = false;
    std::chrono::steady_clock::time_point lastNoteTime;
    std::vector<int> lastChord;
    std::vector<std::pair<std::vector<int>, Bank>> chordMemory;   // Arp "Once"
};

} // namespace wasp
