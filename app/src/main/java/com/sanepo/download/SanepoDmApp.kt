package com.sanepo.download

import android.app.Application
import android.content.Context
import android.webkit.CookieManager
import androidx.appcompat.app.AppCompatDelegate
import com.sanepo.download.engine.HttpConnectionHelper
import com.sanepo.download.engine.YtDlpEngine

class SanepoDmApp : Application() {

    companion object {
        private const val PREFS_THEME = "sanepo_dm_theme"
        private const val KEY_DARK_MODE = "dark_mode_enabled"

        fun isDarkModePreferred(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_THEME, Context.MODE_PRIVATE)
                .getBoolean(KEY_DARK_MODE, false)
        }

        fun setDarkModePreferred(context: Context, dark: Boolean) {
            context.getSharedPreferences(PREFS_THEME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DARK_MODE, dark)
                .apply()
            AppCompatDelegate.setDefaultNightMode(
                if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        HttpConnectionHelper.cookieLookup = { url ->
            runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        }
        HttpConnectionHelper.ytDlpProbeHook = { url, ref, ck, ua ->
            YtDlpEngine.probeUrlWithYtDlp(applicationContext, url, ref, ck, ua)
        }
        AppCompatDelegate.setDefaultNightMode(
            if (isDarkModePreferred(this)) AppCompatDelegate.MODE_NIGHT_YES
            else AppCompatDelegate.MODE_NIGHT_NO
        )
    }
}
