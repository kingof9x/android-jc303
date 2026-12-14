// SPDX-License-Identifier: GPL-3.0-or-later
package com.midilab.jc303

import android.content.Context
import java.io.File

/**
 * The GuitarML overdrive models: the 37 built in to the desktop plugin, in the same order
 * (src/dsp/guitarml-byod/processors/drive/GuitarMLAmp.h), then any .json models the user imports.
 */
class OverdriveModels(private val context: Context) {
    class Model(val name: String, val asset: String? = null, val file: File? = null)

    val userDir = File(context.filesDir, "overdrive_models")
    var models: List<Model> = emptyList()
        private set

    fun refresh() {
        val user = userDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedBy { it.name.lowercase() }
            ?.map { Model(it.nameWithoutExtension.replace('_', ' '), file = it) } ?: emptyList()
        models = BUILT_IN.map { (file, name) -> Model(name, asset = "overdrive_models/$file") } + user
        Params["overdriveModelIndex"].max = (models.size - 1).toFloat()
    }

    fun names(): List<String> = models.map { it.name }

    fun readJson(index: Int): String? {
        val m = models.getOrNull(index) ?: return null
        return try {
            m.asset?.let { a -> context.assets.open(a).bufferedReader().use { it.readText() } }
                ?: m.file?.readText()
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        val BUILT_IN: List<Pair<String, String>> = listOf(
            "TS9_DriveKnob.json" to "Ibanez TS9",
            "Ibanez_Mostortion_Clone_GainKnob.json" to "Ibanez Mostortion Clone",
            "Mooer_CaliMkIV_GainKnob.json" to "Mooer CaliMkIV",
            "BossMT2_PedalHighGain.json" to "Boss MT2",
            "ProcoRatPedal_HighGain.json" to "Pro Co RAT Distortion",
            "MXR78_pedal_DistKnob.json" to "MXR 78",
            "Ibanez808TubeScreamer.json" to "Ibanez TS808",
            "RevvG3_Pedal_GainKnob.json" to "RevvG3 Pedal GainKnob",
            "Jeckyl_and_Hyde_Distortion_DriveKnob.json" to "Jeckyl and Hyde Distortion DriveKnob",
            "Friedman_BEOD_Pedal_GainKnob.json" to "Friedman BEOD Pedal GainKnob",
            "BlackstarHT40_AmpClean.json" to "BlackstarHT40 AmpClean",
            "MesaMiniRec_HighGain_DirectOut.json" to "MesaMiniRec HighGain DirectOut",
            "Splawn_OD_FractalFM3_HighGain.json" to "Splawn OD Fractal FM3 HighGain",
            "EthosLeadChan_GainKnob.json" to "EthosLeadChan GainKnob",
            "PrincetonAmp_Clean.json" to "PrincetonAmp Clean",
            "DumbleKit_HighG_DirectOut.json" to "DumbleKit HighG DirectOut",
            "BlackstarHT40_GainKnob_SM57mic.json" to "BlackstarHT40 GainKnob SM57mic",
            "TRexMudhoney_plus_PorkLoin_HighGain.json" to "TRexMudhoney plus PorkLoin HighGain",
            "PrinceOfToneClone_OD_Knob.json" to "PrinceOfTone Clone OD Knob",
            "PorkLoinPedal_LowGain.json" to "PorkLoinPedal LowGain",
            "PrinceOfToneClone_Dist_Knob.json" to "PrinceOfToneClone Dist Knob",
            "AguilarAgro_Bright_Bass.json" to "AguilarAgro Bright Bass",
            "AguilarAgro_Dark_Bass.json" to "AguilarAgro Dark Bass",
            "BadCat50_MedGain_PREAMP.json" to "BadCat50 MedGain PREAMP",
            "ShiftTwin_Clean2_PREAMP.json" to "ShiftTwin Clean2 PREAMP",
            "Sovtek50_MedGain_DIRECT.json" to "Sovtek50 MedGain DIRECT",
            "ShiftTwin_StampedeDT_PREAMP.json" to "ShiftTwin StampedeDT PREAMP",
            "Sovtek50_DodFX56B_DIRECT.json" to "Sovtek50 DodFX56B DIRECT",
            "ENGL_E645_Clean_EdoardoNapoli.json" to "ENGL E645 Clean EdoardoNapoli",
            "Filmosound_with_cab.json" to "Filmosound with cab",
            "ENGL_E430_Clean_EdoardoNapoli.json" to "ENGL E430 Clean EdoardoNapoli",
            "ElCoyote_Trainwreck_Crunch.json" to "ElCoyote Trainwreck Crunch",
            "Supro_Bold_DriveKnob.json" to "Supro Bold DriveKnob",
            "GoatPedal_HighGain.json" to "GoatPedal HighGain",
            "ProteinBlue_pedal_DriveKnob.json" to "ProteinBlue pedal DriveKnob",
            "LittleBigMuff_HighGainPedal.json" to "LittleBigMuff HighGainPedal",
            "BigMuff_V6_T3_S5.json" to "BigMuff V6 T3 S5",
        )
    }
}
