package com.sanepo.download.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import com.sanepo.download.model.GlobalDmSettings

object NetworkPowerHelper {

    @Suppress("DEPRECATION")
    fun hasActiveInternet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    @Suppress("DEPRECATION")
    fun isWifiOrEthernetConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } else {
            val info = cm.activeNetworkInfo
            info?.isConnected == true &&
                (info.type == ConnectivityManager.TYPE_WIFI || info.type == ConnectivityManager.TYPE_ETHERNET)
        }
    }

    /** Reads sticky OS battery state with zero polling overhead. Returns (percent, isCharging). */
    fun getBatterySnapshot(context: Context): Pair<Int, Boolean> {
        return try {
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return 100 to false
            val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val pct = if (level >= 0 && scale > 0) ((level * 100) / scale) else 100
            val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                plugged != 0
            pct to charging
        } catch (_: Throwable) {
            100 to false
        }
    }

    fun checkPowerRestriction(context: Context, settings: GlobalDmSettings): Pair<Boolean, String?> {
        val (pct, charging) = getBatterySnapshot(context)
        if (settings.chargingOnly && !charging) {
            return true to "Menunggu pengisi daya dicolok (Mode Hanya Saat Dicas)"
        }
        if (settings.batteryGuardEnabled && !charging && pct in 1..14) {
            return true to "Dijeda otomatis karena baterai $pct% (lanjut saat dicas atau >= 15%)"
        }
        return false to null
    }
}
