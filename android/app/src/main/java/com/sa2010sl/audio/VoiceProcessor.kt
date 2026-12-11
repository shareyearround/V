package com.sa2010sl.audio

import kotlin.math.*

/**
 * Real-time voice processor using adaptive-window SOLA (Synchronized Overlap-Add)
 * with continuous sample carryover to prevent audio crackling and metallic ringing.
 */
class VoiceProcessor {

    // DSP Parameters
    private var pitchRatio: Float = 1.0f

    // Subtle LFO for natural vocal variation
    private val lfoFreq: Float = 4.5f
    private var lfoDepth: Float = 0.001f
    private var lfoPhase: Float = 0.0f

    private val sampleRate = 44100

    // Filter Chain
    private val filters = ArrayList<BiQuadFilter>()

    // Adaptive SOLA State (1024 for deep male voices, 512 for upward female pitch shifts)
    private var windowSize = 1024
    private var overlap = 256
    private var outputTail = FloatArray(windowSize + overlap * 2)

    // Carryover buffer so chunk boundaries never leave empty audio gaps
    private var pendingInput = FloatArray(0)

    // Noise Gate State (calibrated so soft speech is not cut off)
    private var energy = 0.0f
    private val energyAlpha = 0.92f
    private var isGateOpen = false
    private val gateThresholdHigh = 0.012f
    private val gateThresholdLow = 0.006f
    private var gateHoldFrames = 0
    private val maxHoldFrames = 20

    // Soft Limiter State
    private var envelope = 0.0f

    fun setPersona(persona: String) {
        filters.clear()
        lfoDepth = 0.001f

        when (persona.lowercase()) {
            // --- MALE VARIATIONS (Preserved) ---
            "mv1", "male" -> { // Natural Baritone
                pitchRatio = 0.90f
                filters.add(BiQuadFilter.lowShelf(180f, -2.0f, sampleRate))
                filters.add(BiQuadFilter.peaking(2600f, 2.0f, 1.0f, sampleRate))
                filters.add(BiQuadFilter.highShelf(7000f, -4.0f, sampleRate))
            }
            "mv2" -> { // Deep & Resonant
                pitchRatio = 0.84f
                filters.add(BiQuadFilter.lowShelf(140f, -1.0f, sampleRate))
                filters.add(BiQuadFilter.peaking(220f, 2.0f, 0.8f, sampleRate))
                filters.add(BiQuadFilter.peaking(2200f, 1.2f, 0.8f, sampleRate))
            }
            "mv3" -> { // Warm / Friendly
                pitchRatio = 0.94f
                filters.add(BiQuadFilter.peaking(3000f, 1.5f, 1.0f, sampleRate))
                filters.add(BiQuadFilter.lowShelf(120f, -1.5f, sampleRate))
                filters.add(BiQuadFilter.peaking(500f, -1.5f, 1.0f, sampleRate))
            }
            "mv4" -> { // Crisp / Professional
                pitchRatio = 0.88f
                filters.add(BiQuadFilter.highPass(80f, 0.7f, sampleRate))
                filters.add(BiQuadFilter.peaking(3400f, 2.5f, 1.4f, sampleRate))
                filters.add(BiQuadFilter.highShelf(6000f, -3.0f, sampleRate))
            }

            // --- FEMALE VARIATIONS (Tuned to remove ringing & add warmth) ---
            "fv1", "female" -> { // Natural Mature Female
                pitchRatio = 1.12f
                filters.add(BiQuadFilter.highPass(130f, 0.7f, sampleRate))
                filters.add(BiQuadFilter.peaking(650f, 2.2f, 1.1f, sampleRate))
                filters.add(BiQuadFilter.peaking(2400f, 1.5f, 1.2f, sampleRate))
                filters.add(BiQuadFilter.peaking(4200f, -3.5f, 1.2f, sampleRate))
            }
            "fv2" -> { // Soft / Sweet
                pitchRatio = 1.10f
                filters.add(BiQuadFilter.highPass(140f, 0.7f, sampleRate))
                filters.add(BiQuadFilter.peaking(550f, 1.8f, 1.0f, sampleRate))
                filters.add(BiQuadFilter.peaking(3800f, -3.0f, 1.2f, sampleRate))
                filters.add(BiQuadFilter.highShelf(5000f, 1.0f, sampleRate))
            }
            "fv3" -> { // Bright / Energetic
                pitchRatio = 1.17f
                filters.add(BiQuadFilter.highPass(160f, 0.7f, sampleRate))
                filters.add(BiQuadFilter.peaking(750f, 2.5f, 1.1f, sampleRate))
                filters.add(BiQuadFilter.peaking(1400f, -2.0f, 1.0f, sampleRate))
                filters.add(BiQuadFilter.peaking(4500f, -3.5f, 1.2f, sampleRate))
            }
            "fv4" -> { // Smooth Radio Female
                pitchRatio = 1.14f
                filters.add(BiQuadFilter.highPass(120f, 0.7f, sampleRate))
                filters.add(BiQuadFilter.peaking(320f, 1.5f, 0.9f, sampleRate))
                filters.add(BiQuadFilter.peaking(2100f, 2.0f, 1.3f, sampleRate))
                filters.add(BiQuadFilter.peaking(4000f, -3.5f, 1.2f, sampleRate))
            }

            else -> { // Neutral
                pitchRatio = 1.0f
                lfoDepth = 0.0f
            }
        }

        // Adapt SOLA window size so upward pitch shifts never starve for samples
        if (pitchRatio > 1.0f) {
            windowSize = 512
            overlap = 128
        } else {
            windowSize = 1024
            overlap = 256
        }
        outputTail = FloatArray(windowSize + overlap * 2)
        pendingInput = FloatArray(0)

        // Clean high-frequency hiss & feedback reduction
        filters.add(BiQuadFilter.lowPass(5800f, 0.7f, sampleRate))
    }

