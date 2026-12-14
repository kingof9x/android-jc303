// SPDX-License-Identifier: GPL-3.0-or-later
//
// JNI bridge and Oboe audio output for the Android app. One engine per process.

#include <jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>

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
