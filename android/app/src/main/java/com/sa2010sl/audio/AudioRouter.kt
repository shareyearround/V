package com.sa2010sl.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Log
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Mikrofon -> VoiceProcessor -> headset/speaker (monitor lokal).
 * Output TIDAK dikirim sebagai mikrofon ke aplikasi panggilan lain.
 */
class AudioRouter(private val context: Context) {

    private val sampleRate = 44100
    private val chunkSize = 512
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null
    private var worker: Thread? = null
    private val voiceProcessor = VoiceProcessor(sampleRate)
    private val howlGuard = HowlGuard()

    @Volatile
    private var isRunning = false

    private var previousMusicVolume = -1

    /** Dipanggil saat headset dicolok atau dicabut (dari thread audio). */
    @Volatile
    var onOutputChanged: (() -> Unit)? = null

    /** Mengembalikan false jika mikrofon atau output gagal dibuka. */
    @Synchronized
    fun start(persona: String = "neutral"): Boolean {
        voiceProcessor.setPersona(persona)
        if (isRunning) return true
        if (audioRecord != null) stop() // bersihkan sisa sesi yang gagal

        return try {
            // VOICE_RECOGNITION: pemrosesan bawaan HP paling sedikit
            val record = createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                ?: createAudioRecord(MediaRecorder.AudioSource.MIC)
                ?: error("AudioRecord gagal dibuat")
            audioRecord = record
            disableDeviceEffects(record.audioSessionId)

            val track = createAudioTrack()
            audioTrack = track

            voiceProcessor.reset()
            howlGuard.reset()
            applySafeOutputVolume(isHeadsetConnected())

            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Mikrofon sedang dipakai aplikasi lain"
            }
            track.play()

            isRunning = true
            worker = Thread({ processAudioLoop(record, track) }, "VoiceRouter").also { it.start() }
            Log.d(TAG, "Started: persona=$persona")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Gagal memulai: ${e.message}", e)
            stop()
            false
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false

        // Urutan penting: hentikan I/O, tunggu thread selesai, baru release
        runCatching { audioRecord?.stop() }
        runCatching { audioTrack?.pause(); audioTrack?.flush() }
        runCatching { worker?.join(500) }
        worker = null

        runCatching { noiseSuppressor?.release() }
        runCatching { gainControl?.release() }
        noiseSuppressor = null
        gainControl = null

        runCatching { audioRecord?.release() }
        runCatching { audioTrack?.release() }
        audioRecord = null
        audioTrack = null

        restoreOutputVolume()
    }

    fun setPersona(persona: String) {
        voiceProcessor.setPersona(persona)
    }

    /** Dipertahankan untuk service. Audio monitor sudah selalu tanpa efek tambahan. */
    fun setTestMode(enabled: Boolean) {
        Log.d(TAG, "Test mode: $enabled")
    }

    fun isHeadsetConnected(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        }
        @Suppress("DEPRECATION")
        return audioManager.isWiredHeadsetOn || audioManager.isBluetoothA2dpOn
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int): AudioRecord? = try {
        val minSize = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, audioFormat
        )
        // Buffer rekam besar tidak menambah jeda, hanya mencegah sampel hilang
        val record = AudioRecord(
            source, sampleRate, AudioFormat.CHANNEL_IN_MONO, audioFormat,
            max(minSize * 2, 8192)
        )
        if (record.state == AudioRecord.STATE_INITIALIZED) {
            record
        } else {
            record.release()
            null
        }
    } catch (e: Exception) {
        Log.w(TAG, "Sumber mic $source gagal: ${e.message}")
        null
    }

    /** Peredam noise dan AGC bawaan bisa memakan suku kata pelan, jadi dimatikan. */
    private fun disableDeviceEffects(sessionId: Int) {
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.also { it.enabled = false }
            }
        }
        runCatching {
            if (AutomaticGainControl.isAvailable()) {
                gainControl = AutomaticGainControl.create(sessionId)?.also { it.enabled = false }
            }
        }
    }

    private fun createAudioTrack(): AudioTrack {
        val minSize = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, audioFormat
        )
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(audioFormat)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack(
            attributes, format, max(minSize, 4096),
            AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            error("AudioTrack gagal dibuat")
        }
        return track
    }

    private fun processAudioLoop(record: AudioRecord, track: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buffer = ShortArray(chunkSize)
        var headset = isHeadsetConnected()
        var chunks = 0

        while (isRunning) {
            try {
                val read = record.read(buffer, 0, chunkSize)
                if (read < 0) {
                    Log.e(TAG, "Mikrofon error: $read")
                    break
                }
                if (read == 0) continue

                val input = if (read == chunkSize) buffer else buffer.copyOf(read)
                val processed = voiceProcessor.processAudio(input)

                // Cek headset sekitar 2x per detik, bukan setiap potongan
                if (++chunks >= 40) {
                    chunks = 0
                    val now = isHeadsetConnected()
                    if (now != headset) {
                        headset = now
                        howlGuard.reset()
                        applySafeOutputVolume(now)
                        onOutputChanged?.invoke()
                    }
                }

                // Pengaman dengung hanya untuk speaker
                if (!headset) howlGuard.apply(processed)

                if (isRunning) track.write(processed, 0, processed.size)
            } catch (e: Exception) {
                Log.e(TAG, "Loop error: ${e.message}")
                break
            }
        }
        isRunning = false
    }

    private fun applySafeOutputVolume(headset: Boolean) {
        try {
            if (previousMusicVolume < 0) {
                previousMusicVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val ratio = if (headset) 0.65f else 0.50f
            audioManager.setStreamVolume(
                AudioManager.STREAM_MUSIC, max(1, (maxVolume * ratio).toInt()), 0
            )
        } catch (e: Exception) {
            Log.w(TAG, "Volume tidak bisa diatur: ${e.message}")
        }
    }

    private fun restoreOutputVolume() {
        if (previousMusicVolume < 0) return
        runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previousMusicVolume, 0)
        }
        previousMusicVolume = -1
    }

    private companion object {
        const val TAG = "AudioRouter"
    }
}

/**
 * Dengung (feedback) ditandai volume keras yang RATA terus-menerus, sedangkan
 * bicara naik-turun. Jika keras dan rata sekitar 0,8 detik, output dikecilkan.
 */
internal class HowlGuard {
    private var anchor = 0f
    private var steadySamples = 0
    private var gain = 1f

    fun reset() {
        anchor = 0f
        steadySamples = 0
        gain = 1f
    }

    fun apply(samples: ShortArray) {
        if (samples.isEmpty()) return
        var sum = 0f
        for (s in samples) {
            val v = s / 32768f
            sum += v * v
        }
        val rms = sqrt(sum / samples.size)

        if (rms > 0.12f && rms > anchor * 0.7f && rms < anchor * 1.4f) {
            steadySamples += samples.size
        } else {
            steadySamples = 0
            anchor = rms
        }

        val target = if (steadySamples > 35000) 0.3f else min(1f, gain + samples.size / 44100f)
        val step = (target - gain) / samples.size
        for (i in samples.indices) {
            gain += step
            samples[i] = (samples[i] * gain).toInt().toShort()
        }
        gain = target
    }
}
