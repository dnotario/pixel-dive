package com.pixeldive.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.pixeldive.app.agent.AgentStateRepository

class PixelDiveApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AgentStateRepository.init(this)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val agentChannel = NotificationChannel(
            CHANNEL_AGENT,
            "PixelDive On-Device Agent",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the local Gemma 4 model warm while PixelDive controls your Pixel."
            setShowBadge(false)
        }
        manager.createNotificationChannel(agentChannel)
    }

    companion object {
        const val CHANNEL_AGENT = "pixeldive_agent_channel"
    }
}
