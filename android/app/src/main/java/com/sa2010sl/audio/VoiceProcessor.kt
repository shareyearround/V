package com.sa2010sl.audio

import kotlin.math.*
import kotlin.random.Random

/**
 * Pengubah suara real-time (mono, PCM 16-bit) berbasis TD-PSOLA.
 * Dilengkapi input pre-leveler (tahan perubahan jarak mic) dan
 * octave-locked YIN pitch tracker agar nada tidak lepas kontrol.
 */
class VoiceProcessor(private val sampleRate: Int = 44100) {

    private class Persona(
        val targetF0: Float,      // nada rata-rata yang dituju (Hz)
        val formant: Float,       // 1.0 = pria dewasa; makin besar = makin muda/kecil
        val intonation: Float,    // >1 = naik-turun nada lebih ekspresif
        val breath: Float,        // desah halus agar lembut
        val eq: () -> List<BiQuadFilter>
    )

    // ---------------- Ukuran waktu (mengikuti sample rate) ----------------
    private val minPeriod = sampleRate / 500
    private val maxPeriod = sampleRate / 75
    private val unvoicedHop = sampleRate / 250                 // 4 ms
    private val lookAhead = sampleRate * 900 / 44100
    private val maxHalf = sampleRate * 720 / 44100
    private val latency = maxHalf + maxPeriod + lookAhead
    private val gateLookAhead = sampleRate / 200               // 5 ms

    // ---------------- Ring buffer ----------------
    private val ringSize = 1 shl 15
    private val mask = ringSize - 1
    private val inBuf = FloatArray(ringSize)                   // suara asli (sudah high-pass & leveled)
    private val lowBuf = FloatArray(ringSize)                  // low-pass, untuk deteksi nada
    private val gateBuf = FloatArray(ringSize)
    private val accBuf = FloatArray(ringSize)
    private val weightBuf = FloatArray(ringSize)
    private var written = 0L

    // ---------------- Titik analisis (pitch mark) ----------------
    private val markSize = 1024
    private val markPos = LongArray(markSize)
    private val markPeriod = IntArray(markSize)
    private val markVoiced = BooleanArray(markSize)
    private val markPitch = FloatArray(markSize)
    private val markFormant = FloatArray(markSize)
    private var markCount = 0L
    private var markRead = 0L
    private var synthPos = 0.0

    // ---------------- Deteksi nada (YIN dengan pengunci oktaf) ----------------
    private val decim = 4
    private val yinWindow = 256
    private val yinMaxLag = maxPeriod / decim
    private val yinMinLag = max(2, minPeriod / decim)
    private val yinFrame = FloatArray(yinWindow + yinMaxLag + 1)
    private val yinDiff = FloatArray(yinMaxLag + 1)
    private val recentPeriods = IntArray(3)
    private var recentCount = 0
    private var lastStablePeriod = 0
    private var smoothedPitch = 1f

    // ---------------- Kalibrasi pembicara ----------------
    private val priorF0 = 150f
    private var logSpeakerF0 = ln(priorF0)
    private var voicedCount = 20

    /** Perkiraan nada asli pembicara (Hz), bisa ditampilkan di UI. */
    @Volatile
    var speakerPitchHz: Float = priorF0
        private set

    // ---------------- Input Pre-Leveler (tahan jarak dekat/jauh) ----------------
    private var inputEnv = 0.05f
    private val compAttack = coef(0.004f)
    private val compRelease = coef(0.080f)

    // ---------------- Noise gate adaptif ----------------
    private var level = 0f
    private var noiseFloor = 0.003f
    private var gateOpen = false
    private var gateHold = 0
    private var gateGain = 0f
    private val levelAttack = coef(0.002f)
    private val levelRelease = coef(0.050f)
    private val gateAttack = coef(0.003f)
    private val gateRelease = coef(0.100f)

    // ---------------- Penyamaan volume & desah ----------------
    private var inPower = 0f
    private var outPower = 0f
    private var loudness = 1f
    private val powerCoef = coef(0.200f)
    private var breathEnv = 0f
    private val jitterRandom = Random(7)
    private val breathRandom = Random(11)