    fun processAudio(inputShorts: ShortArray): ShortArray {
        if (inputShorts.isEmpty()) return inputShorts

        val input = FloatArray(inputShorts.size) { inputShorts[it] / 32768f }

        // 1. Noise Gate with Hysteresis and Hold Timer
        var blockMax = 0f
        for (f in input) {
            val absF = abs(f)
            if (absF > blockMax) blockMax = absF
        }
        energy = energyAlpha * energy + (1f - energyAlpha) * blockMax

        if (energy > gateThresholdHigh) {
            isGateOpen = true
            gateHoldFrames = maxHoldFrames
        } else if (energy < gateThresholdLow) {
            if (gateHoldFrames > 0) {
                gateHoldFrames--
            } else {
                isGateOpen = false
            }
        }

        if (!isGateOpen) {
            pendingInput = FloatArray(0)
            return ShortArray(inputShorts.size)
        }

        // 2. Modulate Pitch subtly with LFO
        var currentRatio = pitchRatio
        if (lfoDepth > 0f) {
            val lfoVal = sin(lfoPhase) * lfoDepth
            currentRatio *= (1.0f + lfoVal)
            lfoPhase += (2f * PI.toFloat() * lfoFreq) / sampleRate * input.size
            if (lfoPhase > 2f * PI.toFloat()) lfoPhase -= 2f * PI.toFloat()
        }

        // 3. Pitch Shift using continuous carryover + SOLA
        val processedFloat = if (abs(currentRatio - 1.0f) > 0.01f) {
            processSOLAWithCarryover(input, currentRatio)
        } else {
            pendingInput = FloatArray(0)
            input
        }

        // 4. Apply EQ Filters
        var filtered = processedFloat
        for (filter in filters) {
            filtered = filter.process(filtered)
        }

        // 5. Soft Knee Limiter & Convert back to 16-bit PCM
        val output = ShortArray(filtered.size)
        for (i in filtered.indices) {
            var samp = filtered[i]
            val absVal = abs(samp)

            envelope = if (absVal > envelope) {
                0.1f * absVal + 0.9f * envelope
            } else {
                0.001f * absVal + 0.999f * envelope
            }

            if (envelope > 0.85f) {
                samp *= (0.85f / envelope)
            }

            output[i] = (samp.coerceIn(-1.0f, 1.0f) * 32767f).toInt().toShort()
        }

        return output
    }

