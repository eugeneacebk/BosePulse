package ru.bosepulse.app

import android.content.Context
import android.net.Uri
import java.io.File

data class BosePulseConfig(
    val activeSlot: Int = 0,
    val slotPaths: List<String> = listOf("", "", ""),
    val slotNames: List<String> = listOf("Слот 1: пусто", "Слот 2: пусто", "Слот 3: пусто"),
    val activeProfile: String = "Улица",
    val autoCallSync: Boolean = true,
    val silentVibrateSync: Boolean = true,
    val bose21Enabled: Boolean = true,
    val bassBoost: Int = 750,
    val fadeInEnabled: Boolean = true,
    val startOffsetSec: Int = 0,
    val strength: Float = 0.85f,
    val sensitivity: Float = 0.65f,
    val pulseMs: Int = 80,
    val waveformSubBass: Boolean = true,
    val bassOnly: Boolean = false,
    val flashEnabled: Boolean = true,
    val flashPattern: String = "Пульс",
    val smartPocketGuard: Boolean = true,
    val respectDndAndHeadset: Boolean = true,
    val nightScheduleEnabled: Boolean = false,
    val boostOnChargeOrCar: Boolean = true,
    val selectedPreset: String = "Bose 2.1 Signature",
    val eqBands: IntArray = intArrayOf(5, 2, 0, 2, 4)
) {
    val currentAudioPath: String
        get() = slotPaths.getOrElse(activeSlot) { "" }

    val currentTrackName: String
        get() = slotNames.getOrElse(activeSlot) { "Рингтон не выбран" }
}

object PulsePrefs {
    private const val PREFS_NAME = "bose_pulse_24_storage"

    fun load(context: Context): BosePulseConfig {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val paths = (0..2).map { idx ->
            val p = sp.getString("slot_path_$idx", "") ?: ""
            if (p.isNotEmpty() && File(p).exists()) p else ""
        }
        val names = (0..2).map { idx ->
            if (paths[idx].isNotEmpty()) {
                sp.getString("slot_name_$idx", "Трек ${idx + 1}") ?: "Трек ${idx + 1}"
            } else {
                "Слот ${idx + 1}: пусто"
            }
        }

        return BosePulseConfig(
            activeSlot = sp.getInt("active_slot", 0).coerceIn(0, 2),
            slotPaths = paths,
            slotNames = names,
            activeProfile = sp.getString("active_profile", "Улица") ?: "Улица",
            autoCallSync = sp.getBoolean("auto_call_sync", true),
            silentVibrateSync = sp.getBoolean("silent_vibrate_sync", true),
            bose21Enabled = sp.getBoolean("bose_21_enabled", true),
            bassBoost = sp.getInt("bass_boost", 750),
            fadeInEnabled = sp.getBoolean("fade_in_enabled", true),
            startOffsetSec = sp.getInt("start_offset_sec", 0),
            strength = sp.getFloat("strength", 0.85f),
            sensitivity = sp.getFloat("sensitivity", 0.65f),
            pulseMs = sp.getInt("pulse_ms", 80),
            waveformSubBass = sp.getBoolean("waveform_sub_bass", true),
            bassOnly = sp.getBoolean("bass_only", false),
            flashEnabled = sp.getBoolean("flash_enabled", true),
            flashPattern = sp.getString("flash_pattern", "Пульс") ?: "Пульс",
            smartPocketGuard = sp.getBoolean("smart_pocket_guard", true),
            respectDndAndHeadset = sp.getBoolean("respect_dnd_and_headset", true),
            nightScheduleEnabled = sp.getBoolean("night_schedule_enabled", false),
            boostOnChargeOrCar = sp.getBoolean("boost_on_charge_or_car", true),
            selectedPreset = sp.getString("selected_preset", "Bose 2.1 Signature") ?: "Bose 2.1 Signature",
            eqBands = intArrayOf(
                sp.getInt("eq_0", 5),
                sp.getInt("eq_1", 2),
                sp.getInt("eq_2", 0),
                sp.getInt("eq_3", 2),
                sp.getInt("eq_4", 4)
            )
        )
    }

