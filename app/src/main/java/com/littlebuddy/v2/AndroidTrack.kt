package com.littlebuddy.v2

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler

internal class AndroidTrack(handler: Handler,
    private val settings: com.littlebuddy.v2.parent.ParentPlaybackSettings = com.littlebuddy.v2.parent.ParentPlaybackSettings(),
    private val phase:((TrackMetric)->Unit)?=null, routeLost: () -> Unit) : TrackPort {
    private val track: AudioTrack
    private var route: Int? = null
    private var muted=false
    private var written=0L
    private var sampledPlay=false
    private var startUnderruns=-1
    private var afterPlayUnderruns=-1
    private var endUnderruns=-1
    private var endHead=-1L
    private var contentUnderruns=-1
    private var contentBoot=-1L
    private var contentHead=-1L
    private var endReason=TrackEndReason.NONE
    private val serial=if(phase!=null)nextSerial.incrementAndGet() else -1L
    companion object {private val nextSerial=java.util.concurrent.atomic.AtomicLong()}
    private fun underruns():Int=try{track.underrunCount}catch(_:Throwable){-1}
    private fun observedHead():Long=try{track.playbackHeadPosition.toLong() and 0xffffffffL}catch(_:Throwable){-1}
    private fun report(kind:ClientPhase,success:Boolean,duration:Long=-1,releaseUnderruns:Int=-1,releaseHead:Long=-1) {
        if(phase==null)return
        try{phase.invoke(TrackMetric(kind,duration,success,nativeTrackSerial=serial,startUnderruns=startUnderruns,
            afterPlayUnderruns=afterPlayUnderruns,endUnderruns=endUnderruns,releaseUnderruns=releaseUnderruns,
            contentUnderruns=contentUnderruns,contentBootMs=contentBoot,contentHead=contentHead,
            writtenFrames=written,playedFrames=endHead,headBeforeRelease=releaseHead,endReason=endReason,
            snapshotValid=if(kind==ClientPhase.TRACK_RELEASE)endUnderruns>=0 && endHead>=0 && releaseUnderruns>=0 && releaseHead>=0 else endUnderruns>=0 && endHead>=0))}catch(_:Throwable){}
    }
    private val listener = AudioRouting.OnRoutingChangedListener { routing ->
        val next = routing.routedDevice?.id
        if (route != null && next != route) routeLost()
        route = next
    }
    init {
        val phaseStart=if(phase!=null)System.nanoTime() else 0L
        val minimum = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO,
                                                   AudioFormat.ENCODING_PCM_16BIT)
        check(minimum in 1..48000)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(minimum, 4800)).build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED)
            check(track.setVolume(settings.volume / 100f) == AudioTrack.SUCCESS)
            if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(240)
            track.addOnRoutingChangedListener(listener, handler)
            if(phase!=null)try {
                phase.invoke(TrackMetric(ClientPhase.TRACK_BUILT,System.nanoTime()-phaseStart,true,minimum,maxOf(minimum,4800),
                    track.bufferSizeInFrames,if(Build.VERSION.SDK_INT>=31)track.startThresholdInFrames else -1,nativeTrackSerial=serial))
            }catch(_:Throwable){}
        } catch (failure: Exception) {
            ending(TrackEndReason.CONSTRUCTION_FAILURE)
            try{release()}catch(cleanup:Exception){failure.addSuppressed(cleanup)}
            throw failure
        }
    }
    override val head get() = track.playbackHeadPosition.toLong() and 0xffffffffL
    override fun write(pcm: ShortArray, offset: Int):Int {
        val count=track.write(pcm,offset,pcm.size-offset,AudioTrack.WRITE_NON_BLOCKING)
        if(phase!=null && count in 1..(pcm.size-offset))written+=count
        return count
    }
    override fun play() {
        val first=phase!=null && !sampledPlay
        if(first){sampledPlay=true;startUnderruns=underruns()}
        measured(ClientPhase.TRACK_PLAY) { track.play();if(first)afterPlayUnderruns=underruns() }
        measured(ClientPhase.TRACK_PARAMS) { track.playbackParams = android.media.PlaybackParams().setSpeed(settings.rate / 100f).setPitch(1f) }
    }
    private inline fun measured(stage:ClientPhase,block:()->Unit) {
        val before=if(phase!=null)System.nanoTime() else 0L;var success=false
        try{block();success=true}finally{
            if(phase!=null)try{phase.invoke(TrackMetric(stage,System.nanoTime()-before,success,nativeTrackSerial=serial,
                startUnderruns=startUnderruns,afterPlayUnderruns=afterPlayUnderruns,writtenFrames=written,playedFrames=observedHead(),
                snapshotValid=startUnderruns>=0 && afterPlayUnderruns>=0))}catch(_:Throwable){}
        }
    }
    override fun pause() = track.pause()
    override fun setVolume(percent: Int): Boolean {
        require(percent in 0..100)
        return muted || track.setVolume(percent/100f)==AudioTrack.SUCCESS
    }
    override fun mute() { muted=true; check(track.setVolume(0f) == AudioTrack.SUCCESS) }
    override fun flush() = track.flush()
    override fun stop() { track.stop(); check(track.playState == AudioTrack.PLAYSTATE_STOPPED) }
    override fun contentEnded() {
        if(phase==null || contentBoot>=0)return
        contentUnderruns=underruns();contentHead=observedHead();contentBoot=android.os.SystemClock.elapsedRealtime()
    }
    override fun ending(reason:TrackEndReason) {
        if(phase==null || endReason!=TrackEndReason.NONE)return
        endReason=reason;endUnderruns=underruns();endHead=observedHead()
        report(ClientPhase.TRACK_END,true)
    }
    override fun release() {
        if(phase!=null && endReason==TrackEndReason.NONE)ending(TrackEndReason.CANCELLED)
        val releaseUnderruns=if(phase!=null)underruns() else -1
        val releaseHead=if(phase!=null)observedHead() else -1L
        var failure:Exception?=null
        try{track.removeOnRoutingChangedListener(listener)}catch(error:Exception){failure=error}
        try{track.release()}catch(error:Exception){if(failure==null)failure=error}
        val released=try{track.state==AudioTrack.STATE_UNINITIALIZED}catch(_:Throwable){false}
        report(ClientPhase.TRACK_RELEASE,released && failure==null,releaseUnderruns=releaseUnderruns,releaseHead=releaseHead)
        failure?.let{throw it};check(released)
    }
}
