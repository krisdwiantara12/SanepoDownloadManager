package com.sanepo.download.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Wakes DownloadService strictly at scheduled start or daily stop window with zero background polling. */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: DownloadService.ACTION_START
        DownloadService.wakeup(context, action)
    }
}
