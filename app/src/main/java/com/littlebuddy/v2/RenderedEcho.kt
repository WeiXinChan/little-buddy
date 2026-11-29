package com.littlebuddy.v2

/** Per native track. Only accepted output strictly behind an observed playback head is eligible. */
internal class RenderedEcho {
    private val ring = ShortArray(16384)
    private var written = 0L
    private var rendered = 0L
    private var headNs = 0L
    private var playing = false

    @Synchronized fun write(samples: ShortArray, offset: Int, count: Int) {
        repeat(count) { i ->
            ring[written.toInt() and (ring.size - 1)] = samples[offset + i]
            written++
        }
    }

    @Synchronized fun head(value: Long) {
        if (value > rendered && value <= written) { rendered = value; headNs = System.nanoTime() }
    }

    @Synchronized fun playing(value: Boolean) { playing = value }

    @Synchronized fun clear() {
        playing = false
        written = 0
        rendered = 0
        ring.fill(0)
    }

    @Synchronized fun copyRendered(out: ShortArray): Int {
        if (!playing || System.nanoTime() - headNs !in 0..80_000_000L) return 0
        val start = maxOf(0, written - ring.size, rendered - out.size)
        val size = (rendered - start).coerceAtLeast(0).toInt()
        repeat(size) { out[it] = ring[(start.toInt() + it) and (ring.size - 1)] }
        return size
    }
}

/** One 20ms microphone window; no mic history leaves the capture worker.
 * Model a direct path and optional early reflection of 24kHz unity-speed output sampled at 16kHz.
 * An unmodelled path or speech-level residual keeps the original VAD input.
 */
internal class EchoWindow {
    private val mic = ShortArray(320)
    private val quiet = ShortArray(320)
    // 200 ms acoustic delay plus one 20 ms comparison window at 24 kHz.
    // The observed head still bounds eligibility; delay alone never suppresses speech.
    private val reference = ShortArray(24 * (200 + 20))
    private var filled = 0
    private var windowTrack: RenderedEcho? = null

    fun feed(track: RenderedEcho?, samples: ShortArray, count: Int, vad: com.littlebuddy.SpeechDetector): Boolean {
        // Keep one sample clock across render-track changes, including partial windows.
        var offset = 0
        while (offset < count) {
            if (filled == 0) windowTrack = track
            if (windowTrack !== track) windowTrack = null
            val n = minOf(mic.size - filled, count - offset)
            samples.copyInto(mic, filled, offset, offset + n)
            filled += n
            offset += n
            if (filled == mic.size) {
                val size = windowTrack?.copyRendered(reference) ?: 0
                vad.accept(if (matches(size)) quiet else mic, mic.size)
                filled = 0
            }
        }
        return vad.lastWindowSpeech
    }

    // Recheck the previous acoustic path against every new sample. The head may
    // advance in bursts; a failed prediction falls back to the delay search.
    private var lastLag = -1
    private var lastReflection = 0
    private var lastDirectGain = 0.0
    private var lastReflectedGain = 0.0

    private fun matches(size: Int): Boolean {
        // Fit sparse points first; verify every sample before vetoing a window.
        if (size < 480 || mic.all { it.toInt() in -45..45 }) return false
        // Positions are measured in half source frames (48 kHz common time base).
        val latest = (size - 480) * 2 + 1
        val predicted = latest - lastLag
        if (lastLag >= 0 && predicted >= lastReflection &&
            verified(predicted, lastDirectGain, predicted-lastReflection, lastReflectedGain)) return true
        return search(latest, 0) || search(latest, 1)
    }

    private fun search(latest: Int, phase: Int): Boolean {
        var best = -1
        var strongest = .80
        var directDot = 0.0
        var directPower = 0.0
        var observed = 0.0
        for (i in mic.indices step 17) observed += mic[i].toDouble() * mic[i]
        if (observed == 0.0) return false
        for (start in (latest - 1 + phase) downTo 0 step 2) {
            var dot = 0.0
            var power = 0.0
            for (i in mic.indices step 17) {
                val r = sample(start, i)
                dot += r * mic[i]
                power += r * r
            }
            if (power == 0.0) continue
            val score = dot * dot / (power * observed)
            if (score > strongest) {
                strongest = score
                best = start
                directDot = dot
                directPower = power
            }
        }
        if (best < 0) return false
        if (verified(best, directDot / directPower, best, 0.0)) {
            lastLag = latest - best
            lastReflection = 0
            lastDirectGain = directDot / directPower
            lastReflectedGain = 0.0
            return true
        }

        // A weaker delayed copy models one early reflection. Fit both gains jointly;
        // never relax the per-slice residual limit to accommodate double talk.
        for (delay in 2..minOf(1152, best) step 2) {
            val second = best - delay
            var cross = 0.0
            var dot = 0.0
            var power = 0.0
            for (i in mic.indices step 17) {
                val r = sample(second, i)
                cross += r * sample(best, i)
                dot += r * mic[i]
                power += r * r
            }
            val determinant = directPower * power - cross * cross
            if (determinant <= .01 * directPower * power) continue
            val g1 = (directDot * power - dot * cross) / determinant
            val g2 = (dot * directPower - directDot * cross) / determinant
            if (kotlin.math.abs(g2) > .5 * kotlin.math.abs(g1)) continue
            if (g1 * directDot + g2 * dot < .98 * observed) continue
            if (verified(best, g1, second, g2)) {
                lastLag = latest - best
                lastReflection = delay
                lastDirectGain = g1
                lastReflectedGain = g2
                return true
            }
        }
        return false
    }

    private fun verified(first: Int, g1: Double, second: Int, g2: Double): Boolean {
        var energy = 0.0
        for (i in mic.indices) {
            val residual = mic[i] - g1 * sample(first, i) - g2 * sample(second, i)
            energy += residual * residual
            if (energy > 45.0 * 45 * 80) return false
            if (i % 80 == 79) energy = 0.0
        }
        return true
    }

    private fun sample(start: Int, i: Int): Double {
        val halfFrame = start + i * 3
        val j = halfFrame / 2
        return if (halfFrame % 2 == 0) reference[j].toDouble() else (reference[j] + reference[j + 1]) * .5
    }

    fun clear() { lastLag = -1; windowTrack = null; filled = 0; mic.fill(0); reference.fill(0) }
}
