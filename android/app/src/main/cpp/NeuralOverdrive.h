// SPDX-License-Identifier: GPL-3.0-or-later
//
// JUCE-free port of JC303's GuitarML overdrive (src/dsp/guitarml-byod/processors/drive/GuitarMLAmp.*),
// itself a port of Chowdhury-DSP BYOD's GuitarML amp. Same signal path:
//   input gain (non-conditioned models) -> LSTM40 (+ residual) -> sample-rate-correction shelf
//   -> DC blocker (30 Hz) -> click-free fade around model swaps.
// RTNeural runs the network with the same math_approx tanh / sigmoid as the desktop build.
// Also holds the dry/wet mixer and the allpass "Disperse" stage from src/JC303.h.

#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <memory>
#include <string>

#include "dfl_DispersionFilter.h"

namespace jc303
{

// One-pole-free linear ramp, like juce::SmoothedValue<float, Linear>.
class LinearSmoother
{
public:
    void reset (double sampleRate, double rampSeconds)
    {
        steps = std::max (1, (int) std::lround (sampleRate * rampSeconds));
        countdown = 0;
        current = target;
    }
    void setCurrentAndTarget (float v) { current = target = v; countdown = 0; }
    void setTarget (float v)
    {
        if (v == target)
            return;
        target = v;
        countdown = steps;
        increment = (target - current) / (float) steps;
    }
    float next()
    {
        if (countdown <= 0)
            return target;
        --countdown;
        current += increment;
        if (countdown == 0)
            current = target;
        return current;
    }
    bool isSmoothing() const { return countdown > 0; }
    float getTarget() const { return target; }

private:
    float current = 0.0f, target = 0.0f, increment = 0.0f;
    int steps = 1, countdown = 0;
};

// juce::dsp::DryWetMixer with the sin3dB rule (mono). pushDry copies the dry signal, mixWet blends.
class DryWetMixer
{
public:
    static constexpr int maxBlock = 4096;
    void prepare (double sampleRate)
    {
        dryGain.reset (sampleRate, 0.05);
        wetGain.reset (sampleRate, 0.05);
        update (true);
    }
    void setWetMixProportion (float p)
    {
        mix = std::clamp (p, 0.0f, 1.0f);
        update (false);
    }
    void pushDrySamples (const float* x, int n)
    {
        for (int i = 0; i < n && i < maxBlock; ++i)
            dry[i] = x[i];
    }
    void mixWetSamples (float* x, int n)
    {
        for (int i = 0; i < n && i < maxBlock; ++i)
            x[i] = x[i] * wetGain.next() + dry[i] * dryGain.next();
    }

private:
    void update (bool immediate)
    {
        constexpr float halfPi = 1.57079632679f;
        const float d = std::sin (halfPi * (1.0f - mix));
        const float w = std::sin (halfPi * mix);
        if (immediate) { dryGain.setCurrentAndTarget (d); wetGain.setCurrentAndTarget (w); }
        else           { dryGain.setTarget (d); wetGain.setTarget (w); }
    }
    float mix = 0.0f;
    LinearSmoother dryGain, wetGain;
    float dry[maxBlock] {};
};

// Allpass dispersion in front of the overdrive (JC303.h's Disperser, unchanged in behaviour).
class Disperser
{
public:
    void prepare (double newSampleRate);
    void setAmount (float newAmount) { amount = newAmount; }
    static double cornerFor (float p) { return minCorner * std::pow (maxCorner / minCorner, (double) p); }
    void process (float* x, int numSamples);

private:
    static constexpr double minCorner = 150.0, maxCorner = 3000.0;
    static constexpr int updateInterval = 16;
    dfl::DispersionFilter filter;
    float amount = 0.0f;
    double logCorner = 0.0;
    bool active = false;
};

class NeuralOverdrive
{
public:
    NeuralOverdrive();
    ~NeuralOverdrive();

    /** Not on the audio thread. Re-prepares the loaded model for the new rate. */
    void prepare (double sampleRate);

    /** Parses a GuitarML model (.json text) and installs it: immediately when idle before playback,
        otherwise through the click-free swap on the audio thread. Never call on the audio thread.
        Returns false (and keeps the current model) for an invalid or unsupported model. */
    bool loadModel (const std::string& jsonText, std::string& error);

    /** 0..1: the condition of a conditioned model, else the input gain (-18..+18 dB). */
    void setDriver (float value);

    /** Mono, in place. Audio thread. */
    void process (float* x, int numSamples);

    bool hasModel() const { return loaded.load(); }

private:
    struct Slot;
    void applySlot (Slot& slot, double sampleRate);
    void processModel (Slot& slot, float* x, int n);

    std::unique_ptr<Slot> slots[2];
    std::atomic<int> activeSlot { 0 };
    std::atomic<bool> swapRequested { false };
    std::atomic<bool> loaded { false };
    std::atomic<bool> playing { false };   // set once process() has run: from then on swaps fade

    double processSampleRate = 48000.0;
    float driver = 0.5f;

    LinearSmoother inGain;      // linear gain, 0.1 s ramp
    LinearSmoother condition;   // 0.05 s ramp

    // sample-rate-correction high shelf (8.1 kHz), DC blocker
    struct Biquad { float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0; float process (float x); void reset() { z1 = z2 = 0; } } shelf;
    bool shelfActive = false;
    struct SvfHighpass { float g = 0, k = 1.41421356f, a1 = 0, a2 = 0, a3 = 0, ic1 = 0, ic2 = 0; void setup (double fc, double sr); float process (float x); void reset() { ic1 = ic2 = 0; } } dcBlocker;

    enum class FadeState { Idle, FadeOut, Gap, FadeIn };
    FadeState fadeState = FadeState::Idle;
    float overdriveFade = 1.0f;
    static constexpr float modelFadeSeconds = 0.01f;
};

} // namespace jc303