    private fun processSOLAWithCarryover(newInput: FloatArray, ratio: Float): FloatArray {
        val combined = FloatArray(pendingInput.size + newInput.size)
        pendingInput.copyInto(combined, 0)
        newInput.copyInto(combined, pendingInput.size)

        val resampleFactor = 1.0f / ratio
        val resampled = resampleLinear(combined, resampleFactor)

        val targetSize = newInput.size
        val output = FloatArray(targetSize)

        val synHop = windowSize / 4
        val anaHop = max(1, (synHop / ratio).toInt())

        if (outputTail.size < windowSize) {
            outputTail = FloatArray(windowSize + overlap * 2)
        }

        val tempOut = FloatArray(targetSize + windowSize + overlap * 2)
        for (i in outputTail.indices) {
            if (i < tempOut.size) tempOut[i] = outputTail[i]
        }

        var currentOutEnd = outputTail.size
        var inPtr = 0
        var outPtr = 0

        while (inPtr + windowSize <= resampled.size && outPtr < targetSize) {
            val searchStart = max(0, outPtr - overlap)
            val searchEnd = min(currentOutEnd, outPtr + overlap)

            var bestOffset = 0
            var maxCorr = -Float.MAX_VALUE

            if (searchEnd > searchStart) {
                for (checkPos in searchStart until searchEnd) {
                    var corr = 0.0f
                    val compareLen = min(windowSize, currentOutEnd - checkPos)
                    for (k in 0 until compareLen step 4) {
                        corr += resampled[inPtr + k] * tempOut[checkPos + k]
                    }
                    if (corr > maxCorr) {
                        maxCorr = corr
                        bestOffset = checkPos - outPtr
                    }
                }
            }

            val actualPos = max(0, outPtr + bestOffset)

            for (i in 0 until windowSize) {
                val win = 0.5f * (1f - cos(2f * PI.toFloat() * i / (windowSize - 1)))
                if (actualPos + i < tempOut.size) {
                    tempOut[actualPos + i] += resampled[inPtr + i] * win
                }
            }

            inPtr += anaHop
            outPtr += synHop
            currentOutEnd = max(currentOutEnd, actualPos + windowSize)
        }

        // Save unconsumed original samples for the next audio block
        val consumedOriginal = (inPtr * ratio).toInt().coerceIn(0, combined.size)
        val leftoverCount = combined.size - consumedOriginal
        pendingInput = if (leftoverCount > 0 && leftoverCount < windowSize * 4) {
            combined.copyOfRange(consumedOriginal, combined.size)
        } else {
            FloatArray(0)
        }

        // Save tail for smooth overlap into next output block
        val remaining = max(0, currentOutEnd - targetSize)
        for (i in 0 until outputTail.size) {
            outputTail[i] = if (i < remaining && targetSize + i < tempOut.size) {
                tempOut[targetSize + i]
            } else {
                0f
            }
        }

        // Makeup gain (0.78f) so processed voice is loud and clear instead of quiet
        for (i in 0 until targetSize) {
            output[i] = tempOut[i] * 0.78f
        }

        return output
    }

    private fun resampleLinear(input: FloatArray, factor: Float): FloatArray {
        val newSize = max(1, (input.size * factor).toInt())
        val output = FloatArray(newSize)
        for (i in 0 until newSize) {
            val pos = i / factor
            val i0 = pos.toInt().coerceIn(0, input.size - 1)
            val i1 = min(i0 + 1, input.size - 1)
            val frac = pos - i0
            output[i] = input[i0] * (1f - frac) + input[i1] * frac
        }
        return output
    }

