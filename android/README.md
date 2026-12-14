# JC303 for Android

An Android port of JC303: the Open303 TB-303 engine, the Aciduino sequencer, the GuitarML neural
overdrive and the midilabv2 panel. It shares the DSP and sequencer sources in `../src` with the
desktop plugin. A small JUCE shim (`app/src/main/cpp/juce_shim`) stands in for JUCE, and Oboe
handles low-latency audio output.

The app runs in landscape only. The panel uses the desktop editor's 930 x 540 layout and artwork,
scaled to fit the screen.

## Build

Run this from this folder. It needs JDK 17 and the Android SDK; Gradle installs the NDK and CMake.

```bash
./gradlew assembleDebug
```

The APK is at `app/build/outputs/apk/debug/`. GitHub Actions builds it on every push
(`.github/workflows/android.yml`).

## Touch controls

The desktop uses the mouse and modifier keys. On Android they map like this:

| Desktop | Android |
|---|---|
| Drag a knob | Drag up/down (or right/left) |
| Double-click a knob | Double-tap: reset to default |
| Shift-click a step note | Long-press: reverse step |
| Shift-click accent / slide | Long-press: mute / hammer |
| Shift-click PLAY | Long-press: play reversed, or flip direction |
| Right-click a step LED | Long-press: set pattern length |
| Shift / Alt + gen | Long-press gen: pitches or rhythm only |
| Shift-click a mod knob | Long-press: assign the selected MOD-page row |
| Right-click TUNING | Long-press: load a `.tun` file or reset |
| Drop a model file | Long-press DRIVE: choose or import a model `.json` |
| Mouse wheel on the keyboard | Swipe up/down: octave up/down |
| Type a preset name on the LCD | Save / New / Rename / Delete open a dialog |

Tap the LCD's item row to open a list picker for it.

Any MIDI source connected to the device (USB, Bluetooth or virtual) is used for input: notes, pitch
bend, MIDI clock and start/stop. Set *Sync Mode* to *Midi Clock* to follow an external clock.
There is no host sync, because there is no host.

## Licence

GPL-3.0, as for the rest of JC303. Bundled third-party code keeps its own licence: Open303 and
Aciduino (MIT), RTNeural (BSD-3), math_approx and the dispersion filter (see their headers).
