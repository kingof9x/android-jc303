// SPDX-License-Identifier: GPL-3.0-or-later
//
// Parameter indices shared by the native engine and the Kotlin UI.
// The order and IDs match the desktop plugin's parameter IDs (src/JC303.cpp), so presets
// load unchanged. The Kotlin side (Params.kt) holds the ranges, defaults and labels and
// checks at start-up that its list matches kParamIds below.

#pragma once

#define JC303_PARAM_LIST(X) \
    X(WAVEFORM, "waveform") \
    X(TUNING, "tuning") \
    X(CUTOFF, "cutoff") \
    X(RESONANCE, "resonance") \
    X(ENVMOD, "envmod") \
    X(DECAY, "decay") \
    X(ACCENT, "accent") \
    X(VOLUME, "volume") \
    X(REVERSE_GATE, "reverseGate") \
    X(NORMAL_DECAY, "normalDecay") \
    X(ACCENT_DECAY, "accentDecay") \
    X(ACCENT_SWEEP, "accentSweep") \
    X(FEEDBACK_FILTER, "feedbackFilter") \
    X(SOFT_ATTACK, "softAttack") \
    X(SLIDE_TIME, "slideTime") \
    X(SQR_DRIVER, "sqrDriver") \
    X(SWITCH_MOD, "switchModState") \
    X(LFO_WAVEFORM, "lfoWaveform") \
    X(LFO_RATE, "lfoRate") \
    X(LFO_DEPTH, "lfoDepth") \
    X(LFO_DESTINATION, "lfoDestination") \
    X(LFO_PHASE, "lfoPhase") \
    X(LFO_SYNC, "lfoSync") \
    X(LFO_CONTOUR, "lfoContour") \
    X(MOD_SLOT2_DEST, "modSlot2Dest") \
    X(MOD_SLOT2_AMOUNT, "modSlot2Amount") \
    X(MOD_SLOT3_SOURCE, "modSlot3Source") \
    X(MOD_SLOT3_DEST, "modSlot3Dest") \
    X(MOD_SLOT3_AMOUNT, "modSlot3Amount") \
    X(MOD_SLOT4_SOURCE, "modSlot4Source") \
    X(MOD_SLOT4_DEST, "modSlot4Dest") \
    X(MOD_SLOT4_AMOUNT, "modSlot4Amount") \
    X(OVERDRIVE_MODEL_INDEX, "overdriveModelIndex") \
    X(OVERDRIVE_LEVEL, "overdriveLevel") \
    X(OVERDRIVE_DRY_WET, "overdriveDryWet") \
    X(SWITCH_OVERDRIVE, "switchOverdriveState") \
    X(OVERDRIVE_DISPERSE, "overdriveDisperse") \
    X(OVERDRIVE_PRE_VCA, "overdrivePreVca") \
    X(FILTER_TYPE, "filterType") \
    X(OSC_MODEL, "oscModel") \
    X(JUNO_WAVE, "junoWave") \
    X(SUPER_DETUNE, "superDetune") \
    X(SUPER_MIX, "superMix") \
    X(SHAPER_MODE, "shaperMode") \
    X(SHAPE_DRIFT, "shapeDrift") \
    X(SHAPER_SPLIT, "shaperSplit") \
    X(SQUARE_MODEL, "squareModel") \
    X(FILTER_DRIVE, "filterDrive") \
    X(FILTER_MORPH, "filterMorph") \
    X(BASS_COMP, "bassComp") \
    X(FILTER_FM, "filterFm") \
    X(RES_TRIM, "resTrim") \
    X(FILTER_QUALITY, "filterQuality") \
    X(FILTER_TENSION, "filterTension") \
    X(FILTER_BIAS, "filterBias") \
    X(FILTER_RAIL, "filterRail") \
    X(SEQ_GEN_FILL, "seqGenerativeFill") \
    X(SEQ_GEN_ACCENT, "seqGenerativeAccentProbability") \
    X(SEQ_GEN_SLIDE, "seqGenerativeSlideProbability") \
    X(SEQ_GEN_TIE, "seqGenerativeTieProbability") \
    X(NUMBER_OF_TONES, "numberOfTones") \
    X(LOWER_NOTE, "lowerNote") \
    X(RANGE_NOTE, "rangeNote") \
    X(SEQ_SYNC_MODE, "seqSyncMode") \
    X(SEQ_START_MODE, "seqStartMode") \
    X(SEQ_LENGTH, "seqLength") \
    X(SEQ_TEMPO, "seqTempo") \
    X(SEQ_TRANSPOSE, "seqTranspose") \
    X(SEQ_SHIFT, "seqShift") \
    X(SEQ_PITCH_ROTATE, "seqPitchRotate") \
    X(SEQ_PITCH_LENGTH, "seqPitchLength") \
    X(SEQ_SWING, "seqSwing") \
    X(SEQ_CPU_TIMING, "seqCpuTiming") \
    X(SUB_OSC_GAIN, "subOscGain") \
    X(SUB_OSC_BLEND, "subOscBlend")

namespace jc303
{
enum Param : int
{
#define JC303_ENUM_ENTRY(name, id) P_##name,
    JC303_PARAM_LIST (JC303_ENUM_ENTRY)
#undef JC303_ENUM_ENTRY
    NUM_PARAMS
};

inline constexpr const char* kParamIds[NUM_PARAMS] = {
#define JC303_ID_ENTRY(name, id) id,
    JC303_PARAM_LIST (JC303_ID_ENTRY)
#undef JC303_ID_ENTRY
};
} // namespace jc303
