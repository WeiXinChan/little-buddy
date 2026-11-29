package com.littlebuddy.v2

/** Per native track. Only accepted output strictly behind an observed playback head is eligible. */
internal class RenderedEcho {
    private val ring = ShortArray(16384)
    private var written = 0L
    private var rendered = 0L
    private var headNs = 0L
    private var playing = false

    @Synchronized fun write(samples: ShortArray, offset: Int, count: Int) {
        repeat(count) { ring[(written++.toInt() and (ring.size - 1))] = samples[offset + it] }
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
 * Model a delayed scalar copy of 24kHz unity-speed output sampled at 16kHz.
 * An unmodelled path or speech-level residual keeps the original VAD input.
 */
internal class EchoWindow {
    private val mic = ShortArray(320)
    private val quiet = ShortArray(320)
    private val reference = ShortArray(3360)
    private var filled = 0
    private var windowTrack: RenderedEcho? = null

    fun feed(track: RenderedEcho?, samples: ShortArray, count: Int, vad: com.littlebuddy.SpeechDetector): Boolean {
        var speech = false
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
                speech = vad.detectedSpeechInRead
                filled = 0
            }
        }
        return speech
    }

    private fun matches(size: Int): Boolean {
        // Fit sparse points first; verify every sample before vetoing a window.
        if (size < 480 || mic.all { it.toInt() in -45..45 }) return false
        for (start in size - 480 downTo 0) {
            var dot = 0.0
            var power = 0.0
            var observed = 0.0
            for (i in mic.indices step 17) {
                val r = sample(start, i)
                dot += r * mic[i]
                power += r * r
                observed += mic[i].toDouble() * mic[i]
            }
            if (power == 0.0 || observed == 0.0 || dot * dot < .98 * power * observed) continue
            val gain = dot / power
            var error = 0.0
            for (i in mic.indices) {
                val residual = mic[i] - gain * sample(start, i)
                error += residual * residual
                if (error > 45.0 * 45 * mic.size) break
            }
            if (error <= 45.0 * 45 * mic.size) return true
        }
        return false
    }

    private fun sample(start: Int, i: Int): Double {
        val j = start + i * 3 / 2
        return if (i % 2 == 0) reference[j].toDouble() else (reference[j] + reference[j + 1]) * .5
    }

    fun clear() { windowTrack = null; filled = 0; mic.fill(0); reference.fill(0) }
}