    // ---------------- Filter ----------------
    private val inputHighPass = BiQuadFilter.highPass(75f, 0.707f, sampleRate)
    private val pitchLowPass = BiQuadFilter.lowPass(850f, 0.707f, sampleRate)
    private val breathHighPass = BiQuadFilter.highPass(3600f, 0.707f, sampleRate)
    private var filters: List<BiQuadFilter> = emptyList()

    @Volatile
    private var requestedPersona = "neutral"
    private var activeName = ""
    private var persona: Persona? = null

    fun setPersona(persona: String) {
        requestedPersona = persona.lowercase()
    }

    /** Panggil jika orang yang berbicara berganti. */
    @Synchronized
    fun resetCalibration() {
        logSpeakerF0 = ln(priorF0)
        voicedCount = 20
        speakerPitchHz = priorF0
        lastStablePeriod = 0
        smoothedPitch = 1f
    }

    @Synchronized
    fun processAudio(inputShorts: ShortArray): ShortArray {
        if (inputShorts.isEmpty()) return inputShorts
        applyPersonaIfChanged()

        val p = persona ?: return inputShorts.copyOf()

        val output = ShortArray(inputShorts.size)
        var offset = 0
        while (offset < inputShorts.size) {
            val n = min(512, inputShorts.size - offset)
            pushInput(inputShorts, offset, n)
            analyze(p)
            val outStart = written - n - latency
            synthesize(outStart + n + maxHalf)
            render(p, output, offset, n, outStart)
            offset += n
        }
        return output
    }

    private fun applyPersonaIfChanged() {
        val name = requestedPersona
        if (name == activeName) return
        activeName = name
        val wasBypassed = persona == null
        persona = createPersona(name)
        persona?.let {
            filters = it.eq() + BiQuadFilter.lowPass(9000f, 0.707f, sampleRate)
        }
        smoothedPitch = 1f
        if (wasBypassed) resetStream()
    }

    private fun createPersona(name: String): Persona? = when (name) {
        // ---------------- LAKI-LAKI ----------------
        "mv1", "male" -> Persona(115f, 1.00f, 1.00f, 0f) {      // Bariton natural
            listOf(
                BiQuadFilter.lowShelf(180f, 1.5f, sampleRate),
                BiQuadFilter.peaking(2600f, 1.5f, 1.0f, sampleRate),
                BiQuadFilter.highShelf(7000f, -2.0f, sampleRate)
            )
        }
        "mv2" -> Persona(95f, 0.92f, 0.92f, 0f) {               // Dalam & berwibawa
            listOf(
                BiQuadFilter.lowShelf(160f, 2.5f, sampleRate),
                BiQuadFilter.peaking(420f, -1.5f, 1.0f, sampleRate),
                BiQuadFilter.peaking(2200f, 1.0f, 0.8f, sampleRate)
            )
        }
        "mv3" -> Persona(128f, 1.02f, 1.05f, 0.012f) {          // Hangat & ramah
            listOf(
                BiQuadFilter.peaking(250f, 1.5f, 0.9f, sampleRate),
                BiQuadFilter.peaking(3000f, 1.0f, 1.0f, sampleRate),
                BiQuadFilter.highShelf(7000f, -2.0f, sampleRate)
            )
        }
        "mv4" -> Persona(118f, 0.98f, 1.00f, 0f) {              // Jernih & profesional
            listOf(
                BiQuadFilter.highPass(85f, 0.707f, sampleRate),
                BiQuadFilter.peaking(350f, -2.0f, 1.0f, sampleRate),
                BiQuadFilter.peaking(3400f, 2.5f, 1.2f, sampleRate)
            )
        }

        // ---------------- PEREMPUAN ----------------
        "fv1", "female" -> Persona(245f, 1.21f, 1.04f, 0.020f) { // Gadis muda natural
            listOf(
                BiQuadFilter.highPass(150f, 0.707f, sampleRate),
                BiQuadFilter.peaking(380f, -1.5f, 1.0f, sampleRate),
                BiQuadFilter.peaking(3000f, 2.0f, 1.0f, sampleRate),
                BiQuadFilter.highShelf(7000f, 1.0f, sampleRate)
            )
        }
        "fv2", "imut", "cute" -> Persona(272f, 1.26f, 1.05f, 0.028f) { // Imut & lembut (stabil)
            listOf(
                BiQuadFilter.highPass(170f, 0.707f, sampleRate),
                BiQuadFilter.peaking(420f, -2.0f, 1.0f, sampleRate),
                BiQuadFilter.peaking(3300f, 2.0f, 1.0f, sampleRate),
                BiQuadFilter.peaking(6500f, -2.5f, 2.0f, sampleRate),
                BiQuadFilter.highShelf(8000f, 1.5f, sampleRate)
            )
        }
        "fv3" -> Persona(290f, 1.29f, 1.08f, 0.020f) {           // Imut & ceria
            listOf(
                BiQuadFilter.highPass(180f, 0.707f, sampleRate),
                BiQuadFilter.peaking(500f, -2.0f, 1.0f, sampleRate),
                BiQuadFilter.peaking(3600f, 2.5f, 1.2f, sampleRate),
                BiQuadFilter.peaking(6500f, -2.5f, 2.0f, sampleRate),
                BiQuadFilter.highShelf(8000f, 1.5f, sampleRate)
            )
        }
        "fv4" -> Persona(220f, 1.17f, 1.02f, 0.025f) {           // Perempuan muda kalem
            listOf(
                BiQuadFilter.highPass(130f, 0.707f, sampleRate),
                BiQuadFilter.peaking(300f, 1.0f, 0.9f, sampleRate),
                BiQuadFilter.peaking(2500f, 1.5f, 1.2f, sampleRate),
                BiQuadFilter.peaking(5500f, -2.0f, 1.5f, sampleRate)
            )
        }

        else -> null // Netral: suara asli
    }

