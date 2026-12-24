package com.memoriaos.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.io.File

enum class DeviceTier { LOW, MID, HIGH }

/**
 * Degradación automática por hardware. Umbrales sobre MemoryInfo.totalMem (lo que reporta el kernel):
 * un teléfono "6 GB" reporta ~5.5 GB y uno "8 GB" ~7.3 GB.
 *  - LOW  (< 3.5 GB o sin arm64): Whisper tiny sólo cargando o SpeechRecognizer del sistema; reglas; sin YAMNet.
 *  - MID  (3.5–7 GB, incluye "6 GB"): Whisper base q5_1, YAMNet, extracción por REGLAS. LLM apagado.
 *  - HIGH (≥ 7 GB): todo lo anterior + LLM local (Gemma 1B int4) si hay RAM libre en ese momento.
 */
data class DeviceProfile(
    val tier: DeviceTier,
    val totalRamBytes: Long,
    val cpuCores: Int,
    val arm64: Boolean,
    val sttThreads: Int,
    val preferWhisperBase: Boolean,
    val useYamnet: Boolean,
    val llmAllowedByHardware: Boolean,
) {
    fun whisperModel(models: ModelStore): File? = when {
        !arm64 -> null
        preferWhisperBase && models.whisperBase.exists() -> models.whisperBase
        models.whisperTiny.exists() -> models.whisperTiny
        models.whisperBase.exists() -> models.whisperBase
        else -> null
    }

    /** Chequeo en el momento de usar el LLM, no sólo por gama: RAM libre real y estado térmico. */
    fun llmUsableNow(ctx: Context, settings: AppSettings, models: ModelStore): Boolean {
        if (!models.llm.exists()) return false
        val hwOk = llmAllowedByHardware || (settings.llmExperimentalOverride && totalRamBytes >= 5_000_000_000L)
        if (!hwOk) return false
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val pm = ctx.getSystemService(PowerManager::class.java)
        return !mi.lowMemory && mi.availMem >= 1_800_000_000L &&
            pm.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE
    }

    companion object {
        fun detect(ctx: Context): DeviceProfile {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val total = mi.totalMem
            val cores = Runtime.getRuntime().availableProcessors()
            val arm64 = Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")
            val tier = when {
                total < 3_500_000_000L || !arm64 -> DeviceTier.LOW
                total < 7_000_000_000L -> DeviceTier.MID
                else -> DeviceTier.HIGH
            }
            return DeviceProfile(
                tier = tier,
                totalRamBytes = total,
                cpuCores = cores,
                arm64 = arm64,
                sttThreads = if (tier == DeviceTier.LOW) 2 else minOf(4, cores),
                preferWhisperBase = tier != DeviceTier.LOW,
                useYamnet = tier != DeviceTier.LOW,
                llmAllowedByHardware = tier == DeviceTier.HIGH,
            )
        }
    }
}