    fun save(context: Context, cfg: BosePulseConfig) {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ed = sp.edit()
            .putInt("active_slot", cfg.activeSlot.coerceIn(0, 2))
            .putString("active_profile", cfg.activeProfile)
            .putBoolean("auto_call_sync", cfg.autoCallSync)
            .putBoolean("silent_vibrate_sync", cfg.silentVibrateSync)
            .putBoolean("bose_21_enabled", cfg.bose21Enabled)
            .putInt("bass_boost", cfg.bassBoost)
            .putBoolean("fade_in_enabled", cfg.fadeInEnabled)
            .putInt("start_offset_sec", cfg.startOffsetSec)
            .putFloat("strength", cfg.strength)
            .putFloat("sensitivity", cfg.sensitivity)
            .putInt("pulse_ms", cfg.pulseMs)
            .putBoolean("waveform_sub_bass", cfg.waveformSubBass)
            .putBoolean("bass_only", cfg.bassOnly)
            .putBoolean("flash_enabled", cfg.flashEnabled)
            .putString("flash_pattern", cfg.flashPattern)
            .putBoolean("smart_pocket_guard", cfg.smartPocketGuard)
            .putBoolean("respect_dnd_and_headset", cfg.respectDndAndHeadset)
            .putBoolean("night_schedule_enabled", cfg.nightScheduleEnabled)
            .putBoolean("boost_on_charge_or_car", cfg.boostOnChargeOrCar)
            .putString("selected_preset", cfg.selectedPreset)
            .putInt("eq_0", cfg.eqBands.getOrElse(0) { 0 })
            .putInt("eq_1", cfg.eqBands.getOrElse(1) { 0 })
            .putInt("eq_2", cfg.eqBands.getOrElse(2) { 0 })
            .putInt("eq_3", cfg.eqBands.getOrElse(3) { 0 })
            .putInt("eq_4", cfg.eqBands.getOrElse(4) { 0 })

        for (i in 0..2) {
            ed.putString("slot_path_$i", cfg.slotPaths.getOrElse(i) { "" })
            ed.putString("slot_name_$i", cfg.slotNames.getOrElse(i) { "Слот ${i + 1}: пусто" })
        }

        if (cfg.activeProfile == "Пользовательский") {
            ed.putFloat("custom_strength", cfg.strength)
                .putFloat("custom_sensitivity", cfg.sensitivity)
                .putInt("custom_pulse_ms", cfg.pulseMs)
                .putBoolean("custom_flash_enabled", cfg.flashEnabled)
                .putString("custom_flash_pattern", cfg.flashPattern)
                .putBoolean("custom_bass_only", cfg.bassOnly)
                .putInt("custom_bass_boost", cfg.bassBoost)
        }
        ed.commit()
    }

    fun applyProfileByName(context: Context, profileName: String): BosePulseConfig {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = load(context)
        val updated = when (profileName) {
            "Улица" -> current.copy(
                activeProfile = "Улица",
                strength = 0.96f,
                sensitivity = 0.72f,
                pulseMs = 95,
                flashEnabled = true,
                flashPattern = "Двойной строб",
                bassOnly = false,
                bassBoost = 850
            )
            "Дом" -> current.copy(
                activeProfile = "Дом",
                strength = 0.65f,
                sensitivity = 0.60f,
                pulseMs = 70,
                flashEnabled = false,
                bassOnly = false,
                bassBoost = 650
            )
            "Тихий офис" -> current.copy(
                activeProfile = "Тихий офис",
                strength = 0.40f,
                sensitivity = 0.50f,
                pulseMs = 45,
                flashEnabled = false,
                bassOnly = true,
                bassBoost = 400
            )
            else -> current.copy(
                activeProfile = "Пользовательский",
                strength = sp.getFloat("custom_strength", current.strength),
                sensitivity = sp.getFloat("custom_sensitivity", current.sensitivity),
                pulseMs = sp.getInt("custom_pulse_ms", current.pulseMs),
                flashEnabled = sp.getBoolean("custom_flash_enabled", current.flashEnabled),
                flashPattern = sp.getString("custom_flash_pattern", current.flashPattern) ?: "Пульс",
                bassOnly = sp.getBoolean("custom_bass_only", current.bassOnly),
                bassBoost = sp.getInt("custom_bass_boost", current.bassBoost)
            )
        }
        save(context, updated)
        return updated
    }

    fun importAudioToSlot(context: Context, sourceUri: Uri, slotIndex: Int): String? {
        return try {
            val safeSlot = slotIndex.coerceIn(0, 2)
            val destFile = File(context.filesDir, "bosepulse_slot_$safeSlot.mp3")
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (destFile.exists() && destFile.length() > 0) destFile.absolutePath else null
        } catch (_: Exception) {
            null
        }
    }
}
