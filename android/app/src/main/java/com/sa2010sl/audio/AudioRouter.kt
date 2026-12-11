package com.sa2010sl.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.os.Build
import android.util.Log
import kotlinx.coroutines.*
import kotlin.math.*

/**
 * Routes audio from microphone, processes it through VoiceProcessor,
 * and outputs to headset or speaker with low latency and volume protection.
 */
class AudioRouter(private val context: Context) {

    private val sampleRate = 44100
    private val channelConfigIn = AudioFormat.CHANNEL_IN_MONO
    private val channelConfigOut = AudioFormat.CHANNEL_OUT_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val voiceProcessor = VoiceProcessor()

    @Volatile
    private var isRunning = false

    @Volatile
    private var isTestMode = false

    private var routerScope: CoroutineScope? = null
    private var previousMusicVolume: Int = -1

    // Buffer sizes aligned with VoiceProcessor's 1024-sample window for low latency
    private val minRecordBufferSize =
        AudioRecord.getMinBufferSize(sampleRate, channelConfigIn, audioFormat)
    private val minTrackBufferSize =
        AudioTrack.getMinBufferSize(sampleRate, channelConfigOut, audioFormat)
    private val recordBufferSize = max(minRecordBufferSize, 2048)
    private val trackBufferSize = max(minTrackBufferSize, 2048)

    // Subtle Reverb State (4-line Feedback Delay Network)
    private val delayLines = Array(4) { FloatArray(2000) }
    private val delayIndices = IntArray(4)
    private val delayLens = intArrayOf(1103, 1373, 1597, 1993)
    private val feedback = 0.35f

    @SuppressLint("MissingPermission")
    fun start(persona: String = "neutral") {
        if (isRunning) {
            setPersona(persona)
            return
        }

        try {
            voiceProcessor.setPersona(persona)
            resetReverbState()

            // 1. Initialize AudioRecord (prefer VOICE_RECOGNITION to avoid harsh OS AGC, fallback to MIC)
            audioRecord = createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                ?: createAudioRecord(MediaRecorder.AudioSource.MIC)

            if (audioRecord == null || audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e("AudioRouter", "AudioRecord initialization failed")
                stop()
                return
            }

            // 2. Initialize AudioTrack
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

            // 3. Adjust output volume safely based on headset vs speaker
            applySafeOutputVolume()

            // 4. Start recording & playback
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
            val targetRatio = if (isHeadsetConnected() || isTestMode) 0.65f else 0.80f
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

    private fun resetReverbState() {
        for (j in 0 until 4) {
            delayLines[j].fill(0f)
            delayIndices[j] = 0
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

                    // Check if VoiceProcessor's noise gate returned pure silence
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
                        val revMix = if (isTestMode || isHeadsetConnected()) 0.08f else 0.14f
                        val gain = if (isHeadsetConnected()) 1.1f else 1.25f

                        for (i in processed.indices) {
                            val samp = processed[i] / 32768f

                            var wet = 0.0f
                            for (j in 0 until 4) {
                                val idx = delayIndices[j]
                                val dOut = delayLines[j][idx]
                                wet += dOut
                                delayLines[j][idx] = samp + dOut * feedback
                                delayIndices[j] = (idx + 1) % delayLens[j]
                            }
                            wet *= 0.25f

                            val mixed = samp * (1f - revMix) + wet * revMix
                            val amplified = mixed * gain
                            outBuffer[i] =
                                (amplified.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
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