    private fun resetStream() {
        inBuf.fill(0f); lowBuf.fill(0f); gateBuf.fill(0f)
        accBuf.fill(0f); weightBuf.fill(0f)
        written = 0L
        markCount = 0L
        markRead = 0L
        synthPos = 0.0
        recentCount = 0
        lastStablePeriod = 0
        smoothedPitch = 1f
        inputEnv = 0.05f
        level = 0f; gateOpen = false; gateHold = 0; gateGain = 0f
        inPower = 0f; outPower = 0f; loudness = 1f; breathEnv = 0f
        inputHighPass.reset(); pitchLowPass.reset(); breathHighPass.reset()
    }

    // ================= 1. Input + Pre-Leveler + Noise Gate =================
    private fun pushInput(source: ShortArray, offset: Int, n: Int) {
        for (i in 0 until n) {
            val raw = inputHighPass.processSample(source[offset + i] / 32768f)
            val rawAbs = abs(raw)

            // Deteksi noise floor dari sinyal mentah sebelum kompresi
            level += (rawAbs - level) * if (rawAbs > level) levelAttack else levelRelease
            noiseFloor += if (level < noiseFloor) (level - noiseFloor) * 0.0005f
                          else noiseFloor * 0.000004f
            noiseFloor = noiseFloor.coerceIn(0.0008f, 0.012f)

            val openAt = max(0.006f, noiseFloor * 3.2f)
            if (level > openAt) {
                gateOpen = true
                gateHold = sampleRate / 5
            } else if (level < openAt * 0.6f) {
                if (gateHold > 0) gateHold-- else gateOpen = false
            }
            val target = if (gateOpen) 1f else 0.015f
            gateGain += (target - gateGain) * if (target > gateGain) gateAttack else gateRelease

            // Pre-Leveler: meratakan lonjakan volume saat bicara terlalu dekat ke HP
            inputEnv += (rawAbs - inputEnv) * if (rawAbs > inputEnv) compAttack else compRelease
            val safeEnv = max(inputEnv, 0.04f)
            val compGain = if (safeEnv > 0.14f) {
                // Tekan puncak keras secara halus agar bentuk gelombang tetap utuh
                (0.14f + (safeEnv - 0.14f) * 0.30f) / safeEnv
            } else {
                // Dorong sedikit jika bicara agak jauh
                (0.11f / safeEnv).coerceIn(1.0f, 1.8f)
            }
            val leveled = (raw * compGain).coerceIn(-0.92f, 0.92f)

            val index = (written and mask.toLong()).toInt()
            inBuf[index] = leveled
            lowBuf[index] = pitchLowPass.processSample(leveled)
            gateBuf[index] = gateGain
            written++
        }
    }

