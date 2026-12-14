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

## WASP sequencer

WASP is a second sequencer for the same 303 voice. It generates acid lines from rules: there is no
AI and no sample data. It has its own screen: tap **WASP >** beside the logo, and **< 303** to go
back. Only one sequencer plays at a time. Pressing PLAY on either screen stops the other one.
Both share the tempo.

**MAIN**
- **GENERATE** builds 16 note and octave patterns and 16 gate and accent patterns.
  - **TYPE** picks the note pattern, from random intervals (1) to acid phrasing (16).
  - **DENSITY** picks the rhythm, from two notes (1) to every step (16). Denser patterns contain
    the sparser ones.
  - So one Generate holds 256 lines to move between.
- **STEPS** sets the loop length. **OFFSET** sets the start step.
- **ACCENT** sets how many accents there are: at 0 there are none; above 50 the low accents
  count too.
- **GATE** scales the note lengths. Long notes slide into the next note, as on a 303. A slide into
  the same pitch is a tie.
- **ROOT**, **SCALE** (22 scales; tap the knob for a list), **TRANSP** (transpose), **DIV**
  (step length), **SWING** and **JITTER** (random skips, repeats and jumps back).
- **RESET** restarts the pattern every n bars. With odd step counts this gives polymeter.
- **AUTO GEN** generates a new line every n bars.
- **OCT LO** / **OCT HI** set the octave range. **DIR** is forward, backward or pendulum.
- **TIES** generates more long notes.
- **ALGO / ARP**: ARP plays the line with the notes you hold, on MIDI or the on-screen keyboard.
  **NEW ON** picks when a new chord brings a new line: Always, Change or Once (Once remembers the
  line for each chord).
- **ROOT MIDI** lets incoming MIDI notes set the root in ALGO mode.

**EDIT**: tabs for the Note, Accent, Gate and Octave layers. Tap or drag in the grid to set a step.
The dot on each tab locks that layer: GENERATE then leaves it alone. So you can keep a rhythm and
generate new notes, or keep the notes and generate new rhythms.

**SLOTS**
- 128 slots in banks A to H. Tap an empty slot to store the current pattern there. Tap a full
  slot to recall it: at the next bar if WASP is playing.
- Hold a slot for store, copy, paste, clear and add to chain.
- **CHAIN** plays slots in order and advances every bar or at the end of each pattern. Tap a chain
  cell to put the selected slot there, and hold it to remove it. Recalling a slot by hand stops the
  chain.

WASP follows MIDI clock when Sync Mode (Sequencer page of the 303 menu) is Midi Clock. Its patterns,
slots and chain are saved with the app.

WASP is inspired by the feature set of STING, a commercial acid sequencer from if-tah.com. It is a
separate implementation, built from STING's published manual; it uses none of STING's code or
artwork.

## Licence

GPL-3.0, as for the rest of JC303. Bundled third-party code keeps its own licence: Open303 and
Aciduino (MIT), RTNeural (BSD-3), math_approx and the dispersion filter (see their headers).
