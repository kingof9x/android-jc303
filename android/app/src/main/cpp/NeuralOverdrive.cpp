// SPDX-License-Identifier: GPL-3.0-or-later
#include "NeuralOverdrive.h"

#include <algorithm>
#include <chrono>
#include <thread>

#if defined(__clang__)
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Weverything"
#endif
#include <RTNeural/RTNeural.h>
#include <math_approx/math_approx.hpp>
#if defined(__clang__)
#pragma clang diagnostic pop
#endif

namespace jc303
{

namespace
{
// Same activations as the desktop build (neural_utils/RNNAccelerated.cpp)
struct RNNMathsProvider
{
    template <typename T>
    static T tanh (T x) { return math_approx::tanh<7> (x); }

    template <typename T>
    static T sigmoid (T x) { return math_approx::sigmoid_exp<5, true> (x); }
};

template <int numIns>
using LstmLayer = RTNeural::LSTMLayerT<float, numIns, 40, RTNeural::SampleRateCorrectionMode::LinInterp, RNNMathsProvider>;
template <int numIns>
using Lstm40Model = RTNeural::ModelT<float, numIns, 1, LstmLayer<numIns>, RTNeural::DenseT<float, 40, 1>>;

template <typename ModelType>
void loadLSTMModel (ModelType& model, const nlohmann::json& weightsJson)
{
    const auto& stateDict = weightsJson.at ("state_dict");
    RTNeural::torch_helpers::loadLSTM<float> (stateDict, "rec.", model.template get<0>());
    RTNeural::torch_helpers::loadDense<float> (stateDict, "lin.", model.template get<1>());
}
} // namespace

struct NeuralOverdrive::Slot
{
    enum class Arch { None, NoCond, Cond };
    Arch arch = Arch::None;
    double modelSampleRate = 44100.0;
    std::unique_ptr<Lstm40Model<1>> noCond = std::make_unique<Lstm40Model<1>>();
    std::unique_ptr<Lstm40Model<2>> cond = std::make_unique<Lstm40Model<2>>();
};

NeuralOverdrive::NeuralOverdrive()
{
    slots[0] = std::make_unique<Slot>();
    slots[1] = std::make_unique<Slot>();
}

NeuralOverdrive::~NeuralOverdrive() = default;

void NeuralOverdrive::applySlot (Slot& slot, double sampleRate)
{
    const float rnnDelaySamples = (float) std::max (1.0, sampleRate / slot.modelSampleRate);
    if (slot.arch == Slot::Arch::NoCond)
    {
        slot.noCond->template get<0>().prepare (rnnDelaySamples);
        slot.noCond->reset();
    }
    else if (slot.arch == Slot::Arch::Cond)
    {
        slot.cond->template get<0>().prepare (rnnDelaySamples);
        slot.cond->reset();
    }
}

void NeuralOverdrive::prepare (double sampleRate)
{
    processSampleRate = sampleRate;
    playing.store (false);
    // a swap requested while the stream was stopped: take the new model straight away
    if (swapRequested.exchange (false))
        activeSlot.store (1 - activeSlot.load());
    fadeState = FadeState::Idle;
    overdriveFade = 1.0f;

    inGain.reset (sampleRate, 0.1);
    condition.reset (sampleRate, 0.05);
    setDriver (driver);
    inGain.setCurrentAndTarget (inGain.getTarget());
    condition.setCurrentAndTarget (condition.getTarget());

    auto& slot = *slots[(size_t) activeSlot.load()];
    applySlot (slot, sampleRate);

    // sample-rate-correction shelf: identity unless running well above the model's rate
    const float shelfGain = (sampleRate < slot.modelSampleRate * 1.1) ? 1.0f : 0.25f;
    shelfActive = shelfGain != 1.0f;
    if (shelfActive)
    {
        // RBJ high shelf, Butterworth Q, linear gain
        const double A = std::sqrt ((double) shelfGain);
        const double w0 = 2.0 * M_PI * 8100.0 / sampleRate;
        const double cw = std::cos (w0), sw = std::sin (w0);
        const double alpha = sw / (2.0 * 0.70710678);
        const double sqA = 2.0 * std::sqrt (A) * alpha;
        const double b0 = A * ((A + 1) + (A - 1) * cw + sqA);
        const double b1 = -2 * A * ((A - 1) + (A + 1) * cw);
        const double b2 = A * ((A + 1) + (A - 1) * cw - sqA);
        const double a0 = (A + 1) - (A - 1) * cw + sqA;
        const double a1 = 2 * ((A - 1) - (A + 1) * cw);
        const double a2 = (A + 1) - (A - 1) * cw - sqA;
        shelf.b0 = (float) (b0 / a0); shelf.b1 = (float) (b1 / a0); shelf.b2 = (float) (b2 / a0);
        shelf.a1 = (float) (a1 / a0); shelf.a2 = (float) (a2 / a0);
    }
    shelf.reset();
    dcBlocker.setup (30.0, sampleRate);
    dcBlocker.reset();

    // pre-buffering, as GuitarMLAmp::prepare does: let the network settle on silence
    if (loaded.load())
    {
        float silence[256];
        for (int i = 0; i < 5000; i += 256)
        {
            std::fill (std::begin (silence), std::end (silence), 0.0f);
            processModel (slot, silence, 256);
        }
    }
}

bool NeuralOverdrive::loadModel (const std::string& jsonText, std::string& error)
{
    nlohmann::json modelJson;
    try
    {
        modelJson = nlohmann::json::parse (jsonText);
    }
    catch (const std::exception& e)
    {
        error = e.what();
        return false;
    }

    // Wait for a swap still in flight (it only takes a few audio blocks).
    for (int i = 0; i < 200 && (swapRequested.load() || (playing.load() && fadeState != FadeState::Idle)); ++i)
        std::this_thread::sleep_for (std::chrono::milliseconds (5));

    const bool live = playing.load() && loaded.load();
    const int target = live ? 1 - activeSlot.load() : activeSlot.load();
    auto& slot = *slots[(size_t) target];

    try
    {
        const auto& modelData = modelJson.at ("model_data");
        const int numInputs = modelData.value ("input_size", 1);
        const int hiddenSize = modelData.value ("hidden_size", 0);
        slot.modelSampleRate = modelData.value ("sample_rate", 44100.0);

        if (numInputs == 1 && hiddenSize == 40)
        {
            loadLSTMModel (*slot.noCond, modelJson);
            slot.arch = Slot::Arch::NoCond;
        }
        else if (numInputs == 2 && hiddenSize == 40)
        {
            loadLSTMModel (*slot.cond, modelJson);
            slot.arch = Slot::Arch::Cond;
        }
        else
        {
            error = "unsupported model: only 40-unit LSTM models with 1 or 2 inputs";
            return false;
        }
    }
    catch (const std::exception& e)
    {
        error = e.what();
        return false;
    }

    applySlot (slot, processSampleRate);

    if (live)
        swapRequested.store (true, std::memory_order_release);
    else
        loaded.store (true);
    setDriver (driver);
    return true;
}

void NeuralOverdrive::setDriver (float value)
{
    driver = std::clamp (value, 0.0f, 1.0f);
    // Non-conditioned models: the drive is the input gain, -18..+18 dB, applied 12 dB lower.
    const float gainDb = -18.0f + 36.0f * driver - 12.0f;
    inGain.setTarget (std::pow (10.0f, gainDb / 20.0f));
    condition.setTarget (driver);
}

void NeuralOverdrive::processModel (Slot& slot, float* x, int n)
{
    if (slot.arch == Slot::Arch::NoCond)
    {
        auto& model = *slot.noCond;
        for (int i = 0; i < n; ++i)
        {
            float in = x[i] * inGain.next();
            x[i] = in + model.forward (&in);   // residual
        }
    }
    else if (slot.arch == Slot::Arch::Cond)
    {
        auto& model = *slot.cond;
        alignas (16) float input[4] {};
        for (int i = 0; i < n; ++i)
        {
            input[0] = x[i];
            input[1] = condition.next();
            x[i] += model.forward (input);   // residual
        }
    }
}

void NeuralOverdrive::process (float* x, int numSamples)
{
    playing.store (true, std::memory_order_relaxed);
    if (! loaded.load (std::memory_order_acquire))
        return;

    const bool gapBlock = fadeState == FadeState::Gap;
    if (gapBlock)
    {
        // swap at the silent gap block
        activeSlot.store (1 - activeSlot.load());
        swapRequested.store (false, std::memory_order_release);
    }
    else if (fadeState == FadeState::Idle && swapRequested.load (std::memory_order_acquire))
    {
        fadeState = FadeState::FadeOut;
    }

    auto& slot = *slots[(size_t) activeSlot.load()];
    processModel (slot, x, numSamples);

    for (int i = 0; i < numSamples; ++i)
    {
        float y = shelfActive ? shelf.process (x[i]) : x[i];
        x[i] = dcBlocker.process (y);
    }

    const int fadeSamples = std::max (1, (int) (modelFadeSeconds * (float) processSampleRate));
    const float step = 1.0f / (float) fadeSamples;
    const bool ramping = fadeState == FadeState::FadeOut || fadeState == FadeState::FadeIn;
    for (int i = 0; i < numSamples; ++i)
    {
        if (ramping)
        {
            overdriveFade = fadeState == FadeState::FadeOut ? std::max (0.0f, overdriveFade - step)
                                                            : std::min (1.0f, overdriveFade + step);
            x[i] *= overdriveFade;
        }
        else
        {
            x[i] *= gapBlock ? 0.0f : overdriveFade;
        }
    }

    if (fadeState == FadeState::FadeOut && overdriveFade <= 0.0f)
    {
        overdriveFade = 0.0f;
        fadeState = FadeState::Gap;
    }
    else if (fadeState == FadeState::FadeIn && overdriveFade >= 1.0f)
    {
        overdriveFade = 1.0f;
        fadeState = FadeState::Idle;
    }
    else if (gapBlock)
    {
        fadeState = FadeState::FadeIn;
    }
}

float NeuralOverdrive::Biquad::process (float x)
{
    const float y = b0 * x + z1;
    z1 = b1 * x - a1 * y + z2;
    z2 = b2 * x - a2 * y;
    return y;
}

void NeuralOverdrive::SvfHighpass::setup (double fc, double sr)
{
    g = (float) std::tan (M_PI * fc / sr);
    k = 1.41421356f;   // Q = 1/sqrt(2)
    a1 = 1.0f / (1.0f + g * (g + k));
    a2 = g * a1;
    a3 = g * a2;
}

float NeuralOverdrive::SvfHighpass::process (float x)
{
    const float v3 = x - ic2;
    const float v1 = a1 * ic1 + a2 * v3;
    const float v2 = ic2 + a2 * ic1 + a3 * v3;
    ic1 = 2.0f * v1 - ic1;
    ic2 = 2.0f * v2 - ic2;
    return x - k * v1 - v2;
}

void Disperser::prepare (double newSampleRate)
{
    filter.setSampleRate (newSampleRate);
    filter.setStages (dfl::DispersionFilter::MAX_STAGES);
    filter.setSpread (2.0);
    filter.setQ (1.0);
    filter.reset();
    active = false;
}

void Disperser::process (float* x, int numSamples)
{
    if (amount <= 0.0f)
    {
        active = false;
        return;
    }
    const double target = std::log (cornerFor (amount));
    if (! active)
    {
        active = true;
        filter.reset();
        logCorner = target;
        filter.setCenterFreq (std::exp (logCorner));
    }
    for (int start = 0; start < numSamples; start += updateInterval)
    {
        if (std::abs (target - logCorner) > 1.0e-4)
        {
            logCorner += 0.1 * (target - logCorner);
            filter.setCenterFreq (std::exp (logCorner));
        }
        const int end = std::min (numSamples, start + updateInterval);
        for (int n = start; n < end; ++n)
            x[n] = (float) filter.process (x[n]);
    }
}

} // namespace jc303