    // ================= 2. Analisis nada =================
    private fun analyze(p: Persona) {
        while (true) {
            val hasPrevious = markCount > 0
            val last = ((markCount - 1) and (markSize - 1).toLong()).toInt()
            val prev = if (hasPrevious) markPos[last] else 0L
            if (prev + maxPeriod + lookAhead > written) break

            val wasVoiced = hasPrevious && markVoiced[last]
            val probe = prev + if (wasVoiced) markPeriod[last] else unvoicedHop

            var period = detectPeriod(probe)
            val voiced = period > 0
            val pos: Long
            if (voiced) {
                period = smoothPeriod(period)
                lastStablePeriod = period
                pos = if (wasVoiced) alignMark(prev, period) else findPeak(prev + unvoicedHop / 2, period)
            } else {
                recentCount = 0
                period = unvoicedHop
                pos = prev + unvoicedHop
            }

            var pitch = smoothedPitch
            if (voiced) {
                val detectedHz = sampleRate.toFloat() / period
                val logF0 = ln(detectedHz)

                // Hanya perbarui kalibrasi dasar pembicara jika nada berada di rentang wajar (85-300 Hz)
                if (detectedHz in 85f..300f) {
                    voicedCount = min(voicedCount + 1, 100000)
                    val weight = max(1f / voicedCount, 0.0015f)
                    logSpeakerF0 += (logF0 - logSpeakerF0) * weight
                    speakerPitchHz = exp(logSpeakerF0)
                }

                // Batasi penyimpangan intonasi agar tidak melompat terlalu ekstrem
                val deltaLog = (logF0 - logSpeakerF0).coerceIn(-0.35f, 0.35f)
                val outF0 = exp(ln(p.targetF0) + p.intonation * deltaLog)
                val rawPitch = (outF0 / detectedHz).coerceIn(0.60f, 2.25f)

                // Perhalus transisi rasio nada antar-frame agar tidak "hilang kontrol"
                smoothedPitch += (rawPitch - smoothedPitch) * 0.35f
                pitch = smoothedPitch
            }

            // Perkiraan formant pembicara: 120 Hz -> 1.0, 220 Hz -> 1.17
            val t = (logSpeakerF0 - ln(120f)) / (ln(220f) - ln(120f))
            val speakerFormant = 1f + 0.17f * t.coerceIn(-0.2f, 1.2f)
            var formant = (p.formant / speakerFormant).coerceIn(0.80f, 1.32f)
            if (!voiced) formant = 1f + (formant - 1f) * 0.5f

            val slot = (markCount and (markSize - 1).toLong()).toInt()
            markPos[slot] = pos
            markPeriod[slot] = period
            markVoiced[slot] = voiced
            markPitch[slot] = pitch
            markFormant[slot] = formant
            markCount++
        }
    }

