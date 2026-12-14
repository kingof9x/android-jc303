// SPDX-License-Identifier: GPL-3.0-or-later
#include "Wasp.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <numeric>

namespace wasp
{

const ParamInfo kParamInfo[NUM_PARAMS] = {
#define WASP_INFO(name, id, lo, hi, def) { id, lo, hi, def },
    WASP_PARAM_LIST (WASP_INFO)
#undef WASP_INFO
};

const ScaleInfo kScales[kNumScales] = {
    { "Chromatic",        0xFFF }, { "Major",            0xAB5 }, { "Minor",            0x5AD },
    { "Harmonic Minor",   0x9AD }, { "Melodic Minor",    0xAAD }, { "Dorian",           0x6AD },
    { "Phrygian",         0x5AB }, { "Lydian",           0xAD5 }, { "Mixolydian",       0x6B5 },
    { "Locrian",          0x56B }, { "Minor Pentatonic", 0x4A9 }, { "Major Pentatonic", 0x295 },
    { "Blues",            0x4E9 }, { "Whole Tone",       0x555 }, { "Diminished HW",    0x6DB },
    { "Diminished WH",    0xB6D }, { "Phrygian Dominant",0x5B3 }, { "Hungarian Minor",  0x9CD },
    { "Double Harmonic",  0x9B3 }, { "In",               0x1A3 }, { "Hirajoshi",        0x18D },
    { "Acid",             0x48B },
};

const DivisionInfo kDivisions[8] = {
    { "1/32", 0.125, 3 }, { "1/16T", 1.0 / 6.0, 4 }, { "1/16", 0.25, 6 }, { "1/8T", 1.0 / 3.0, 8 },
    { "1/8", 0.5, 12 },   { "1/4", 1.0, 24 },        { "1/2", 2.0, 48 },  { "1 bar", 4.0, 96 },
};

const int kAutoGenBars[6] = { 0, 1, 2, 4, 8, 16 };

namespace
{
constexpr int kLayerMin[kLayers] = { 0, 0, 0, -1 };
constexpr int kLayerMax[kLayers] = { 24, 2, 3, 2 };
constexpr float kGateBase[4] = { 0.0f, 0.35f, 0.65f, 1.0f };
constexpr int kBaseNote = 36;   // C2: the root's octave

int quantize (int semis, uint16_t mask)
{
    const int pc = ((semis % 12) + 12) % 12;
    if (mask & (1u << pc))
        return semis;
    for (int d = 1; d < 12; ++d)
    {
        if (mask & (1u << ((pc - d + 12) % 12))) return semis - d;
        if (mask & (1u << ((pc + d) % 12)))      return semis + d;
    }
    return semis;
}

int stepsPerBar (int division)
{
    return std::max (1, (int) std::lround (4.0 / kDivisions[division].beats));
}

template <typename T> void put (std::vector<uint8_t>& out, T v)
{
    const auto* b = reinterpret_cast<const uint8_t*> (&v);
    out.insert (out.end(), b, b + sizeof (T));
}

struct Reader
{
    const std::vector<uint8_t>& d;
    size_t pos = 0;
    bool ok = true;
    template <typename T> T get()
    {
        T v {};
        if (pos + sizeof (T) > d.size()) { ok = false; return v; }
        std::memcpy (&v, d.data() + pos, sizeof (T));
        pos += sizeof (T);
        return v;
    }
};

void putState (std::vector<uint8_t>& out, const State& s)
{
    for (int p : s.params) put<int32_t> (out, p);
    out.insert (out.end(), reinterpret_cast<const uint8_t*> (&s.bank),
                reinterpret_cast<const uint8_t*> (&s.bank) + sizeof (Bank));
}

State getState (Reader& r, int paramCount)
{
    State s;
    for (int i = 0; i < NUM_PARAMS; ++i)
        s.params[i] = kParamInfo[i].def;
    for (int i = 0; i < paramCount; ++i)
    {
        const int v = r.get<int32_t>();
        if (i < NUM_PARAMS)
            s.params[i] = std::clamp (v, kParamInfo[i].lo, kParamInfo[i].hi);
    }
    for (int l = 0; l < kLayers; ++l)
        for (int v = 0; v < kVariants; ++v)
            for (int i = 0; i < kSteps; ++i)
                s.bank.v[l][v][i] = (int8_t) std::clamp ((int) r.get<int8_t>(), kLayerMin[l], kLayerMax[l]);
    return s;
}
} // namespace

// ═════════════════════════════════════════════════════════════════════════════
// Generation and rendering
// ═════════════════════════════════════════════════════════════════════════════

void Model::generateInto (State& s, const bool locks[kLayers], uint32_t seed)
{
    std::mt19937 rng (seed);
    std::uniform_real_distribution<float> uni (0.0f, 1.0f);
    auto randInt = [&rng] (int lo, int hi) { return std::uniform_int_distribution<int> (lo, hi) (rng); };
    auto& b = s.bank.v;

    if (! locks[LayerNote])
    {
        // a random-interval line and an acid line; TYPE morphs from one to the other, step by step,
        // in an order fixed per Generate, so neighbouring types stay related
        int random[kSteps], acid[kSteps];
        float morph[kSteps];

        int x = randInt (0, 12);
        for (int i = 0; i < kSteps; ++i)
        {
            x += randInt (-7, 7);
            if (x < 0)  x = -x;
            if (x > 19) x = 38 - x;
            random[i] = x;
            morph[i] = uni (rng);
        }

        // acid phrasing: a short motif around the root, repeated, with a few changes the second time
        static const int tones[]   = { 0, 12, 7, 3, 10, 5, 15, 1, 19 };
        static const float weight[] = { 7, 3, 2, 2, 1.5f, 1, 1, 0.6f, 0.5f };
        std::discrete_distribution<int> pick (std::begin (weight), std::end (weight));
        const int motifLen = uni (rng) < 0.5f ? 4 : 8;
        int motif[8];
        for (int j = 0; j < motifLen; ++j)
            motif[j] = tones[pick (rng)];
        motif[0] = uni (rng) < 0.8f ? 0 : 12;
        for (int i = 0; i < kSteps; ++i)
        {
            acid[i] = motif[i % motifLen];
            if (i >= 8 && uni (rng) < 0.25f)
                acid[i] = tones[pick (rng)];
        }

        for (int v = 0; v < kVariants; ++v)
        {
            const float amount = (float) v / (kVariants - 1);
            for (int i = 0; i < kSteps; ++i)
                b[LayerNote][v][i] = (int8_t) (morph[i] < amount ? acid[i] : random[i]);
        }
    }

    if (! locks[LayerOctave])
    {
        float chance[kSteps];
        int8_t jump[kSteps];
        for (int i = 0; i < kSteps; ++i)
        {
            chance[i] = uni (rng);
            const float r = uni (rng);
            jump[i] = r < 0.65f ? 1 : (r < 0.85f ? -1 : 2);
        }
        for (int v = 0; v < kVariants; ++v)
        {
            const float p = 0.04f + 0.3f * (float) v / (kVariants - 1);
            for (int i = 0; i < kSteps; ++i)
                b[LayerOctave][v][i] = chance[i] < p ? jump[i] : 0;
        }
    }

    if (! locks[LayerGate])
    {
        // every step gets a priority (downbeats first, more or less) and a length; DENSITY lets in
        // the steps by priority, so a denser pattern contains the sparser ones
        const bool ties = s.params[P_TIE_MODE] != 0;
        float priority[kSteps];
        int8_t length[kSteps];
        for (int i = 0; i < kSteps; ++i)
        {
            priority[i] = uni (rng) + (i % 4 == 0 ? 0.45f : (i % 2 == 0 ? 0.15f : 0.0f));
            const float r = uni (rng);
            length[i] = ties ? (r < 0.3f ? 1 : (r < 0.6f ? 2 : 3))
                             : (r < 0.45f ? 1 : (r < 0.8f ? 2 : 3));
        }
        int order[kSteps];
        std::iota (order, order + kSteps, 0);
        std::sort (order, order + kSteps, [&] (int a, int c) { return priority[a] > priority[c]; });
        int rank[kSteps];
        for (int r = 0; r < kSteps; ++r)
            rank[order[r]] = r;

        for (int v = 0; v < kVariants; ++v)
        {
            const int count = (int) std::lround (2.0 + v * 14.0 / (kVariants - 1));
            for (int i = 0; i < kSteps; ++i)
                b[LayerGate][v][i] = rank[i] < count ? length[i] : 0;
        }
    }

    if (! locks[LayerAccent])
    {
        float priority[kSteps];
        for (int i = 0; i < kSteps; ++i)
            priority[i] = uni (rng);
        for (int v = 0; v < kVariants; ++v)
        {
            int active[kSteps], n = 0;
            for (int i = 0; i < kSteps; ++i)
            {
                b[LayerAccent][v][i] = 0;
                if (b[LayerGate][v][i] > 0)
                    active[n++] = i;
            }
            std::sort (active, active + n, [&] (int a, int c) { return priority[a] > priority[c]; });
            const int high = 1 + v / 6, low = 1 + v / 5;
            for (int j = 0; j < n; ++j)
                b[LayerAccent][v][active[j]] = j < high ? 2 : (j < high + low ? 1 : 0);
        }
    }
}

Rendered Model::renderState (const State& s, const std::vector<int>& held)
{
    Rendered r;
    const auto& P = s.params;
    const int vNote = P[P_TYPE] - 1, vRhythm = P[P_DENSITY] - 1;
    r.length = P[P_STEPS];
    const uint16_t mask = kScales[P[P_SCALE]].mask;
    const bool arp = P[P_MODE] == 1;
    const int accent = P[P_ACCENT];

    for (int i = 0; i < r.length; ++i)
    {
        const int src = (i + P[P_OFFSET]) % kSteps;
        auto& st = r.step[i];
        const int gate = s.bank.v[LayerGate][vRhythm][src];
        if (gate == 0 || (arp && held.empty()))
            continue;

        int semis = s.bank.v[LayerNote][vNote][src];
        const int oct = std::clamp ((int) s.bank.v[LayerOctave][vNote][src], P[P_OCT_LOW], P[P_OCT_HIGH]);
        int note;
        if (arp)
        {
            // the line's shape, played with the held notes
            const int n = (int) held.size();
            const int idx = ((semis % 12) * n) / 12;
            note = held[(size_t) idx] + 12 * (semis / 12 + oct) + P[P_TRANSPOSE];
        }
        else
        {
            if (P[P_SCALE_ON])
                semis = quantize (semis, mask);
            note = kBaseNote + P[P_ROOT] + semis + 12 * oct + P[P_TRANSPOSE];
        }
        while (note < 12)  note += 12;
        while (note > 115) note -= 12;

        const int level = s.bank.v[LayerAccent][vRhythm][src];
        st.active = true;
        st.note = (uint8_t) note;
        st.accent = (level == 2 && accent > 0) || (level == 1 && accent > 50);
        st.velocity = (uint8_t) (st.accent ? 100 + (27 * accent) / 100 : std::max (1, 96 - (accent * 40) / 100));
        st.gate = kGateBase[gate] * (float) P[P_GATE] / 100.0f;
        st.slide = st.gate >= 1.0f;
    }
    return r;
}

// ═════════════════════════════════════════════════════════════════════════════
// Model (UI thread)
// ═════════════════════════════════════════════════════════════════════════════

Model::Model (Player& p) : player (p)
{
    for (int i = 0; i < NUM_PARAMS; ++i)
        state.params[i] = kParamInfo[i].def;
    generateInto (state, locks, seeder());
    rerender();
}

void Model::rerender()
{
    const auto& P = state.params;
    player.setTiming (P[P_DIVISION], P[P_SWING], P[P_JITTER], P[P_DIRECTION], P[P_RESET]);
    render = renderState (state, held);
    player.publishLive (render);
}

void Model::set (int param, int value)
{
    if (param < 0 || param >= NUM_PARAMS)
        return;
    state.params[param] = std::clamp (value, kParamInfo[param].lo, kParamInfo[param].hi);
    if (queuePending && queuedKind == QueueAutoGen)
    {
        // a pending auto-generate brings new patterns, not old settings
        std::memcpy (queued.params, state.params, sizeof (state.params));
        player.publishQueued (renderState (queued, held), queuedMode, queuedBarMultiple, serial);
    }
    rerender();
}

void Model::generate()
{
    generateInto (state, locks, seeder());
    activeSlot = -1;
    rerender();
}

int Model::stepValue (int layer, int step) const
{
    const int v = (layer == LayerNote || layer == LayerOctave) ? state.params[P_TYPE] - 1 : state.params[P_DENSITY] - 1;
    return state.bank.v[layer][v][step & 15];
}

void Model::setStepValue (int layer, int step, int value)
{
    if (layer < 0 || layer >= kLayers)
        return;
    const int v = (layer == LayerNote || layer == LayerOctave) ? state.params[P_TYPE] - 1 : state.params[P_DENSITY] - 1;
    state.bank.v[layer][v][step & 15] = (int8_t) std::clamp (value, kLayerMin[layer], kLayerMax[layer]);
    rerender();
}

// ── slots and the chain ──────────────────────────────────────────────────────
void Model::storeSlot (int i)
{
    if (i < 0 || i >= kSlots) return;
    slots[(size_t) i] = { true, state };
    activeSlot = i;
}

void Model::recallSlot (int i)
{
    if (i < 0 || i >= kSlots || ! slots[(size_t) i].full) return;
    chainOn = false;                         // a manual recall stops the chain
    if (player.isRunning())
    {
        queueState (slots[(size_t) i].state, 1, 1, QueueSlot);   // at the next bar line
        queuedSlot = i;
    }
    else
    {
        queuePending = false;
        player.cancelQueued();
        state = slots[(size_t) i].state;
        activeSlot = i;
        rerender();
    }
}

void Model::copySlot (int i)
{
    if (i >= 0 && i < kSlots && slots[(size_t) i].full)
        clipboard = slots[(size_t) i];
}

bool Model::pasteSlot (int i)
{
    if (i < 0 || i >= kSlots || ! clipboard.full) return false;
    slots[(size_t) i] = clipboard;
    return true;
}

void Model::clearSlot (int i)
{
    if (i < 0 || i >= kSlots) return;
    slots[(size_t) i].full = false;
    if (activeSlot == i) activeSlot = -1;
}

int Model::nextChainEntry (int from) const
{
    const int n = (int) chainSteps.size();
    for (int j = 0; j < n; ++j)
    {
        const int e = (from + j) % n;
        const int slot = chainSteps[(size_t) e];
        if (slot >= 0 && slot < kSlots && slots[(size_t) slot].full)
            return e;
    }
    return -1;
}

void Model::chainPlay (bool on)
{
    if (! on)
    {
        chainOn = false;
        if (queuePending && queuedKind == QueueChain)
        {
            queuePending = false;
            player.cancelQueued();
        }
        return;
    }
    const int e = nextChainEntry (0);
    if (e < 0) return;
    chainOn = true;
    if (player.isRunning())
    {
        queueState (slots[(size_t) chainSteps[(size_t) e]].state, 1, 1, QueueChain);   // at the next bar line
        queuedSlot = chainSteps[(size_t) e];
        queuedChainPos = e;
    }
    else
    {
        queuePending = false;
        player.cancelQueued();
        chainPos = e;
        state = slots[(size_t) chainSteps[(size_t) e]].state;
        activeSlot = chainSteps[(size_t) e];
        rerender();
    }
}

void Model::onStart()
{
    // restarting the transport restarts the chain
    if (chainOn)
    {
        const int e = nextChainEntry (0);
        if (e >= 0)
        {
            queuePending = false;
            player.cancelQueued();
            chainPos = e;
            state = slots[(size_t) chainSteps[(size_t) e]].state;
            activeSlot = chainSteps[(size_t) e];
            rerender();
        }
    }
}

void Model::queueState (const State& s, int mode, int barMultiple, QueueKind kind)
{
    queued = s;
    queuePending = true;
    queuedKind = kind;
    queuedMode = mode;
    queuedBarMultiple = barMultiple;
    ++serial;
    player.publishQueued (renderState (queued, held), mode, barMultiple, serial);
}

void Model::poll()
{
    // a queued pattern went live: take it over
    if (queuePending && player.consumedSerial() == serial)
    {
        queuePending = false;
        if (queuedKind == QueueAutoGen)
        {
            state.bank = queued.bank;
            activeSlot = -1;
        }
        else
        {
            state = queued;
            activeSlot = queuedSlot;
            if (queuedKind == QueueChain)
                chainPos = queuedChainPos;
        }
        render = renderState (state, held);
    }

    // chord changes in Arp mode, once the chord has settled
    if (chordDirty && std::chrono::steady_clock::now() - lastNoteTime > std::chrono::milliseconds (40))
    {
        chordDirty = false;
        if (state.params[P_MODE] == 1 && ! held.empty())
        {
            const int trigger = state.params[P_ARP_TRIGGER];
            bool regenerate = false;
            if (trigger == 1)      regenerate = chordIsNew;
            else if (trigger == 2) regenerate = held != lastChord;
            else if (trigger == 3)
            {
                auto it = std::find_if (chordMemory.begin(), chordMemory.end(),
                                        [this] (const auto& m) { return m.first == held; });
                if (it != chordMemory.end())
                {
                    state.bank = it->second;
                    rerender();
                }
                else
                {
                    generateInto (state, locks, seeder());
                    if (chordMemory.size() >= 64) chordMemory.erase (chordMemory.begin());
                    chordMemory.emplace_back (held, state.bank);
                    rerender();
                }
            }
            if (regenerate)
            {
                generateInto (state, locks, seeder());
                rerender();
            }
            lastChord = held;
        }
        chordIsNew = false;
    }

    if (queuePending || ! player.isRunning())
        return;

    if (chainOn)
    {
        const int e = nextChainEntry (chainPos + 1);
        if (e < 0) { chainOn = false; return; }
        queueState (slots[(size_t) chainSteps[(size_t) e]].state,
                    state.params[P_CHAIN_ADVANCE] == 0 ? 1 : 2, 1, QueueChain);
        queuedSlot = chainSteps[(size_t) e];
        queuedChainPos = e;
    }
    else if (state.params[P_AUTOGEN] > 0)
    {
        State next = state;
        generateInto (next, locks, seeder());
        queueState (next, 1, kAutoGenBars[state.params[P_AUTOGEN]], QueueAutoGen);
        queuedSlot = -1;
    }
}

// ── notes in ─────────────────────────────────────────────────────────────────
void Model::noteOn (int note)
{
    note = std::clamp (note, 0, 127);
    if (state.params[P_MODE] == 1)
    {
        if (held.empty())
            chordIsNew = true;
        if (std::find (held.begin(), held.end(), note) == held.end())
        {
            held.push_back (note);
            std::sort (held.begin(), held.end());
        }
        chordDirty = true;
        lastNoteTime = std::chrono::steady_clock::now();
        rerender();
    }
    else if (state.params[P_ROOT_MIDI] == 1)
    {
        set (P_ROOT, note % 12);
    }
}

void Model::noteOff (int note)
{
    auto it = std::find (held.begin(), held.end(), note);
    if (it == held.end()) return;
    held.erase (it);
    if (state.params[P_MODE] == 1)
        rerender();
}

// ── saving ───────────────────────────────────────────────────────────────────
std::vector<uint8_t> Model::save() const
{
    std::vector<uint8_t> out;
    put<uint32_t> (out, 0x50534157);    // "WASP"
    put<int32_t> (out, 1);              // version
    put<int32_t> (out, NUM_PARAMS);
    putState (out, state);
    for (bool l : locks) put<uint8_t> (out, l ? 1 : 0);
    int full = 0;
    for (const auto& s : slots) full += s.full ? 1 : 0;
    put<int32_t> (out, full);
    for (int i = 0; i < kSlots; ++i)
        if (slots[(size_t) i].full)
        {
            put<int32_t> (out, i);
            putState (out, slots[(size_t) i].state);
        }
    put<int32_t> (out, (int32_t) chainSteps.size());
    for (int e : chainSteps) put<int32_t> (out, e);
    put<int32_t> (out, activeSlot);
    return out;
}

bool Model::load (const std::vector<uint8_t>& data)
{
    Reader r { data };
    if (r.get<uint32_t>() != 0x50534157 || r.get<int32_t>() < 1)
        return false;
    const int paramCount = std::clamp (r.get<int32_t>(), 0, 256);
    State s = getState (r, paramCount);
    bool newLocks[kLayers];
    for (bool& l : newLocks) l = r.get<uint8_t>() != 0;
    std::array<Slot, kSlots> newSlots;
    const int full = std::clamp (r.get<int32_t>(), 0, kSlots);
    for (int j = 0; j < full && r.ok; ++j)
    {
        const int i = r.get<int32_t>();
        State st = getState (r, paramCount);
        if (i >= 0 && i < kSlots)
            newSlots[(size_t) i] = { true, st };
    }
    std::vector<int> newChain;
    const int n = std::clamp (r.get<int32_t>(), 0, kChainMax);
    for (int j = 0; j < n; ++j)
        newChain.push_back (std::clamp (r.get<int32_t>(), -1, kSlots - 1));
    const int active = r.get<int32_t>();
    if (! r.ok)
        return false;

    state = s;
    std::copy (std::begin (newLocks), std::end (newLocks), locks);
    slots = newSlots;
    chainSteps = newChain;
    chainOn = false;
    activeSlot = (active >= 0 && active < kSlots) ? active : -1;
    queuePending = false;
    player.cancelQueued();
    rerender();
    return true;
}

// ═════════════════════════════════════════════════════════════════════════════
// Player (audio thread)
// ═════════════════════════════════════════════════════════════════════════════

void Player::publishLive (const Rendered& r)
{
    juce::SpinLock::ScopedLockType lk (lock);
    liveBuf = r;
    liveReady.store (true, std::memory_order_release);
}

void Player::publishQueued (const Rendered& r, int mode, int barMultiple, uint32_t s)
{
    juce::SpinLock::ScopedLockType lk (lock);
    queuedBuf = r;
    queuedBars.store (std::max (1, barMultiple));
    queuedSerial.store (s);
    queuedMode.store (mode, std::memory_order_release);
}

void Player::pullLive()
{
    if (! liveReady.load (std::memory_order_acquire))
        return;
    juce::SpinLock::ScopedTryLockType lk (lock);
    if (! lk.isLocked())
        return;
    cur = liveBuf;
    liveReady.store (false, std::memory_order_relaxed);
}

bool Player::pullQueued()
{
    juce::SpinLock::ScopedTryLockType lk (lock);
    if (! lk.isLocked() || queuedMode.load() == 0)
        return false;
    cur = queuedBuf;
    liveReady.store (false, std::memory_order_relaxed);    // older than the queued pattern
    queuedMode.store (0, std::memory_order_relaxed);
    consumed.store (queuedSerial.load(), std::memory_order_release);
    return true;
}

void Player::prepare (double sampleRate)
{
    sr = sampleRate;
}

int Player::positionFor (int c, int length) const
{
    if (length <= 1) return 0;
    c = std::max (0, c);
    switch (tDirection.load (std::memory_order_relaxed))
    {
        case 1: return length - 1 - c % length;
        case 2:
        {
            const int period = 2 * length - 2;
            const int m = c % period;
            return m < length ? m : period - m;
        }
        default: return c % length;
    }
}

void Player::allNotesOff (const Sink& sink, int at)
{
    if (heldNote >= 0)
        sink ({ at, (uint8_t) heldNote, 0, 0.0 });
    heldNote = -1;
    holding = false;
    offAt = -1.0;
}

void Player::process (int numSamples, double tempo, bool midiClock, int clockTicks, bool clockStart, bool clockStop,
                      const Sink& sink)
{
    if (stopRequest.exchange (false) || (midiClock && clockStop && running.load()))
    {
        allNotesOff (sink);
        running.store (false, std::memory_order_release);
        playStep.store (-1);
    }

    const bool start = startRequest.exchange (false) || (midiClock && clockStart);
    if (start)
    {
        allNotesOff (sink);
        pullLive();
        if (queuedMode.load() != 0)
            pullQueued();
        k = 0;
        counter = 0;
        nextGrid = midiClock ? 1.0e18 : 0.0;
        tickCount = 0;
        bars.store (0);
        running.store (true, std::memory_order_release);
    }

    if (! running.load (std::memory_order_relaxed))
    {
        pullLive();
        return;
    }

    const int division = std::clamp (tDivision.load (std::memory_order_relaxed), 0, 7);
    double stepLen = sr * 60.0 / std::max (1.0, tempo) * kDivisions[division].beats;

    if (midiClock)
    {
        if (clockTicks > 0)
        {
            if (samplesSinceTick > 0.0)
            {
                const double t = samplesSinceTick / clockTicks;
                tickSamples = tickSamples > 0.0 ? 0.8 * tickSamples + 0.2 * t : t;
            }
            samplesSinceTick = 0.0;
        }
        if (tickSamples > 0.0)
            stepLen = tickSamples * kDivisions[division].ticks;
        for (int t = 0; t < clockTicks; ++t, ++tickCount)
            if (tickCount % kDivisions[division].ticks == 0)
                nextGrid = 0.0;          // a step is due now (swing may delay it)
        samplesSinceTick += numSamples;
    }

    const double swingDelay = tSwing.load (std::memory_order_relaxed) / 100.0 * stepLen / 3.0;
    for (;;)
    {
        const double tStep = nextGrid + ((k & 1) ? swingDelay : 0.0);
        if (offAt >= 0.0 && offAt < numSamples && offAt <= tStep)
        {
            sink ({ (int) offAt, (uint8_t) heldNote, 0, 0.0 });
            heldNote = -1;
            holding = false;
            offAt = -1.0;
            continue;
        }
        if (tStep < numSamples)
        {
            fireStep (std::max (0, (int) tStep), stepLen, sink);
            nextGrid = midiClock ? 1.0e18 : nextGrid + stepLen;
            ++k;
            continue;
        }
        break;
    }
    if (! midiClock)
        nextGrid -= numSamples;
    else if (nextGrid < 1.0e17)
        nextGrid -= numSamples;
    if (offAt >= 0.0)
        offAt -= numSamples;
}

void Player::fireStep (int at, double stepLen, const Sink& sink)
{
    const int division = std::clamp (tDivision.load (std::memory_order_relaxed), 0, 7);
    const int spb = stepsPerBar (division);
    if (k % spb == 0)
        bars.store ((int) (k / spb), std::memory_order_relaxed);

    const int reset = tReset.load (std::memory_order_relaxed);
    if (reset > 0 && k % (spb * reset) == 0)
        counter = 0;

    // queued patterns go in at their boundary; edits go in at once
    const int qm = queuedMode.load (std::memory_order_acquire);
    if (qm == 1 && k > 0 && k % ((int64_t) spb * queuedBars.load()) == 0)
    {
        if (pullQueued()) counter = 0;
    }
    else if (qm == 2 && counter >= cur.length)
    {
        if (pullQueued()) counter = 0;
    }
    pullLive();

    const int length = std::clamp (cur.length, 1, kSteps);
    int pos = positionFor (counter, length);
    const int jitter = tJitter.load (std::memory_order_relaxed);
    if (jitter > 0 && std::uniform_int_distribution<int> (0, 99) (rng) < jitter)
    {
        const int kind = std::uniform_int_distribution<int> (0, 9) (rng);
        if (kind < 4 && lastPos >= 0)        // repeat
            pos = lastPos, --counter;
        else if (kind < 8)                   // skip ahead
            pos = positionFor (++counter, length);
        else                                 // jump back
            pos = positionFor (counter = std::max (0, counter - 1 - std::uniform_int_distribution<int> (0, 2) (rng)), length);
    }
    lastPos = pos;
    ++counter;
    playStep.store (pos, std::memory_order_relaxed);

    const RenderedStep& s = cur.step[pos];
    const double gateSamples = std::max (stepLen * s.gate, sr * 0.005);

    if (offAt >= 0.0 && heldNote >= 0)       // a gate longer than the gap to this step
    {
        sink ({ at, (uint8_t) heldNote, 0, 0.0 });
        heldNote = -1;
        holding = false;
        offAt = -1.0;
    }

    if (heldNote >= 0 && holding)
    {
        if (s.active)
        {
            if (s.note != heldNote)          // slide: the new note while the old one still sounds
            {
                sink ({ at, s.note, s.velocity, gateSamples });
                sink ({ at, (uint8_t) heldNote, 0, 0.0 });
                heldNote = s.note;
            }                                // the same note: a tie
            holding = s.slide;
            offAt = s.slide ? -1.0 : at + gateSamples;
        }
        else
        {
            sink ({ at, (uint8_t) heldNote, 0, 0.0 });
            heldNote = -1;
            holding = false;
        }
    }
    else if (s.active)
    {
        sink ({ at, s.note, s.velocity, gateSamples });
        heldNote = s.note;
        holding = s.slide;
        offAt = s.slide ? -1.0 : at + gateSamples;
    }
}

} // namespace wasp
