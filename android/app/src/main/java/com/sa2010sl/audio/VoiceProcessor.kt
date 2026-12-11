package com.sa2010sl.audio

import kotlin.math.*
import kotlin.random.Random

/**
 * Pengubah suara real-time (mono, PCM 16-bit) berbasis TD-PSOLA.
 *
 * - Pitch (nada) dan formant (ukuran "tenggorokan") diatur TERPISAH,
 *   sehingga suara naik tanpa jadi suara tupai.
 * - Otomatis mempelajari nada asli pembicara, lalu menyesuaikan besar
 *   perubahannya (pembicara laki-laki maupun perempuan).
 * - Panjang output selalu sama dengan panjang input.
 * - Latensi algoritma sekitar 50 ms.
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
    private val inBuf = FloatArray(ringSize)                   // suara asli (sudah high-pass)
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

    // ---------------- Deteksi nada (YIN) ----------------
    private val decim = 4
    private val yinWindow = 256
    private val yinMaxLag = maxPeriod / decim
    private val yinMinLag = max(2, minPeriod / decim)
    private val yinFrame = FloatArray(yinWindow + yinMaxLag + 1)
    private val yinDiff = FloatArray(yinMaxLag + 1)
    private val recentPeriods = IntArray(3)
    private var recentCount = 0
    private var heldMarks = 0                 // berapa titik berturut-turut "ditahan"
    private var aperiodicity = 1f             // 0 = nada sangat jelas

    // ---------------- Kalibrasi pembicara ----------------
    private val priorF0 = 150f
    private var logSpeakerF0 = ln(priorF0)
    private var voicedCount = 20

    /** Perkiraan nada asli pembicara (Hz), bisa ditampilkan di UI. */
    @Volatile
    var speakerPitchHz: Float = priorF0
        private set

    // ---------------- Noise gate adaptif ----------------
    private var level = 0f
    private var noiseFloor = 0.003f
    private var gateOpen = false
    private var gateHold = 0
    private var gateGain = 0f
    private val levelAttack = coef(0.002f)
    private val levelRelease = coef(0.050f)
    private val gateAttack = coef(0.003f)
    private val gateRelease = coef(0.120f)

    // ---------------- Penyamaan volume & desah ----------------
    private var inPower = 0f
    private var outPower = 0f
    private var loudness = 1f
    private val powerCoef = coef(0.200f)
    private var breathEnv = 0f
    private val jitterRandom = Random(7)
    private val breathRandom = Random(11)

    // ---------------- Filter ----------------
    private val inputHighPass = BiQuadFilter.highPass(70f, 0.707f, sampleRate)
    private val pitchLowPass = BiQuadFilter.lowPass(900f, 0.707f, sampleRate)
    private val breathHighPass = BiQuadFilter.highPass(3500f, 0.707f, sampleRate)
    private var filters: List<BiQuadFilter> = emptyList()

    // setPersona() boleh dipanggil dari UI thread; diterapkan di audio thread.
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
    }

    /** Mulai aliran audio baru. Kalibrasi nada pembicara tetap disimpan. */
    @Synchronized
    fun reset() = resetStream()

    /**
     * Ambil sisa suara yang masih tertahan (~50 ms). Panggil SEKALI saat selesai
     * merekam voice note, lalu tulis hasilnya ke file agar ujung kata tidak hilang.
     */
    @Synchronized
    fun flush(): ShortArray {
        if (persona == null) return ShortArray(0)
        val tail = processAudio(ShortArray(latency))
        resetStream()
        return tail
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
            filters = it.eq() + BiQuadFilter.lowPass(9500f, 0.707f, sampleRate)
        }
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
        "mv3" -> Persona(128f, 1.02f, 1.08f, 0.015f) {          // Hangat & ramah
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
        "fv1", "female" -> Persona(245f, 1.21f, 1.10f, 0.025f) { // Gadis muda natural
            listOf(
                BiQuadFilter.highPass(150f, 0.707f, sampleRate),
                BiQuadFilter.peaking(380f, -1.5f, 1.0f, sampleRate),
                BiQuadFilter.peaking(3000f, 2.0f, 1.0f, sampleRate),
                BiQuadFilter.highShelf(7000f, 1.0f, sampleRate)
            )
        }
        "fv2", "imut", "cute" -> Persona(275f, 1.27f, 1.18f, 0.045f) { // Imut & lembut
            listOf(
                BiQuadFilter.highPass(170f, 0.707f, sampleRate),
                BiQuadFilter.peaking(420f, -2.0f, 1.0f, sampleRate),
                BiQuadFilter.peaking(3300f, 2.0f, 1.0f, sampleRate),
                BiQuadFilter.peaking(6500f, -2.0f, 2.0f, sampleRate),
                BiQuadFilter.highShelf(8000f, 2.0f, sampleRate)
            )
        }
        "fv3" -> Persona(295f, 1.30f, 1.25f, 0.025f) {           // Imut & ceria
            listOf(
                BiQuadFilter.highPass(180f, 0.707f, sampleRate),
                BiQuadFilter.peaking(500f, -2.0f, 1.0f, sampleRate),
                BiQuadFilter.peaking(3600f, 2.5f, 1.2f, sampleRate),
                BiQuadFilter.peaking(6500f, -2.5f, 2.0f, sampleRate),
                BiQuadFilter.highShelf(8000f, 1.5f, sampleRate)
            )
        }
        "fv4" -> Persona(220f, 1.17f, 1.05f, 0.035f) {           // Perempuan muda kalem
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
        heldMarks = 0
        aperiodicity = 1f
        filters.forEach { it.reset() }
        level = 0f; gateOpen = false; gateHold = 0; gateGain = 0f
        inPower = 0f; outPower = 0f; loudness = 1f; breathEnv = 0f
        inputHighPass.reset(); pitchLowPass.reset(); breathHighPass.reset()
    }

    // ================= 1. Input + noise gate =================
    private fun pushInput(source: ShortArray, offset: Int, n: Int) {
        for (i in 0 until n) {
            val x = inputHighPass.processSample(source[offset + i] / 32768f)
            val index = (written and mask.toLong()).toInt()
            inBuf[index] = x
            lowBuf[index] = pitchLowPass.processSample(x)

            val a = abs(x)
            level += (a - level) * if (a > level) levelAttack else levelRelease

            // Lantai noise mengikuti kondisi ruangan
            noiseFloor += if (level < noiseFloor) (level - noiseFloor) * 0.0005f
                          else noiseFloor * 0.000004f
            noiseFloor = noiseFloor.coerceIn(0.0008f, 0.008f)

            val openAt = max(0.004f, noiseFloor * 2.5f)
            if (level > openAt) {
                gateOpen = true
                gateHold = sampleRate * 3 / 10
            } else if (level < openAt * 0.6f) {
                if (gateHold > 0) gateHold-- else gateOpen = false
            }
            val target = if (gateOpen) 1f else 0.03f
            gateGain += (target - gateGain) * if (target > gateGain) gateAttack else gateRelease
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

            var period = detectPeriod(probe, if (wasVoiced) markPeriod[last] else 0)
            val voiced = period > 0
            val pos: Long
            if (voiced) {
                period = smoothPeriod(period)
                pos = if (wasVoiced) alignMark(prev, period) else findPeak(prev + unvoicedHop / 2, period)
            } else {
                recentCount = 0
                heldMarks = 0
                period = unvoicedHop
                pos = prev + unvoicedHop
            }

            var pitch = 1f
            if (voiced) {
                val logF0 = ln(sampleRate.toFloat() / period)
                // Kalibrasi hanya dari deteksi yang meyakinkan dan masuk akal
                val plausible = voicedCount < 200 || abs(logF0 - logSpeakerF0) < ln(2.2f)
                if (heldMarks == 0 && aperiodicity < 0.2f && plausible) {
                    voicedCount = min(voicedCount + 1, 100000)
                    val weight = max(1f / voicedCount, 0.002f)
                    logSpeakerF0 += (logF0 - logSpeakerF0) * weight
                    speakerPitchHz = exp(logSpeakerF0)
                }

                var outF0 = exp(ln(p.targetF0) + p.intonation * (logF0 - logSpeakerF0))
                // Tahan lembut nada tinggi agar tidak melengking
                if (outF0 > 330f) outF0 = 330f + (outF0 - 330f) * 0.3f
                pitch = (outF0 / exp(logF0)).coerceIn(0.5f, 2.5f)
            }

            // Perkiraan formant pembicara: 120 Hz -> 1.0, 220 Hz -> 1.17
            val t = (logSpeakerF0 - ln(120f)) / (ln(220f) - ln(120f))
            val speakerFormant = 1f + 0.17f * t.coerceIn(-0.2f, 1.2f)
            var formant = (p.formant / speakerFormant).coerceIn(0.78f, 1.35f)
            // Huruf seperti s, f, sy digeser lebih sedikit agar tidak menusuk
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

    /** Algoritma YIN. Mengembalikan panjang periode (sampel), 0 jika tidak bersuara. */
    private fun detectPeriod(center: Long, previous: Int): Int {
        val start = center - (yinFrame.size * decim) / 2
        var energy = 0f
        for (i in yinFrame.indices) {
            val v = read(lowBuf, start + i * decim)
            yinFrame[i] = v
            energy += v * v
        }
        if (sqrt(energy / yinFrame.size) < max(0.0025f, noiseFloor * 1.2f)) return 0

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
        var lag = yinMinLag
        while (lag < yinMaxLag) {
            if (yinDiff[lag] < 0.15f) {
                while (lag + 1 < yinMaxLag && yinDiff[lag + 1] < yinDiff[lag]) lag++
                best = lag
                break
            }
            lag++
        }
        if (best < 0) {
            var lowest = 0.35f
            for (k in yinMinLag until yinMaxLag) {
                if (yinDiff[k] < lowest) { lowest = yinDiff[k]; best = k }
            }
        }
        best = keepContinuity(best, previous)
        if (best < 0) return 0
        aperiodicity = yinDiff[best]

        // Interpolasi parabola agar nada lebih presisi
        val a = yinDiff[best - 1]
        val b = yinDiff[best]
        val c = yinDiff[best + 1]
        val denom = a - 2f * b + c
        val shift = if (abs(denom) > 1e-9f) (0.5f * (a - c) / denom).coerceIn(-1f, 1f) else 0f
        return ((best + shift) * decim).roundToInt().coerceIn(minPeriod, maxPeriod)
    }

    /**
     * Menjaga nada tetap tersambung. Hanya berlaku sebentar (maks. 8 titik),
     * supaya salah deteksi tidak "terkunci".
     */
    private fun keepContinuity(best: Int, previous: Int): Int {
        if (previous <= 0) { heldMarks = 0; return best }
        val prevLag = previous.toFloat() / decim
        val from = max(yinMinLag, (prevLag * 0.8f).toInt())
        val to = min(yinMaxLag - 1, (prevLag * 1.2f).roundToInt())
        var near = -1
        for (k in from..to) {
            if (near < 0 || yinDiff[k] < yinDiff[near]) near = k
        }
        if (near < 0 || heldMarks >= 8) {
            if (best >= 0) heldMarks = 0
            return best
        }
        // 1) Vokal melemah/serak: jangan langsung kembali ke suara asli
        val fading = best < 0 && yinDiff[near] < 0.5f
        // 2) Lompatan satu oktaf mendadak: penyebab suara tiba-tiba melengking
        val ratio = if (best >= 0) best / prevLag else 1f
        val octaveJump = best >= 0 && (ratio in 1.7f..2.3f || ratio in 0.43f..0.59f) &&
                yinDiff[near] < yinDiff[best] + 0.15f
        if (fading || octaveJump) {
            heldMarks++
            return near
        }
        heldMarks = 0
        return best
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
                // Jitter sangat kecil supaya tidak terdengar seperti robot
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

            // Resampling di dalam grain = menggeser formant tanpa mengubah nada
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

            // Samakan volume hasil dengan volume asli
            if (gate > 0.5f) {
                inPower += (dry * dry - inPower) * powerCoef
                outPower += (y * y - outPower) * powerCoef
                val wanted = sqrt((inPower + 1e-7f) / (outPower + 1e-7f)).coerceIn(0.7f, 1.8f)
                loudness += (wanted - loudness) * powerCoef
            }
            y *= loudness

            if (p.breath > 0f) {
                breathEnv += (abs(y) - breathEnv) * levelRelease
                val noise = breathHighPass.processSample(breathRandom.nextFloat() * 2f - 1f)
                y += noise * breathEnv * p.breath * 4f
            }

            for (filter in filters) y = filter.processSample(y)
            y *= gate

            // Soft limiter: tidak pecah saat suara keras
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
            if (abs(y) < 1e-20f) y = 0f // cegah denormal (boros CPU)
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
