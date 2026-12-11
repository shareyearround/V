package com.sa2010sl

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.sa2010sl.audio.VoiceProcessor
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sign
import kotlin.math.tanh

class NoteAudioService : Service() {

    private val sampleRate = 44100
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private var audioRecord: AudioRecord? = null
    private var mediaPlayer: MediaPlayer? = null

    @Volatile
    private var isRecording = false

    private var recordThread: Thread? = null
    private var currentPersona = "Neutral"

    companion object {
        // Disimpan antar-rekaman agar kalibrasi nada tidak mengulang dari nol
        private val voiceProcessor = VoiceProcessor()

        /** Dipanggil (di main thread) saat pemutaran selesai. */
        var onPlaybackFinished: (() -> Unit)? = null

        const val CHANNEL_ID = "NoteAudioServiceChannel"
        const val NOTIFICATION_ID = 2

        const val ACTION_START_RECORD = "com.sa2010sl.NOTE_START_RECORD"
        const val ACTION_STOP_RECORD = "com.sa2010sl.NOTE_STOP_RECORD"
        const val ACTION_PLAY_NOTE = "com.sa2010sl.NOTE_PLAY"
        const val ACTION_STOP_PLAY = "com.sa2010sl.NOTE_STOP_PLAY"
        const val ACTION_SET_PERSONA = "com.sa2010sl.NOTE_SET_PERSONA"

        const val EXTRA_PERSONA = "persona"
        const val NOTE_FILE_NAME = "voice_note_preview.wav"

        fun getLatestVoiceNoteFile(context: Context): File {
            return File(context.cacheDir, NOTE_FILE_NAME)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_RECORD -> {
                currentPersona = intent.getStringExtra(EXTRA_PERSONA) ?: currentPersona
                startRecordingNote()
            }
            ACTION_STOP_RECORD -> {
                stopRecordingNote()
            }
            ACTION_PLAY_NOTE -> {
                playLatestNote()
            }
            ACTION_STOP_PLAY -> {
                stopPlayback()
                if (!isRecording) stopSelf()
            }
            ACTION_SET_PERSONA -> {
                currentPersona = intent.getStringExtra(EXTRA_PERSONA) ?: "Neutral"
                voiceProcessor.setPersona(currentPersona)
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startRecordingNote() {
        if (isRecording) return
        stopPlayback()

        if (!startForegroundCompat()) return

        try {
            voiceProcessor.setPersona(currentPersona)
            voiceProcessor.reset()

            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufferSize = max(minBuf * 2, 8192) // cadangan agar sampel tidak hilang

            val record = createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufferSize)
                ?: createAudioRecord(MediaRecorder.AudioSource.MIC, bufferSize)

            if (record == null) {
                Log.e("NoteAudioService", "AudioRecord init failed")
                stopRecordingNote()
                return
            }
            audioRecord = record

            val outputFile = getLatestVoiceNoteFile(this)
            if (outputFile.exists()) outputFile.delete()

            record.startRecording()
            isRecording = true
            recordThread = Thread({ recordAndProcessToWav(record, outputFile) }, "VoiceNote")
                .also { it.start() }

            Log.d("NoteAudioService", "Recording voice note with persona: $currentPersona")
        } catch (e: Exception) {
            Log.e("NoteAudioService", "Error starting note recording: ${e.message}")
            stopRecordingNote()
        }
    }

    private fun stopRecordingNote() {
        finishRecording()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.d("NoteAudioService", "Voice note recording stopped")
    }

    /** Menunggu file WAV selesai ditulis, baru melepas mikrofon. */
    private fun finishRecording() {
        isRecording = false
        val thread = recordThread
        recordThread = null
        runCatching { thread?.join(1000) }
        // Jika read() masih tertahan, hentikan mikrofon lalu tunggu lagi
        runCatching { audioRecord?.stop() }
        if (thread?.isAlive == true) runCatching { thread.join(500) }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    private fun recordAndProcessToWav(record: AudioRecord, outputFile: File) {
        val chunkSize = 1024
        val readBuffer = ShortArray(chunkSize)
        var totalPcmBytes = 0L

        try {
            RandomAccessFile(outputFile, "rw").use { raf ->
                // Reserve 44 bytes for the WAV header
                raf.write(ByteArray(44))
                try {
                    while (isRecording) {
                        val read = record.read(readBuffer, 0, chunkSize)
                        if (read < 0) break
                        if (read == 0) continue
                        val input = if (read == chunkSize) readBuffer else readBuffer.copyOf(read)
                        totalPcmBytes += writePcm(raf, voiceProcessor.processAudio(input))
                    }
                    // Sisa ~50 ms yang masih tertahan di prosesor: ujung kata terakhir
                    totalPcmBytes += writePcm(raf, voiceProcessor.flush())
                } finally {
                    writeWavHeader(raf, totalPcmBytes)
                }
            }
        } catch (e: Exception) {
            Log.e("NoteAudioService", "Error writing WAV: ${e.message}")
        }
    }

    /** Penguatan 1.45x dengan soft limiter, supaya bagian keras tidak pecah. */
    private fun writePcm(raf: RandomAccessFile, samples: ShortArray): Int {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            var y = samples[i] / 32768f * 1.45f
            val a = abs(y)
            if (a > 0.8f) y = sign(y) * (0.8f + 0.19f * tanh((a - 0.8f) / 0.19f))
            val value = (y * 32767f).toInt()
            bytes[i * 2] = (value and 0xFF).toByte()
            bytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        raf.write(bytes)
        return bytes.size
    }

    private fun writeWavHeader(raf: RandomAccessFile, totalAudioLen: Long) {
        val totalDataLen = totalAudioLen + 36
        val byteRate = sampleRate * 1 * 16 / 8
        val header = ByteArray(44)

        // RIFF/WAVE header
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        header[16] = 16 // Subchunk1Size (16 for PCM)
        header[17] = 0
        header[18] = 0
        header[19] = 0
        header[20] = 1 // AudioFormat (1 = PCM)
        header[21] = 0
        header[22] = 1 // NumChannels (1 = Mono)
        header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = 2 // BlockAlign (Mono 16-bit = 2 bytes)
        header[33] = 0
        header[34] = 16 // BitsPerSample
        header[35] = 0
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte()
        header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
        header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
        header[43] = ((totalAudioLen shr 24) and 0xff).toByte()

        raf.seek(0)
        raf.write(header, 0, 44)
    }

    private fun playLatestNote() {
        stopPlayback()
        val file = getLatestVoiceNoteFile(this)
        if (!file.exists() || file.length() <= 44L) {
            Log.w("NoteAudioService", "No voice note file available to play")
            stopSelf()
            return
        }

        try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    stopPlayback()
                    onPlaybackFinished?.invoke()
                    stopSelf()
                }
                prepare()
                start()
            }
            Log.d("NoteAudioService", "Playing voice note preview")
        } catch (e: Exception) {
            Log.e("NoteAudioService", "Playback error: ${e.message}")
            stopPlayback()
            stopSelf()
        }
    }

    private fun stopPlayback() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int, bufferSize: Int): AudioRecord? {
        return try {
            val record = AudioRecord(source, sampleRate, channelConfig, audioFormat, bufferSize)
            if (record.state == AudioRecord.STATE_INITIALIZED) record else {
                record.release()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            val notification = createNotification()
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        } catch (e: Exception) {
            Log.e("NoteAudioService", "Failed to start foreground: ${e.message}")
            stopSelf()
            false
        }
    }

    private fun createNotification(): Notification {
        val stopIntent = Intent(this, NoteAudioService::class.java).apply {
            action = ACTION_STOP_RECORD
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recording Voice Note")
            .setContentText("Profile: $currentPersona (Tap Stop when done)")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Voice Note Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Records and previews processed voice notes"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        finishRecording()
        stopPlayback()
        super.onDestroy()
    }
}
