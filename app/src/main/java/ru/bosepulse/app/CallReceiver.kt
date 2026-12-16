package ru.bosepulse.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

class CallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val cfg = PulsePrefs.load(context)

        if (action == Intent.ACTION_BOOT_COMPLETED) {
            if (cfg.autoCallSync && cfg.currentAudioPath.isNotEmpty()) {
                try {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, PulseService::class.java).apply { this.action = PulseService.ACTION_STANDBY }
                    )
                } catch (_: Exception) {
                }
            }
            return
        }

        if (action == TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
            val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            when (state) {
                TelephonyManager.EXTRA_STATE_RINGING -> {
                    if (cfg.autoCallSync && cfg.currentAudioPath.isNotEmpty()) {
                        try {
                            ContextCompat.startForegroundService(
                                context,
                                Intent(context, PulseService::class.java).apply { this.action = PulseService.ACTION_INCOMING_CALL }
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
                TelephonyManager.EXTRA_STATE_OFFHOOK,
                TelephonyManager.EXTRA_STATE_IDLE -> {
                    try {
                        context.startService(
                            Intent(context, PulseService::class.java).apply { this.action = PulseService.ACTION_STOP_PLAYBACK }
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
