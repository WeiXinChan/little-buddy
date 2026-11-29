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

    @Test fun samePlaybackAndDetectorAcrossAcousticConditions() {
        val far = pcm("v2Debug/assets/v2-local-clarify.pcm")
        val near = pcm("androidTest/assets/wake/command-alone.pcm")
        fun onset(useRef: Boolean, leak: Boolean, talk: Boolean, publishHead: Boolean = true): Int {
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
                    val j = n*3/2-1440
                    val echo = if (!leak || j<0) 0.0 else .4*(if(n%2==0)far[j].toDouble() else .5*(far[j]+far[j+1]))
                    (echo+(if(talk)near[n].toInt() else 0)).toInt().coerceIn(-32768,32767).toShort()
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
        assertTrue(nearOnly>=0)
        assertTrue(mixed in nearOnly-1..nearOnly+1)
        assertEquals(baseline,writtenOnly)
    }
}
