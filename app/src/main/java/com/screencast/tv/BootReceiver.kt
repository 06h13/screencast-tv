package com.screencast.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Lance le récepteur au démarrage de la TV : « TV » est visible depuis l'iPhone
 * ou les applis DLNA sans avoir à ouvrir ScreenCast.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, "android.intent.action.QUICKBOOT_POWERON" -> {
                val service = Intent(context, ScreenCastReceiverService::class.java)
                    .putExtra(ScreenCastReceiverService.EXTRA_FROM_BOOT, true)
                runCatching { ContextCompat.startForegroundService(context, service) }
                    .onFailure { Diag.w("ScreenCastBoot", "Unable to start receiver at boot", it) }
            }
        }
    }
}
