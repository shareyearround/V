package com.sa2010sl

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.sa2010sl.audio.AudioRouter

class CallAudioService : Service() {
    
    private lateinit var audioRouter: AudioRouter
    private var currentPersona = "neutral"
    
    companion object {
        const val CHANNEL_ID = "CallAudioServiceChannel"
        const val ACTION_START = "com.sa2010sl.START"
        const val ACTION_STOP = "com.sa2010sl.STOP"
        const val ACTION_SET_PERSONA = "com.sa2010sl.SET_PERSONA"
        const val EXTRA_PERSONA = "persona"
    }
    
    override fun onCreate() {
        super.onCreate()
        try {
            audioRouter = AudioRouter(this)
            createNotificationChannel()
            Log.d("CallAudioService", "Service created")
        } catch (e: Exception) {
            Log.e("CallAudioService", "Error in onCreate: ${e.message}")
        }
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_START -> {
                    currentPersona = intent.getStringExtra(EXTRA_PERSONA) ?: "neutral"
                    startForegroundService()
                    if (::audioRouter.isInitialized) {
                        audioRouter.start(currentPersona)
                    }
                }
                ACTION_STOP -> {
                    stopForegroundService()
                }
                ACTION_SET_PERSONA -> {
                    currentPersona = intent.getStringExtra(EXTRA_PERSONA) ?: "neutral"
                    if (::audioRouter.isInitialized) {
                        audioRouter.setPersona(currentPersona)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("CallAudioService", "Error in onStartCommand: ${e.message}")
        }
        
        return START_STICKY
    }
    
    private fun startForegroundService() {
        val notification = createNotification()
        startForeground(1, notification)
        Log.d("CallAudioService", "Foreground service started")
    }
    
    private fun stopForegroundService() {
        if (::audioRouter.isInitialized) {
            audioRouter.stop()
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.d("CallAudioService", "Foreground service stopped")
    }
    
    private fun createNotification(): Notification {
        val stopIntent = Intent(this, CallAudioService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )
        
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice Changer Active")
            .setContentText("Voice: $currentPersona (Speaker Mode)")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            
        return builder.build()
    }
    
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Call Audio Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Runs voice changer during calls"
            }
            
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }
    
    override fun onBind(intent: Intent?): IBinder? = null
    
    override fun onDestroy() {
        if (::audioRouter.isInitialized) {
            audioRouter.stop()
        }
        super.onDestroy()
        Log.d("CallAudioService", "Service destroyed")
    }
}
