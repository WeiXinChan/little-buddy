package com.littlebuddy.v2
import android.media.AudioTrack
import android.os.Handler
import org.junit.Assert.*
import org.junit.Test

/** Actual AndroidTrack with controlled native getters; no handset or audio file. */
class TrackTelemetryTest {
    @Test fun snapshotsRetainStartupAndPreFlushTailEvenWhenCountersResetAtStop(){
        val owner=Handler();val rows=mutableListOf<TrackMetric>()
        try {
            val track=AndroidTrack(owner,phase=rows::add,routeLost={})
            val native=AudioTrack.instances.last();native.underrunValue=1;native.startupUnderruns=1
            native.writeLimit=80;assertEquals(80,track.write(ShortArray(100),0));native.writeLimit=0;assertEquals(0,track.write(ShortArray(20),0))
            native.playbackHeadPosition=0;track.play();native.playbackHeadPosition=70;native.underrunValue=4
            track.ending(TrackEndReason.CANCELLED);track.mute();track.pause();track.flush();track.stop();track.release()
            val start=rows.first{it.phase==ClientPhase.TRACK_PLAY};val end=rows.single{it.phase==ClientPhase.TRACK_END};val release=rows.single{it.phase==ClientPhase.TRACK_RELEASE}
            assertEquals(1,start.startUnderruns);assertEquals(2,start.afterPlayUnderruns)
            assertEquals(4,end.endUnderruns);assertEquals(70,end.playedFrames);assertEquals(80,end.writtenFrames)
            assertEquals(4,release.endUnderruns);assertEquals(0,release.releaseUnderruns);assertEquals(0,release.headBeforeRelease)
            assertEquals(end.nativeTrackSerial,release.nativeTrackSerial);assertEquals(start.nativeTrackSerial,end.nativeTrackSerial)
            assertEquals(TrackEndReason.CANCELLED,release.endReason);assertTrue(release.snapshotValid && release.success)
        } finally {owner.close()}
    }
    @Test fun contentCompletionSeparatesIdleTailUnderruns(){
        val owner=Handler();val rows=mutableListOf<TrackMetric>()
        try{val track=AndroidTrack(owner,phase=rows::add,routeLost={});val native=AudioTrack.instances.last()
            track.write(ShortArray(80),0);track.play();native.playbackHeadPosition=80;native.underrunValue=2
            track.contentEnded();native.underrunValue=7;track.contentEnded();track.ending(TrackEndReason.NATURAL);track.stop();track.release()
            val end=rows.last();assertEquals(2,end.contentUnderruns);assertEquals(80,end.contentHead);assertTrue(end.contentBootMs>=0);assertEquals(7,end.endUnderruns)
        }finally{owner.close()}
    }
    @Test fun diagnosticGetterOrObserverFailureNeverSkipsNativeRelease(){
        val owner=Handler();val rows=mutableListOf<TrackMetric>()
        try {
            val track=AndroidTrack(owner,phase={rows.add(it);error("fixture observer")},routeLost={})
            val native=AudioTrack.instances.last();native.underrunThrows=true
            track.play();track.ending(TrackEndReason.FAILURE);track.stop();track.release()
            assertEquals(0,native.state);val end=rows.last();assertEquals(-1,end.endUnderruns);assertFalse(end.snapshotValid)
        }finally{owner.close()}
    }
    @Test fun listenerRemovalFailureStillCallsReleaseAndReportsUnconfirmedCleanup(){
        val owner=Handler();val rows=mutableListOf<TrackMetric>()
        try {
            val track=AndroidTrack(owner,phase=rows::add,routeLost={});val native=AudioTrack.instances.last();native.removeThrows=true
            track.ending(TrackEndReason.RECONNECT)
            try{track.release();fail()}catch(_:IllegalStateException){}
            assertEquals(0,native.state);assertFalse(rows.last().success);assertEquals(TrackEndReason.RECONNECT,rows.last().endReason)
        }finally{owner.close()}
    }
    @Test fun disabledDiagnosticsDoesNotReadCounters(){
        val owner=Handler()
        try{val track=AndroidTrack(owner,routeLost={});val native=AudioTrack.instances.last();track.play();track.ending(TrackEndReason.NATURAL);track.release();assertEquals(0,native.underrunReads)}finally{owner.close()}
    }
    @Test fun resumedNoiseDoesNotReplaceFirstPlaySnapshot(){
        val owner=Handler();val rows=mutableListOf<TrackMetric>()
        try{val track=AndroidTrack(owner,phase=rows::add,routeLost={});val native=AudioTrack.instances.last();native.underrunValue=1;track.play();native.underrunValue=3;track.pause();track.play();track.ending(TrackEndReason.NATURAL);track.release();assertTrue(rows.filter{it.phase==ClientPhase.TRACK_PLAY}.all{it.startUnderruns==1 && it.afterPlayUnderruns==1})}finally{owner.close()}
    }
}
