// SPDX-License-Identifier: GPL-3.0-or-later
//
// Minimal stand-in for <JuceHeader.h> used by the Android build.
//
// The JC303 sequencer (src/sequencer/AcidSequencer303.h) is shared, unmodified, with the
// desktop plugin. It only needs a handful of JUCE helpers: a spin lock, the clamp/min/max
// templates, the millisecond clock and an iterable MIDI buffer. This header provides
// just those, so the Android app links no JUCE code at all.

#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <thread>

#define JUCE_DECLARE_NON_COPYABLE_WITH_LEAK_DETECTOR(className) \
    className (const className&) = delete;                       \
    className& operator= (const className&) = delete;

namespace juce
{

template <typename T>
constexpr T jlimit (T lowerLimit, T upperLimit, T value) noexcept
{
    return value < lowerLimit ? lowerLimit : (upperLimit < value ? upperLimit : value);
}

template <typename T>
constexpr T jmin (T a, T b) noexcept { return b < a ? b : a; }

template <typename T>
constexpr T jmax (T a, T b) noexcept { return a < b ? b : a; }

class SpinLock
{
public:
    SpinLock() = default;
    SpinLock (const SpinLock&) = delete;
    SpinLock& operator= (const SpinLock&) = delete;

    void enter() const noexcept
    {
        for (int spins = 0; flag.exchange (true, std::memory_order_acquire); ++spins)
            if (spins > 64)
                std::this_thread::yield();
    }

    bool tryEnter() const noexcept { return ! flag.exchange (true, std::memory_order_acquire); }
    void exit() const noexcept { flag.store (false, std::memory_order_release); }

    class ScopedLockType
    {
    public:
        explicit ScopedLockType (const SpinLock& l) noexcept : lock (l) { lock.enter(); }
        ~ScopedLockType() { lock.exit(); }
    private:
        const SpinLock& lock;
    };

    class ScopedTryLockType
    {
    public:
        explicit ScopedTryLockType (const SpinLock& l) noexcept : lock (l), locked (l.tryEnter()) {}
        ~ScopedTryLockType() { if (locked) lock.exit(); }
        bool isLocked() const noexcept { return locked; }
    private:
        const SpinLock& lock;
        bool locked;
    };

private:
    mutable std::atomic<bool> flag { false };
};

struct Time
{
    static int64_t currentTimeMillis() noexcept
    {
        using namespace std::chrono;
        return duration_cast<milliseconds> (system_clock::now().time_since_epoch()).count();
    }
};

// A 1..3 byte MIDI message (no SysEx: the engine ignores it).
class MidiMessage
{
public:
    MidiMessage() = default;
    MidiMessage (uint8_t b0, uint8_t b1 = 0, uint8_t b2 = 0) noexcept : data { b0, b1, b2 } {}

    uint8_t status() const noexcept       { return data[0]; }
    int  getChannel() const noexcept      { return (data[0] & 0xf0) != 0xf0 ? (data[0] & 0x0f) + 1 : 0; }
    bool isNoteOn() const noexcept        { return (data[0] & 0xf0) == 0x90 && data[2] != 0; }
    bool isNoteOff() const noexcept       { return (data[0] & 0xf0) == 0x80 || ((data[0] & 0xf0) == 0x90 && data[2] == 0); }
    int  getNoteNumber() const noexcept   { return data[1]; }
    uint8_t getVelocity() const noexcept  { return data[2]; }
    bool isController() const noexcept    { return (data[0] & 0xf0) == 0xb0; }
    int  getControllerNumber() const noexcept { return data[1]; }
    int  getControllerValue() const noexcept  { return data[2]; }
    bool isAllNotesOff() const noexcept   { return isController() && data[1] == 123; }
    bool isPitchWheel() const noexcept    { return (data[0] & 0xf0) == 0xe0; }
    int  getPitchWheelValue() const noexcept { return data[1] | (data[2] << 7); }
    bool isMidiStart() const noexcept     { return data[0] == 0xfa; }
    bool isMidiContinue() const noexcept  { return data[0] == 0xfb; }
    bool isMidiStop() const noexcept      { return data[0] == 0xfc; }
    bool isMidiClock() const noexcept     { return data[0] == 0xf8; }

private:
    std::array<uint8_t, 3> data {};
};

struct MidiMessageMetadata
{
    MidiMessage message;
    int samplePosition = 0;
    const MidiMessage& getMessage() const noexcept { return message; }
};

// Fixed-capacity, allocation-free MIDI event list for the audio thread.
class MidiBuffer
{
public:
    static constexpr int capacity = 512;

    void clear() noexcept { count = 0; }
    int getNumEvents() const noexcept { return count; }

    // Keeps events sorted by sample position (stable), as juce::MidiBuffer does.
    bool addEvent (const MidiMessage& m, int samplePosition) noexcept
    {
        if (count >= capacity)
            return false;
        int i = count++;
        while (i > 0 && events[(size_t) i - 1].samplePosition > samplePosition)
        {
            events[(size_t) i] = events[(size_t) i - 1];
            --i;
        }
        events[(size_t) i] = { m, samplePosition };
        return true;
    }

    const MidiMessageMetadata* begin() const noexcept { return events.data(); }
    const MidiMessageMetadata* end() const noexcept   { return events.data() + count; }

private:
    std::array<MidiMessageMetadata, capacity> events {};
    int count = 0;
};

} // namespace juce
