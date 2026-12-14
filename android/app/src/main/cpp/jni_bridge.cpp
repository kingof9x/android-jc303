// SPDX-License-Identifier: GPL-3.0-or-later
//
// JNI bridge and Oboe audio output for the Android app. One engine per process.

#include <jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <memory>
#include <mutex>
#include <string>

#include "Engine.h"

#define LOG_TAG "JC303"
#define LOGI(...) __android_log_print (ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print (ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace
{

// Flush denormals to zero inside the audio callback (the filters decay into them).
struct ScopedNoDenormals
{
#if defined(__aarch64__)
    uint64_t saved = 0;
    ScopedNoDenormals()
    {
        asm volatile ("mrs %0, fpcr" : "=r"(saved));
        const uint64_t fz = saved | (1ull << 24);
        asm volatile ("msr fpcr, %0" : : "r"(fz));
    }
    ~ScopedNoDenormals() { asm volatile ("msr fpcr, %0" : : "r"(saved)); }
#elif defined(__x86_64__) || defined(__i386__)
    unsigned int saved = 0;
    ScopedNoDenormals()
    {
        saved = __builtin_ia32_stmxcsr();
        __builtin_ia32_ldmxcsr (saved | 0x8040);   // FTZ | DAZ
    }
    ~ScopedNoDenormals() { __builtin_ia32_ldmxcsr (saved); }
#endif
};

class AudioOutput : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback
{
public:
    explicit AudioOutput (jc303::Engine& e) : engine (e) {}

    bool start()
    {
        std::lock_guard<std::mutex> lock (streamMutex);
        if (stream != nullptr)
            return true;
        return openAndStart();
    }

    void stop()
    {
        std::lock_guard<std::mutex> lock (streamMutex);
        closeStream();
    }

    int sampleRate() const { return currentSampleRate; }

    oboe::DataCallbackResult onAudioReady (oboe::AudioStream*, void* audioData, int32_t numFrames) override
    {
        ScopedNoDenormals noDenormals;
        engine.process (static_cast<float*> (audioData), numFrames, channelCount);
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose (oboe::AudioStream*, oboe::Result error) override
    {
        // e.g. headphones unplugged: reopen on the new default device
        LOGI ("stream closed (%s), reopening", oboe::convertToText (error));
        std::lock_guard<std::mutex> lock (streamMutex);
        stream.reset();
        openAndStart();
    }

private:
    bool openAndStart()
    {
        oboe::AudioStreamBuilder builder;
        builder.setDirection (oboe::Direction::Output)
            ->setPerformanceMode (oboe::PerformanceMode::LowLatency)
            ->setSharingMode (oboe::SharingMode::Exclusive)
            ->setFormat (oboe::AudioFormat::Float)
            ->setChannelCount (oboe::ChannelCount::Stereo)
            ->setUsage (oboe::Usage::Media)
            ->setContentType (oboe::ContentType::Music)
            ->setDataCallback (this)
            ->setErrorCallback (this);

        std::shared_ptr<oboe::AudioStream> s;
        auto result = builder.openStream (s);
        if (result != oboe::Result::OK)
        {
            LOGE ("openStream failed: %s", oboe::convertToText (result));
            return false;
        }
        channelCount = s->getChannelCount();
        currentSampleRate = s->getSampleRate();
        // a couple of bursts of buffer: low latency without crackles on busy phones
        s->setBufferSizeInFrames (s->getFramesPerBurst() * 2);

        engine.prepare ((double) currentSampleRate);

        result = s->requestStart();
        if (result != oboe::Result::OK)
        {
            LOGE ("requestStart failed: %s", oboe::convertToText (result));
            s->close();
            return false;
        }
        LOGI ("audio running: %d Hz, %d ch, burst %d", currentSampleRate, channelCount, s->getFramesPerBurst());
        stream = s;
        return true;
    }

    void closeStream()
    {
        if (stream != nullptr)
        {
            stream->stop();
            stream->close();
            stream.reset();
        }
    }

    jc303::Engine& engine;
    std::mutex streamMutex;
    std::shared_ptr<oboe::AudioStream> stream;
    int channelCount = 2;
    int currentSampleRate = 48000;
};

jc303::Engine& engine()
{
    static jc303::Engine instance;
    return instance;
}

AudioOutput& audio()
{
    static AudioOutput instance (engine());
    return instance;
}

std::string toString (JNIEnv* env, jstring s)
{
    if (s == nullptr)
        return {};
    const char* chars = env->GetStringUTFChars (s, nullptr);
    std::string out (chars != nullptr ? chars : "");
    if (chars != nullptr)
        env->ReleaseStringUTFChars (s, chars);
    return out;
}

bool validStep (jint step) { return step >= 0 && step < SEQ303_STEP_MAX; }

} // namespace

#define JNI_FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_midilab_jc303_NativeEngine_##name

JNI_FN (jobjectArray, paramIds) (JNIEnv* env, jclass)
{
    auto stringClass = env->FindClass ("java/lang/String");
    auto array = env->NewObjectArray (jc303::NUM_PARAMS, stringClass, nullptr);
    for (int i = 0; i < jc303::NUM_PARAMS; ++i)
        env->SetObjectArrayElement (array, i, env->NewStringUTF (jc303::kParamIds[i]));
    return array;
}

JNI_FN (jboolean, startAudio) (JNIEnv*, jclass) { return audio().start(); }
JNI_FN (void, stopAudio) (JNIEnv*, jclass) { audio().stop(); }
JNI_FN (jint, sampleRate) (JNIEnv*, jclass) { return audio().sampleRate(); }

JNI_FN (void, setParam) (JNIEnv*, jclass, jint index, jfloat value) { engine().setParam (index, value); }
JNI_FN (jfloat, getParam) (JNIEnv*, jclass, jint index) { return engine().getParam (index); }

JNI_FN (void, pushMidi) (JNIEnv*, jclass, jint b0, jint b1, jint b2)
{
    engine().pushMidi ((uint8_t) b0, (uint8_t) b1, (uint8_t) b2);
}

JNI_FN (void, seqCommand) (JNIEnv*, jclass, jint command)
{
    engine().seqCommand ((jc303::Engine::SeqCommand) command);
}

// Packs the sequencer state for the UI. Steps 0..15: note | rest<<8 | accent<<9 | slide<<10 | tie<<11
// | mute<<12 | hammer<<13 | reverse<<14. Then: current step, pitch playhead, length, flags, rec step.
JNI_FN (void, getSeqState) (JNIEnv* env, jclass, jintArray out)
{
    auto& seq = engine().sequencer();
    jint values[SEQ303_STEP_MAX + 5];
    for (int i = 0; i < SEQ303_STEP_MAX; ++i)
        values[i] = seq.getRawNote (i) | (! seq.stepOn (i) ? 1 << 8 : 0) | (seq.accentOn (i) ? 1 << 9 : 0)
                  | (seq.slideOn (i) ? 1 << 10 : 0) | (seq.tieOn (i) ? 1 << 11 : 0) | (seq.stepMuteOn (i) ? 1 << 12 : 0)
                  | (seq.hammerOn (i) ? 1 << 13 : 0) | (seq.reverseOn (i) ? 1 << 14 : 0);
    values[SEQ303_STEP_MAX + 0] = seq.getCurrentStep();
    values[SEQ303_STEP_MAX + 1] = seq.getPitchPlayhead();
    values[SEQ303_STEP_MAX + 2] = seq.getTrackLength();
    values[SEQ303_STEP_MAX + 3] = (seq.isRunning() ? 1 : 0) | (seq.isRecOn() ? 2 : 0) | (seq.getReversePlayback() ? 4 : 0)
                                | (seq.getClockAlive() ? 8 : 0) | (seq.canUndo() ? 16 : 0) | (seq.canRedo() ? 32 : 0)
                                | (engine().isCustomTuning() ? 64 : 0);
    values[SEQ303_STEP_MAX + 4] = seq.getRecStep();
    const jsize n = std::min<jsize> (env->GetArrayLength (out), SEQ303_STEP_MAX + 5);
    env->SetIntArrayRegion (out, 0, n, values);
}

JNI_FN (void, setStepFlag) (JNIEnv*, jclass, jint step, jint flag, jboolean on)
{
    if (! validStep (step))
        return;
    auto& seq = engine().sequencer();
    switch (flag)
    {
        case 0: seq.setRest (step, on); break;
        case 1: seq.setAccent (step, on); break;
        case 2: seq.setSlide (step, on); break;
        case 3: seq.setTie (step, on); break;
        case 4: seq.setStepMute (step, on); break;
        case 5: seq.setHammer (step, on); break;
        case 6: seq.setReverse (step, on); break;
        default: break;
    }
}

JNI_FN (void, setStepNote) (JNIEnv*, jclass, jint step, jint note)
{
    if (validStep (step) && note >= 0 && note <= 127)
        engine().sequencer().setStepData (step, (uint8_t) note);
}

JNI_FN (void, setRecState) (JNIEnv*, jclass, jboolean on, jint step)
{
    auto& seq = engine().sequencer();
    seq.setRecState (on);
    if (on && validStep (step))
        seq.setRecStep ((uint8_t) step);
}

JNI_FN (void, setRecStep) (JNIEnv*, jclass, jint step)
{
    if (validStep (step))
        engine().sequencer().setRecStep ((uint8_t) step);
}

JNI_FN (void, recNoteKeepFlags) (JNIEnv*, jclass, jint note)
{
    if (note >= 0 && note <= 127)
        engine().sequencer().recNoteKeepFlags ((uint8_t) note);
}

JNI_FN (void, recRest) (JNIEnv*, jclass) { engine().sequencer().recRest(); }

JNI_FN (void, setReversePlayback) (JNIEnv*, jclass, jboolean on) { engine().sequencer().setReversePlayback (on); }

JNI_FN (jstring, loadOverdriveModel) (JNIEnv* env, jclass, jstring json)
{
    std::string error;
    if (engine().loadOverdriveModel (toString (env, json), error))
        return nullptr;
    return env->NewStringUTF (error.empty() ? "invalid model" : error.c_str());
}

JNI_FN (jstring, loadTuning) (JNIEnv* env, jclass, jstring text, jstring name)
{
    std::string error;
    if (engine().loadTuning (toString (env, text), toString (env, name), error))
        return nullptr;
    return env->NewStringUTF (error.empty() ? "invalid tuning file" : error.c_str());
}

JNI_FN (void, resetTuning) (JNIEnv*, jclass) { engine().resetTuning(); }

JNI_FN (jbyteArray, getPattern) (JNIEnv* env, jclass)
{
    const auto data = engine().getPatternData();
    auto array = env->NewByteArray ((jsize) data.size());
    env->SetByteArrayRegion (array, 0, (jsize) data.size(), reinterpret_cast<const jbyte*> (data.data()));
    return array;
}

JNI_FN (jboolean, setPattern) (JNIEnv* env, jclass, jbyteArray array)
{
    if (array == nullptr)
        return false;
    std::vector<uint8_t> data ((size_t) env->GetArrayLength (array));
    env->GetByteArrayRegion (array, 0, (jsize) data.size(), reinterpret_cast<jbyte*> (data.data()));
    return engine().setPatternData (data);
}

JNI_FN (void, markSeqOffsetsApplied) (JNIEnv*, jclass) { engine().markSeqOffsetsApplied(); }

// ── WASP (all on the UI thread) ──────────────────────────────────────────────
namespace
{
wasp::Model& waspModel()
{
    static wasp::Model model (engine().waspPlayer());
    return model;
}

jobjectArray stringArray (JNIEnv* env, int n, const char* (*name) (int))
{
    auto array = env->NewObjectArray (n, env->FindClass ("java/lang/String"), nullptr);
    for (int i = 0; i < n; ++i)
        env->SetObjectArrayElement (array, i, env->NewStringUTF (name (i)));
    return array;
}
} // namespace

JNI_FN (jobjectArray, waspParamIds) (JNIEnv* env, jclass)
{
    return stringArray (env, wasp::NUM_PARAMS, [] (int i) { return wasp::kParamInfo[i].id; });
}
JNI_FN (jobjectArray, waspScaleNames) (JNIEnv* env, jclass)
{
    return stringArray (env, wasp::kNumScales, [] (int i) { return wasp::kScales[i].name; });
}
JNI_FN (jobjectArray, waspDivisionNames) (JNIEnv* env, jclass)
{
    return stringArray (env, 8, [] (int i) { return wasp::kDivisions[i].name; });
}

JNI_FN (jint, waspGet) (JNIEnv*, jclass, jint param) { return waspModel().get (std::clamp ((int) param, 0, wasp::NUM_PARAMS - 1)); }
JNI_FN (void, waspSet) (JNIEnv*, jclass, jint param, jint value)
{
    waspModel().set (param, value);
    engine().setNoteThru (! waspModel().notesConsumed());
}
JNI_FN (void, waspGenerate) (JNIEnv*, jclass) { waspModel().generate(); }
JNI_FN (jboolean, waspLocked) (JNIEnv*, jclass, jint layer) { return waspModel().locked (layer & 3); }
JNI_FN (void, waspSetLock) (JNIEnv*, jclass, jint layer, jboolean on) { waspModel().setLock (layer & 3, on); }
JNI_FN (jint, waspStep) (JNIEnv*, jclass, jint layer, jint step) { return waspModel().stepValue (layer & 3, step); }
JNI_FN (void, waspSetStep) (JNIEnv*, jclass, jint layer, jint step, jint value) { waspModel().setStepValue (layer & 3, step, value); }

/** [0..15] note | velocity << 8 | active << 16 | slide << 17 | accent << 18; [16] length */
JNI_FN (void, waspRendered) (JNIEnv* env, jclass, jintArray out)
{
    jint v[17] {};
    const auto& r = waspModel().rendered();
    for (int i = 0; i < wasp::kSteps; ++i)
    {
        const auto& s = r.step[i];
        v[i] = s.note | (s.velocity << 8) | ((s.active && i < r.length) ? 1 << 16 : 0) | (s.slide ? 1 << 17 : 0) | (s.accent ? 1 << 18 : 0);
    }
    v[16] = r.length;
    env->SetIntArrayRegion (out, 0, 17, v);
}

/** [0] playing [1] play step [2] bar [3] current slot [4] chain on [5] chain position [6] WASP is the
    active sequencer [7] a pattern is queued */
JNI_FN (void, waspPlayState) (JNIEnv* env, jclass, jintArray out)
{
    auto& p = engine().waspPlayer();
    auto& m = waspModel();
    const jint v[8] = { p.isRunning() ? 1 : 0, p.currentStep(), p.barCount(), m.currentSlot(),
                        m.chainPlaying() ? 1 : 0, m.chainPosition(), engine().isWaspActive() ? 1 : 0, p.hasQueued() ? 1 : 0 };
    env->SetIntArrayRegion (out, 0, 8, v);
}

JNI_FN (void, waspTransport) (JNIEnv*, jclass, jboolean play)
{
    if (play)
        waspModel().onStart();
    engine().waspTransport (play);
}

JNI_FN (jboolean, waspSlotFull) (JNIEnv*, jclass, jint i) { return i >= 0 && i < wasp::kSlots && waspModel().slotFull (i); }
/** 0 store, 1 recall, 2 copy, 3 paste, 4 clear */
JNI_FN (jboolean, waspSlotOp) (JNIEnv*, jclass, jint op, jint i)
{
    auto& m = waspModel();
    switch (op)
    {
        case 0: m.storeSlot (i); return true;
        case 1: m.recallSlot (i); return true;
        case 2: m.copySlot (i); return true;
        case 3: return m.pasteSlot (i);
        case 4: m.clearSlot (i); return true;
        default: return false;
    }
}

JNI_FN (jintArray, waspChain) (JNIEnv* env, jclass)
{
    const auto& c = waspModel().chain();
    auto array = env->NewIntArray ((jsize) c.size());
    if (! c.empty())
        env->SetIntArrayRegion (array, 0, (jsize) c.size(), reinterpret_cast<const jint*> (c.data()));
    return array;
}
JNI_FN (void, waspSetChain) (JNIEnv* env, jclass, jintArray array)
{
    const jsize n = std::min<jsize> (env->GetArrayLength (array), wasp::kChainMax);
    std::vector<int> c ((size_t) n);
    if (n > 0)
        env->GetIntArrayRegion (array, 0, n, reinterpret_cast<jint*> (c.data()));
    waspModel().chain() = c;
}
JNI_FN (void, waspChainPlay) (JNIEnv*, jclass, jboolean on) { waspModel().chainPlay (on); }

JNI_FN (void, waspNote) (JNIEnv*, jclass, jint note, jboolean on)
{
    if (on) waspModel().noteOn (note);
    else    waspModel().noteOff (note);
}

JNI_FN (void, waspPoll) (JNIEnv*, jclass)
{
    waspModel().poll();
    engine().setNoteThru (! waspModel().notesConsumed());
}

JNI_FN (jbyteArray, waspSave) (JNIEnv* env, jclass)
{
    const auto data = waspModel().save();
    auto array = env->NewByteArray ((jsize) data.size());
    env->SetByteArrayRegion (array, 0, (jsize) data.size(), reinterpret_cast<const jbyte*> (data.data()));
    return array;
}
JNI_FN (jboolean, waspLoad) (JNIEnv* env, jclass, jbyteArray array)
{
    if (array == nullptr) return false;
    std::vector<uint8_t> data ((size_t) env->GetArrayLength (array));
    env->GetByteArrayRegion (array, 0, (jsize) data.size(), reinterpret_cast<jbyte*> (data.data()));
    const bool ok = waspModel().load (data);
    engine().setNoteThru (! waspModel().notesConsumed());
    return ok;
}
