package com.longmaotrans.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.longmaotrans.app.core.AppLog

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.installCrashHandler(this)
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_FLOATING,
            getString(R.string.floating_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.floating_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_FLOATING = "longmao_floating"
    }
}