    // --- BiQuad Filter ---
    class BiQuadFilter(
        private var b0: Float, private var b1: Float, private var b2: Float,
        private var a1: Float, private var a2: Float
    ) {
        private var x1 = 0f
        private var x2 = 0f
        private var y1 = 0f
        private var y2 = 0f

        fun process(input: FloatArray): FloatArray {
            val output = FloatArray(input.size)
            for (i in input.indices) {
                val x = input[i]
                val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1
                x1 = x
                y2 = y1
                y1 = y
                output[i] = y
            }
            return output
        }

        companion object {
            fun lowShelf(freq: Float, dbGain: Float, sampleRate: Int): BiQuadFilter {
                val a = 10f.pow(dbGain / 40f)
                val w0 = 2f * PI.toFloat() * freq / sampleRate
                val alpha = sin(w0) / 2f * sqrt((a + 1 / a) * (1 / 0.7f - 1) + 2)
                val cosw = cos(w0)
                val a0 = (a + 1) + (a - 1) * cosw + 2 * sqrt(a) * alpha
                return BiQuadFilter(
                    (a * ((a + 1) - (a - 1) * cosw + 2 * sqrt(a) * alpha)) / a0,
                    (2 * a * ((a - 1) - (a + 1) * cosw)) / a0,
                    (a * ((a + 1) - (a - 1) * cosw - 2 * sqrt(a) * alpha)) / a0,
                    (-2 * ((a - 1) + (a + 1) * cosw)) / a0,
                    ((a + 1) + (a - 1) * cosw - 2 * sqrt(a) * alpha) / a0
                )
            }

            fun highShelf(freq: Float, dbGain: Float, sampleRate: Int): BiQuadFilter {
                val a = 10f.pow(dbGain / 40f)
                val w0 = 2f * PI.toFloat() * freq / sampleRate
                val alpha = sin(w0) / 2f * sqrt((a + 1 / a) * (1 / 0.7f - 1) + 2)
                val cosw = cos(w0)
                val a0 = (a + 1) - (a - 1) * cosw + 2 * sqrt(a) * alpha
                return BiQuadFilter(
                    (a * ((a + 1) + (a - 1) * cosw + 2 * sqrt(a) * alpha)) / a0,
                    (-2 * a * ((a - 1) + (a + 1) * cosw)) / a0,
                    (a * ((a + 1) + (a - 1) * cosw - 2 * sqrt(a) * alpha)) / a0,
                    (2 * ((a - 1) - (a + 1) * cosw)) / a0,
                    ((a + 1) - (a - 1) * cosw - 2 * sqrt(a) * alpha) / a0
                )
            }

            fun lowPass(freq: Float, q: Float, sampleRate: Int): BiQuadFilter {
                val w0 = 2f * PI.toFloat() * freq / sampleRate
                val alpha = sin(w0) / (2f * q)
                val cosw = cos(w0)
                val a0 = 1f + alpha
                return BiQuadFilter(
                    ((1f - cosw) / 2f) / a0,
                    (1f - cosw) / a0,
                    ((1f - cosw) / 2f) / a0,
                    (-2f * cosw) / a0,
                    (1f - alpha) / a0
                )
            }

            fun highPass(freq: Float, q: Float, sampleRate: Int): BiQuadFilter {
                val w0 = 2f * PI.toFloat() * freq / sampleRate
                val alpha = sin(w0) / (2f * q)
                val cosw = cos(w0)
                val a0 = 1f + alpha
                return BiQuadFilter(
                    ((1f + cosw) / 2f) / a0,
                    -((1f + cosw)) / a0,
                    ((1f + cosw) / 2f) / a0,
                    (-2f * cosw) / a0,
                    (1f - alpha) / a0
                )
            }

            fun peaking(freq: Float, dbGain: Float, q: Float, sampleRate: Int): BiQuadFilter {
                val a = 10f.pow(dbGain / 40f)
                val w0 = 2f * PI.toFloat() * freq / sampleRate
                val alpha = sin(w0) / (2f * q)
                val cosw = cos(w0)
                val a0 = 1f + alpha / a
                return BiQuadFilter(
                    (1f + alpha * a) / a0,
                    (-2f * cosw) / a0,
                    (1f - alpha * a) / a0,
                    (-2f * cosw) / a0,
                    (1f - alpha / a) / a0
                )
            }
        }
    }
}