    /** Algoritma YIN dengan pengunci kontinuitas periode untuk mencegah lompatan oktaf. */
    private fun detectPeriod(center: Long): Int {
        val start = center - (yinFrame.size * decim) / 2
        var energy = 0f
        for (i in yinFrame.indices) {
            val v = read(lowBuf, start + i * decim)
            yinFrame[i] = v
            energy += v * v
        }
        if (sqrt(energy / yinFrame.size) < 0.008f) return 0

        var sum = 0f
        yinDiff[0] = 1f
        for (lag in 1..yinMaxLag) {
            var d = 0f
            for (i in 0 until yinWindow) {
                val delta = yinFrame[i] - yinFrame[i + lag]
                d += delta * delta
            }
            sum += d
            yinDiff[lag] = if (sum > 0f) d * lag / sum else 1f
        }

        var best = -1

        // 1. Jika sudah ada periode aktif, cari lembah terbaik di sekitar periode tersebut (±35%)
        if (lastStablePeriod > 0) {
            val expectedLag = lastStablePeriod / decim
            val lowBound = max(yinMinLag, (expectedLag * 0.68f).toInt())
            val highBound = min(yinMaxLag - 1, (expectedLag * 1.35f).toInt())
            var bestLocalVal = 0.24f
            for (k in lowBound..highBound) {
                if (yinDiff[k] < bestLocalVal &&
                    yinDiff[k] <= yinDiff[k - 1] &&
                    yinDiff[k] <= yinDiff[k + 1]
                ) {
                    bestLocalVal = yinDiff[k]
                    best = k
                }
            }
        }

        // 2. Jika belum terkunci atau nada berpindah jauh, cari lembah pertama di bawah ambang
        if (best < 0) {
            var lag = yinMinLag
            while (lag < yinMaxLag) {
                if (yinDiff[lag] < 0.15f) {
                    while (lag + 1 < yinMaxLag && yinDiff[lag + 1] < yinDiff[lag]) lag++
                    best = lag
                    break
                }
                lag++
            }
        }

        if (best < 0) {
            var lowest = 0.32f
            for (k in yinMinLag until yinMaxLag) {
                if (yinDiff[k] < lowest) { lowest = yinDiff[k]; best = k }
            }
        }
        if (best < 0) return 0

        // Interpolasi parabola agar nada lebih presisi
        val a = yinDiff[best - 1]
        val b = yinDiff[best]
        val c = yinDiff[best + 1]
        val denom = a - 2f * b + c
        val shift = if (abs(denom) > 1e-9f) (0.5f * (a - c) / denom).coerceIn(-1f, 1f) else 0f
        return ((best + shift) * decim).roundToInt().coerceIn(minPeriod, maxPeriod)
    }

    /** Median 3 nilai: membuang salah deteksi (loncat oktaf). */
    private fun smoothPeriod(period: Int): Int {
        recentPeriods[recentCount % 3] = period
        recentCount++
        if (recentCount < 3) return period
        val (a, b, c) = recentPeriods
        return max(min(a, b), min(max(a, b), c))
    }

    /** Cari titik berikutnya yang bentuk gelombangnya paling mirip periode sebelumnya. */
    private fun alignMark(prev: Long, period: Int): Long {
        val half = period / 2
        val range = period / 5
        var bestPos = prev + period
        var bestScore = -Float.MAX_VALUE
        for (delta in -range..range) {
            val candidate = prev + period + delta
            var cross = 0f
            var energy = 1e-9f
            var k = -half
            while (k < half) {
                val y = read(lowBuf, candidate + k)
                cross += read(lowBuf, prev + k) * y
                energy += y * y
                k += 3
            }
            val score = cross / sqrt(energy)
            if (score > bestScore) { bestScore = score; bestPos = candidate }
        }
        return min(bestPos, prev + maxPeriod)
    }

    private fun findPeak(from: Long, period: Int): Long {
        var bestPos = from
        var peak = -Float.MAX_VALUE
        for (k in 0 until min(period, maxPeriod - unvoicedHop)) {
            val v = read(lowBuf, from + k)
            if (v > peak) { peak = v; bestPos = from + k }
        }
        return bestPos
    }

    // ================= 3. Sintesis PSOLA =================
    private fun synthesize(until: Long) {
        while (synthPos < until && markCount > 0) {
            while (markRead + 1 < markCount) {
                val current = markPos[(markRead and (markSize - 1).toLong()).toInt()]
                val next = markPos[((markRead + 1) and (markSize - 1).toLong()).toInt()]
                if (abs(next - synthPos) <= abs(current - synthPos)) markRead++ else break
            }
            val m = (markRead and (markSize - 1).toLong()).toInt()
            val period = markPeriod[m]
            val formant = markFormant[m]
            val hop: Float
            val half: Float
            if (markVoiced[m]) {
                val jitter = 1f + (jitterRandom.nextFloat() - 0.5f) * 0.008f
                hop = period / markPitch[m] * jitter
                half = max(period / formant, hop * 0.75f)
                    .coerceAtMost(min(period * 1.5f, maxHalf.toFloat()))
            } else {
                hop = unvoicedHop.toFloat()
                half = unvoicedHop.toFloat()
            }
            addGrain(markPos[m], synthPos, half, formant)
            synthPos += hop
        }
    }

