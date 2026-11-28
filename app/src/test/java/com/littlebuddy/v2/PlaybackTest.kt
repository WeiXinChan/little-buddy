package com.littlebuddy.v2

import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private class Native : TrackPort {
        var position = 0L
        var writes = 0
        var failStop = false
        var failRelease = false
        val calls = mutableListOf<String>()
        val endings=mutableListOf<TrackEndReason>()
        override fun ending(reason:TrackEndReason){endings.add(reason)}
        override val head get() = position
        override fun write(pcm: ShortArray, offset: Int): Int { writes += pcm.size-offset; return pcm.size-offset }
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun mute() { calls += "mute" }
        override fun flush() { calls += "flush" }
        override fun stop() { calls += "stop"; if (failStop) error("stop") }
        override fun release() { calls += "release"; if (failRelease) error("release") }
    }
    private val binding = Binding(1, "native", 3)
    private fun packet(b: Binding = binding) = AudioPacket(b, "s", 0, 100, ShortArray(100) { 5 })

    @Test fun writesDoNotCommitFactsAndActualHeadDoes() {
        val native = Native(); val acks = mutableListOf<PlaybackAck>()
        val player = Playback({ native }, { 0L }, acks::add)
        player.bind(binding); player.enqueue(packet()); player.tick()
        assertEquals(0L, acks.last().head)
        native.position = 50; player.tick()
        assertEquals(50L, acks.last().head)
        native.position = 100; player.tick()
        assertEquals(100L, acks.last().head)
    }
    @Test fun localStopOrderAndLatePackets() {
        val native = Native()
        val player = Playback({ native }, { 0L }, {})
        player.bind(binding); player.enqueue(packet()); player.tick()
        native.calls.clear()
        assertEquals(StopResult(true, true), player.stop())
        assertEquals(listOf("mute", "pause", "flush", "stop", "release"), native.calls)
        assertNull(player.binding)
        val old = packet(); assertFalse(player.enqueue(old)); assertTrue(old.pcm.all { it == 0.toShort() })
    }
    @Test fun stopAndReleaseFailuresQuarantineWithoutSkippingRelease() {
        for (stop in listOf(true, false)) {
            val native = Native().apply { failStop = stop; failRelease = !stop }
            val player = Playback({ native }, { 0L }, {})
            player.bind(binding)
            assertNotEquals(StopResult(true, true), player.stop())
            assertTrue(player.quarantined); assertTrue(native.calls.contains("release"))
            try { player.bind(binding.copy(epoch=2)); fail() } catch (_: IllegalStateException) {}
        }
    }
    @Test fun unchangedHeadAndWritesCannotPostponeStallRelease() {
        val native = Native(); var now = 0L
        val player = Playback({ native }, { now }, {})
        player.bind(binding); player.enqueue(packet()); player.tick()
        now = 59_999; player.tick()
        now = 60_000
        try { player.tick(); fail() } catch (_: IllegalStateException) {}
        assertNull(player.binding); assertTrue(native.calls.contains("release"))
    }
    @Test fun realPartialProgressRenewsClock() {
        val native = Native(); var now = 0L
        val player = Playback({ native }, { now }, {})
        player.bind(binding); player.enqueue(packet()); player.tick()
        now = 50_000; native.position = 20; player.tick()
        now = 60_000; player.tick(); assertEquals(binding, player.binding)
    }
    @Test fun resetHeadCannotReveal() {
        val native = Native(); val acks = mutableListOf<PlaybackAck>()
        val player = Playback({ native }, { 0L }, acks::add)
        player.bind(binding); player.enqueue(packet()); player.tick()
        native.position = 50; player.tick()
        native.position = 0
        try { player.tick(); fail() } catch (_: IllegalStateException) {}
        assertEquals(50L, acks.last().head); assertNull(player.binding)
    }
    @Test fun suspiciousSoundPausesAndOnlyConfirmedNoiseResumes() {
        val calls = mutableListOf<String>()
        val endings=mutableListOf<TrackEndReason>()
        override fun ending(reason:TrackEndReason){endings.add(reason)}
        val turns = Turns(object : TurnActions {
            override fun suspendOutput() { calls += "pause" }
            override fun stopLocallyAndRevoke() { calls += "stop" }
            override fun resumeConfirmedNoise() { calls += "resume" }
            override fun listen() { calls += "listen" }
            override fun clarify() { calls += "clarify" }
        })
        turns.voiceCandidate(); turns.decide(Meaning.UNKNOWN)
        assertEquals(listOf("pause", "listen", "clarify"), calls)
        calls.clear(); turns.voiceCandidate(); turns.decide(Meaning.STOP)
        assertEquals(listOf("pause", "listen", "stop", "listen"), calls)
        calls.clear(); turns.voiceCandidate(); turns.decide(Meaning.CONFIRMED_NOISE)
        assertEquals(listOf("pause", "listen", "resume"), calls)
    }
    @Test fun resumedHeadOffsetsOnlyRealNativeProgressAndNormalBindResetsBase() {
        val native=Native();val acks=mutableListOf<PlaybackAck>();val player=Playback({native},{0},acks::add)
        player.bind(binding,720);val tail=AudioPacket(binding,"tail",720,960,ShortArray(240){2});player.enqueue(tail);player.tick()
        assertEquals(720L,acks.last().head);assertFalse(acks.last().completed)
        native.position=100;player.tick();assertEquals(820L,acks.last().head)
        native.position=240;player.tick();assertEquals(960L,acks.last().head);assertTrue(acks.last().completed)
        assertTrue(tail.pcm.all{it==0.toShort()});player.completed(960);player.stop();assertEquals(TrackEndReason.NATURAL,native.endings.last())
        native.position=0;player.bind(binding.copy(epoch=2));player.enqueue(packet(binding.copy(epoch=2)));player.tick()
        assertEquals(0L,acks.last().head);player.stop()
    }
    @Test fun freezeDistinguishesUnacknowledgedPhysicalProgressAndAlwaysCleansTail() {
        val native=Native();val player=Playback({native},{0},{})
        player.bind(binding);val data=packet();player.enqueue(data);player.tick();native.position=20;player.tick()
        native.position=30;assertEquals(30L,player.freezeContinuationHead());assertEquals(20L,player.nativeProof().observedHead)
        player.stop(TrackEndReason.RECONNECT);assertTrue(data.pcm.all{it==0.toShort()});assertEquals(TrackEndReason.RECONNECT,native.endings.last())
    }
    @Test fun prematureReplyEndCannotLabelAnInterruptedTrackNatural() {
        val native=Native();val player=Playback({native},{0},{})
        player.bind(binding);player.enqueue(packet());player.tick();player.completed(100);player.stop()
        assertEquals(TrackEndReason.CANCELLED,native.endings.single())
    }

}
