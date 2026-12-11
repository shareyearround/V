package com.sa2010sl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.sa2010sl.audio.AudioRouter

class CallAudioService : Service() {

    private lateinit var audioRouter: AudioRouter
    private var currentPersona = "Neutral"
    private var isTestMode = false

    @Volatile
    private var isActive = false

    companion object {
        const val CHANNEL_ID = "CallAudioServiceChannel"
        const val NOTIFICATION_ID = 1

        const val ACTION_START = "com.sa2010sl.START"
        const val ACTION_STOP = "com.sa2010sl.STOP"
        const val ACTION_SET_PERSONA = "com.sa2010sl.SET_PERSONA"
        const val ACTION_SET_TEST_MODE = "com.sa2010sl.SET_TEST_MODE"

        const val EXTRA_PERSONA = "persona"
        const val EXTRA_TEST_MODE = "test_mode"
    }

    override fun onCreate() {
        super.onCreate()
        try {
            createNotificationChannel()
            audioRouter = AudioRouter(this)
            audioRouter.onOutputChanged = { updateNotification() }
            Log.d("CallAudioService", "Service created")
        } catch (e: Exception) {
            Log.e("CallAudioService", "Error in onCreate: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_START -> handleStart(intent)
                ACTION_STOP -> stopForegroundService()
                ACTION_SET_PERSONA -> {
                    currentPersona = intent.getStringExtra(EXTRA_PERSONA) ?: "Neutral"
                    if (isActive) {
                        audioRouter.setPersona(currentPersona)
                        updateNotification()
                    } else {
                        stopSelf()
                    }
                }
                ACTION_SET_TEST_MODE -> {
                    if (isActive) {
                        isTestMode = intent.getBooleanExtra(EXTRA_TEST_MODE, false)
                        audioRouter.setTestMode(isTestMode)
                        updateNotification()
                    } else {
                        stopSelf()
                    }
                }
                else -> stopSelf()
            }
        } catch (e: Exception) {
            Log.e("CallAudioService", "Error in onStartCommand: ${e.message}", e)
        }

        // Jangan dihidupkan ulang otomatis tanpa perintah pengguna
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        currentPersona = intent.getStringExtra(EXTRA_PERSONA) ?: "Neutral"
        isTestMode = false
        if (!startForegroundCompat()) return

        if (!::audioRouter.isInitialized || !audioRouter.start(currentPersona)) {
            Toast.makeText(this, "Mikrofon tidak bisa dibuka", Toast.LENGTH_LONG).show()
            stopForegroundService()
            return
        }
        audioRouter.setTestMode(false)
        isActive = true
        updateNotification()
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            val notification = createNotification()
            val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType)
            Log.d("CallAudioService", "Foreground service started")
            true
        } catch (e: SecurityException) {
            Log.e("CallAudioService", "Missing microphone permission for foreground service: ${e.message}")
            stopSelf()
            false
        } catch (e: Exception) {
            Log.e("CallAudioService", "Failed to start foreground service: ${e.message}")
            stopSelf()
            false
        }
    }

    private fun stopForegroundService() {
        isActive = false
        isTestMode = false
        if (::audioRouter.isInitialized) {
            audioRouter.stop()
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.d("CallAudioService", "Foreground service stopped")
    }

    private fun updateNotification() {
        if (!isActive) return
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, createNotification())
        } catch (e: Exception) {
            Log.w("CallAudioService", "Failed to update notification: ${e.message}")
        }
    }

    private fun createNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, CallAudioService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val outputLabel = when {
            isTestMode -> "Test Output Mode"
            ::audioRouter.isInitialized && audioRouter.isHeadsetConnected() -> "Headset Mode"
            else -> "Speaker Mode"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice Changer Active")
            .setContentText("Voice: $currentPersona ($outputLabel)")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openAppPendingIntent)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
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
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isActive = false
        isTestMode = false
        if (::audioRouter.isInitialized) {
            audioRouter.onOutputChanged = null
            audioRouter.stop()
        }
        super.onDestroy()
        Log.d("CallAudioService", "Service destroyed")
    }
}