    private fun addGrain(source: Long, target: Double, half: Float, formant: Float) {
        val first = max(0L, ceil(target - half).toLong())
        val last = floor(target + half).toLong()
        for (k in first..last) {
            val rel = (k - target).toFloat()
            val window = 0.5f + 0.5f * cos(PI.toFloat() * rel / half)

            val offset = rel * formant
            val whole = floor(offset).toInt()
            val frac = offset - whole
            val i = source + whole
            val y0 = read(inBuf, i - 1)
            val y1 = read(inBuf, i)
            val y2 = read(inBuf, i + 1)
            val y3 = read(inBuf, i + 2)
            val c1 = 0.5f * (y2 - y0)
            val c2 = y0 - 2.5f * y1 + 2f * y2 - 0.5f * y3
            val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
            val sample = ((c3 * frac + c2) * frac + c1) * frac + y1

            val index = (k and mask.toLong()).toInt()
            accBuf[index] += sample * window
            weightBuf[index] += window
        }
    }

    // ================= 4. EQ, volume, limiter =================
    private fun render(p: Persona, output: ShortArray, offset: Int, n: Int, outStart: Long) {
        for (i in 0 until n) {
            val position = outStart + i
            var y = 0f
            var dry = 0f
            var gate = 0f
            if (position >= 0) {
                val index = (position and mask.toLong()).toInt()
                y = accBuf[index] / max(weightBuf[index], 0.6f)
                accBuf[index] = 0f
                weightBuf[index] = 0f
                dry = inBuf[index]
                gate = read(gateBuf, position + gateLookAhead)
            }

            if (gate > 0.5f) {
                inPower += (dry * dry - inPower) * powerCoef
                outPower += (y * y - outPower) * powerCoef
                val wanted = sqrt((inPower + 1e-7f) / (outPower + 1e-7f)).coerceIn(0.75f, 1.65f)
                loudness += (wanted - loudness) * powerCoef
            }
            y *= loudness

            if (p.breath > 0f) {
                breathEnv += (abs(y) - breathEnv) * levelRelease
                val cappedEnv = min(breathEnv, 0.22f)
                val noise = breathHighPass.processSample(breathRandom.nextFloat() * 2f - 1f)
                y += noise * cappedEnv * p.breath * 3.2f
            }

            for (filter in filters) y = filter.processSample(y)
            y *= gate

            val a = abs(y)
            if (a > 0.8f) y = sign(y) * (0.8f + 0.19f * tanh((a - 0.8f) / 0.19f))

            output[offset + i] = (y.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
    }

    private fun read(buffer: FloatArray, position: Long): Float =
        if (position < 0 || position >= written) 0f else buffer[(position and mask.toLong()).toInt()]

    private fun coef(seconds: Float): Float = 1f - exp(-1f / (seconds * sampleRate))

    // --- BiQuad Filter ---
    class BiQuadFilter(
        private var b0: Float, private var b1: Float, private var b2: Float,
        private var a1: Float, private var a2: Float
    ) {
        private var x1 = 0f
        private var x2 = 0f
        private var y1 = 0f
        private var y2 = 0f

        fun processSample(x: Float): Float {
            var y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            if (abs(y) < 1e-20f) y = 0f
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            return y
        }

        fun process(input: FloatArray): FloatArray = FloatArray(input.size) { processSample(input[it]) }

        fun reset() {
            x1 = 0f; x2 = 0f; y1 = 0f; y2 = 0f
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
                val w0 = 2f * PI.toFloat() * min(freq, sampleRate * 0.45f) / sampleRate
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
                val w0 = 2f * PI.toFloat() * min(freq, sampleRate * 0.45f) / sampleRate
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
