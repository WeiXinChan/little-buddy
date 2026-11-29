package com.littlebuddy.v2

import com.littlebuddy.SpeechDetector
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class RenderedEchoTest {
    private fun pcm(path: String): ShortArray {
        val file = listOf(File("app/src",path), File("src",path)).first { it.isFile }
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(buffer.remaining()).also { buffer.get(it) }
    }

    @Test fun partialReadsCannotEndAnUtteranceBetweenVadDecisions() {
        val input = pcm("androidTest/assets/wake/command-alone.pcm") + ShortArray(640)
        fun transitions(chunk: Int, track: RenderedEcho?): List<Pair<Int, Boolean>> {
            val window = EchoWindow()
            val detector = SpeechDetector(320, 36.0)
            val changes = mutableListOf<Pair<Int, Boolean>>()
            var previous = false
            var end = chunk
            while (end <= input.size) {
                val speech = window.feed(track, input.copyOfRange(end - chunk, end), chunk, detector)
                if (previous != speech) changes.add(end to speech)
                previous = speech
                end += chunk
            }
            return changes
        }
        val expected = transitions(320, null)
        assertTrue(expected.isNotEmpty())
        assertFalse(expected.last().second)
        assertEquals(expected, transitions(64, null))
        assertEquals(expected, transitions(64, RenderedEcho()))
    }

    @Test fun samePlaybackAndDetectorAcrossAcousticConditions() {
        val far = pcm("v2Debug/assets/v2-local-clarify.pcm")
        val near = pcm("androidTest/assets/wake/command-alone.pcm")
        fun onset(useRef: Boolean, leak: Boolean, talk: Boolean, publishHead: Boolean = true, reflection: Double = 0.0, halfFrame: Boolean = false): Int {
            val track = RenderedEcho()
            val window = EchoWindow()
            val vad = SpeechDetector(320,36.0)
            track.playing(true)
            var first = -1
            repeat(minOf(far.size/480,near.size/320)) { block ->
                track.write(far,block*480,480)
                if (publishHead) track.head((block+1)*480L)
                val mic = ShortArray(320) { i ->
                    val n = block*320+i
                    val phase = n*3 + (if (halfFrame) 1 else 0)
                    val j = phase/2-1440
                    val reflected = if (!leak || j<168) 0.0 else reflection*.4*(if(phase%2==0)far[j-168].toDouble() else .5*(far[j-168]+far[j-167]))
                    val echo = if (!leak || j<0) 0.0 else .4*(if(phase%2==0)far[j].toDouble() else .5*(far[j]+far[j+1]))
                    (echo+reflected+(if(talk)near[n].toInt() else 0)).toInt().coerceIn(-32768,32767).toShort()
                }
                for (part in mic.asList().chunked(64)) {
                    if(window.feed(if(useRef)track else null,part.toShortArray(),part.size,vad) && first<0) first=block
                }
            }
            return first
        }
        val baseline=onset(false,true,false)
        val leak=onset(true,true,false)
        val nearOnly=onset(true,false,true)
        val mixed=onset(true,true,true)
        val writtenOnly=onset(true,true,false,false)
        println("first VAD window (20ms): originalLeak=$baseline candidateLeak=$leak near=$nearOnly mixed=$mixed writtenOnly=$writtenOnly")
        assertTrue(baseline>=0)
        assertEquals(-1,leak)
        assertEquals(-1,onset(true,true,false,halfFrame=true))
        assertEquals(nearOnly,onset(true,true,true,halfFrame=true))
        assertTrue(nearOnly>=0)
        assertTrue(mixed in nearOnly-1..nearOnly+1)
        assertEquals(baseline,writtenOnly)
        assertTrue(onset(false,true,false,reflection=.20)>=0)
        assertEquals(-1,onset(true,true,false,reflection=.20))
        assertEquals(nearOnly,onset(true,true,true,reflection=.20))
    }
}
