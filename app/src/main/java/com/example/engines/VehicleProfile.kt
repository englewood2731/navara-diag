package com.example.engines

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CanHeaderPair(
    val tx: String,
    val rx: String
)

@Serializable
data class ProfileModuleSpec(
    val addressHex: String,
    val code: String,
    val name: String,
    val txHeader: String,
    val rxFilter: String,
    val ecuFamily: String,
    val dtcReadCmd: String = "1902FF",
    val dtcReadFallbacks: List<String> = emptyList(),
    val fittedOnTargetTrim: Boolean = true,
    val verifiedForLive: Boolean = false
) {
    fun toVehicleModuleSpec(): VehicleModuleSpec = VehicleModuleSpec(
        addressHex = addressHex,
        code = code,
        name = name,
        txHeader = txHeader,
        rxFilter = rxFilter,
        ecuFamily = ecuFamily,
        dtcReadCmd = dtcReadCmd,
        dtcReadFallbacks = dtcReadFallbacks,
        fittedOnTargetTrim = fittedOnTargetTrim,
        verifiedForLive = verifiedForLive
    )
}

@Serializable
data class Sid309TelemetryProfile(
    val confirmedActiveDpDid: String = "222542",
    val dpProbeOrder: List<String> = listOf("222542", "222443", "222541"),
    val unsupportedDidsObservedLive: List<String> = listOf("223439"),
    val regenCompleteBurnThresholdPct: Double = 75.0,
    val regenStartReasons: Map<String, String> = emptyMap(),
    val regenStopReasons: Map<String, String> = emptyMap()
)

@Serializable
data class InjectorCylinderSpec(
    val cylinder: Int,
    val clipIdent: String,
    val cksDid: String,
    val i2cDid: String,
    val icvaDid: String
)

@Serializable
data class Sid309InjectorBackupProfile(
    val clipFormulaSource: String = "",
    val cylinders: List<InjectorCylinderSpec> = emptyList()
)

@Serializable
data class VehicleProfileBundle(
    val schemaVersion: Int = 2,
    val generatedAtUtc: String = "",
    val verifiedCanHeaders: Map<String, CanHeaderPair> = emptyMap(),
    val modules: List<ProfileModuleSpec> = emptyList(),
    val sid309Telemetry: Sid309TelemetryProfile = Sid309TelemetryProfile(),
    val sid309InjectorBackup: Sid309InjectorBackupProfile = Sid309InjectorBackupProfile(),
    val dtcDescriptions: Map<String, String> = emptyMap()
)

/**
 * Loads the generated single-source-of-truth vehicle profile (`assets/profiles/navara_d23_sid309.json`)
 * compiled by `tools/build_profile.py` from V5ecu.zip + addressing.xml + pyrendata_247 (CLIP v247).
 */
object VehicleProfileLoader {
    const val DEFAULT_ASSET_PATH = "profiles/navara_d23_sid309.json"

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cached: VehicleProfileBundle? = null

    fun parseJson(rawJson: String): VehicleProfileBundle {
        val parsed = json.decodeFromString<VehicleProfileBundle>(rawJson)
        cached = parsed
        return parsed
    }

    fun loadFromAssets(context: Context, assetPath: String = DEFAULT_ASSET_PATH): VehicleProfileBundle? {
        return runCatching {
            val raw = context.assets.open(assetPath).bufferedReader().use { it.readText() }
            parseJson(raw)
        }.getOrNull()
    }

    fun current(): VehicleProfileBundle? = cached
}
