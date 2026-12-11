package com.sa2010sl.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import kotlinx.coroutines.*
import kotlin.math.*

/**
 * Routes audio from microphone, processes it through VoiceProcessor,
 * and outputs to headset or speaker with low latency and clean dry vocal focus.
 */
class AudioRouter(private val context: Context) {

    private val sampleRate = 44100
    private val channelConfigIn = AudioFormat.CHANNEL_IN_MONO
    private val channelConfigOut = AudioFormat.CHANNEL_OUT_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGainControl: AutomaticGainControl? = null
    private val voiceProcessor = VoiceProcessor(sampleRate)

    @Volatile
    private var isRunning = false

    @Volatile
    private var isTestMode = false

    private var routerScope: CoroutineScope? = null
    private var previousMusicVolume: Int = -1

    private val minRecordBufferSize =
        AudioRecord.getMinBufferSize(sampleRate, channelConfigIn, audioFormat)
    private val minTrackBufferSize =
        AudioTrack.getMinBufferSize(sampleRate, channelConfigOut, audioFormat)
    private val recordBufferSize = max(minRecordBufferSize, 2048)
    private val trackBufferSize = max(minTrackBufferSize, 2048)

    @SuppressLint("MissingPermission")
    fun start(persona: String = "neutral") {
        if (isRunning) {
            setPersona(persona)
            return
        }

        try {
            voiceProcessor.setPersona(persona)

            // Prefer VOICE_RECOGNITION so OS Echo Canceler doesn't eat speaker output,
            // while still attaching NoiseSuppressor for background noise.
            audioRecord = createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                ?: createAudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                ?: createAudioRecord(MediaRecorder.AudioSource.MIC)

            if (audioRecord == null || audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e("AudioRouter", "AudioRecord initialization failed")
                stop()
                return
            }

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            val audioFormatObj = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(audioFormat)
                .setChannelMask(channelConfigOut)
                .build()

            audioTrack = AudioTrack(
                audioAttributes,
                audioFormatObj,
                trackBufferSize,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )

            if (audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
                Log.e("AudioRouter", "AudioTrack initialization failed")
                stop()
                return
            }

            applySafeOutputVolume()

            audioRecord?.startRecording()
            audioTrack?.play()

            isRunning = true

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            routerScope = scope
            scope.launch {
                processAudioLoop()
            }

            Log.d("AudioRouter", "Started with persona: $persona (headset=${isHeadsetConnected()})")

        } catch (e: Exception) {
            Log.e("AudioRouter", "Error starting AudioRouter: ${e.message}")
            e.printStackTrace()
            stop()
        }
    }

    fun stop() {
        isRunning = false
        isTestMode = false

        routerScope?.cancel()
        routerScope = null

        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }
        noiseSuppressor = null

        try {
            automaticGainControl?.release()
        } catch (_: Exception) {
        }
        automaticGainControl = null

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null

        restoreOutputVolume()
        Log.d("AudioRouter", "Stopped")
    }

    fun setPersona(persona: String) {
        voiceProcessor.setPersona(persona)
    }

    fun setTestMode(enabled: Boolean) {
        isTestMode = enabled
        if (isRunning) {
            applySafeOutputVolume()
        }
    }

    fun isHeadsetConnected(): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            for (device in devices) {
                when (device.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> return true
                }
            }
            return false
        } else {
            @Suppress("DEPRECATION")
            return audioManager.isWiredHeadsetOn || audioManager.isBluetoothA2dpOn
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int): AudioRecord? {
        return try {
            val record = AudioRecord(
                source,
                sampleRate,
                channelConfigIn,
                audioFormat,
                recordBufferSize
            )
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.apply {
                        enabled = true
                    }
                }
                if (AutomaticGainControl.isAvailable()) {
                    automaticGainControl = AutomaticGainControl.create(record.audioSessionId)?.apply {
                        enabled = false
                    }
                }
                record
            } else {
                record.release()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun applySafeOutputVolume() {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (previousMusicVolume < 0) {
                previousMusicVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetRatio = if (isHeadsetConnected() || isTestMode) 0.65f else 0.78f
            val targetVol = max(1, (maxVol * targetRatio).toInt())
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
        } catch (e: Exception) {
            Log.w("AudioRouter", "Could not adjust volume: ${e.message}")
        }
    }

    private fun restoreOutputVolume() {
        if (previousMusicVolume >= 0) {
            try {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previousMusicVolume, 0)
            } catch (_: Exception) {
            }
            previousMusicVolume = -1
        }
    }

    private suspend fun processAudioLoop() {
        val chunkSize = 1024
        val buffer = ShortArray(chunkSize)

        while (currentCoroutineContext().isActive && isRunning) {
            val recorder = audioRecord ?: break
            val track = audioTrack ?: break

            try {
                val read = recorder.read(buffer, 0, chunkSize)
                if (read > 0) {
                    val inputChunk = if (read == chunkSize) buffer else buffer.copyOf(read)
                    val processed = voiceProcessor.processAudio(inputChunk)

                    var hasSignal = false
                    for (s in processed) {
                        if (s != 0.toShort()) {
                            hasSignal = true
                            break
                        }
                    }

                    if (!hasSignal) {
                        track.write(processed, 0, processed.size)
                    } else {
                        val outBuffer = ShortArray(processed.size)
                        val gain = if (isHeadsetConnected() || isTestMode) 1.25f else 1.35f

                        for (i in processed.indices) {
                            val samp = (processed[i] / 32768f) * gain
                            outBuffer[i] =
                                (samp.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
                        }

                        track.write(outBuffer, 0, outBuffer.size)
                    }
                }
                yield()
            } catch (e: Exception) {
                Log.e("AudioRouter", "Loop error: ${e.message}")
                if (!isRunning) break
            }
        }
    }
}
