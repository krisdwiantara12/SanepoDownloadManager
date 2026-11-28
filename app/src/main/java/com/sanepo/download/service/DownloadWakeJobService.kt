package com.sanepo.download.service

import android.app.job.JobParameters
import android.app.job.JobService

/** Zero-battery OS JobScheduler trigger that wakes DownloadService when Wi-Fi, Internet, or Charger connects. */
class DownloadWakeJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        DownloadService.wakeup(applicationContext, DownloadService.ACTION_CONDITION_MET)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
