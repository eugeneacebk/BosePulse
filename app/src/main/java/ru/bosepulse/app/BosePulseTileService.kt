package ru.bosepulse.app

import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

class BosePulseTileService : TileService() {

    private val profilesOrder = listOf("Улица", "Дом", "Тихий офис", "Пользовательский")

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val cfg = PulsePrefs.load(this)
        val currentIdx = profilesOrder.indexOf(cfg.activeProfile)
        val nextProfile = profilesOrder[(currentIdx + 1) % profilesOrder.size]

        val updated = PulsePrefs.applyProfileByName(this, nextProfile).copy(autoCallSync = true)
        PulsePrefs.save(this, updated)

        if (updated.currentAudioPath.isNotEmpty()) {
            try {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, PulseService::class.java).apply { action = PulseService.ACTION_STANDBY }
                )
            } catch (_: Exception) {
            }
        }
        updateTileState()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val cfg = PulsePrefs.load(this)
        tile.state = if (cfg.autoCallSync) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "BosePulse 2.1"
        tile.subtitle = cfg.activeProfile
        tile.updateTile()
    }
}
