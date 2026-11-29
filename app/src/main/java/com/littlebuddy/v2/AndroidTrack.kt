package com.littlebuddy.v2

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler

internal class AndroidTrack(handler: Handler,
    private val settings: com.littlebuddy.v2.parent.ParentPlaybackSettings = com.littlebuddy.v2.parent.ParentPlaybackSettings(),
    private val phase:((TrackMetric)->Unit)?=null, private val phaseAlive:()->Boolean={true}, private val render: RenderedEcho?=null, routeLost: () -> Unit) : TrackPort {
    private val track: AudioTrack
    private var route: Int? = null
    private var volume=settings.volume
    private var startedPlayback=false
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
    private var supplyQueueEnd=0L
    private var supplyBase=0L
    private var supplySuspended=false
    private var supplyTrace=if(!supplyEnabled())null else TrackSupplySampler(
        {android.os.SystemClock.elapsedRealtime()},{underruns()},{observedHead()}) { metric ->
            try{phase?.invoke(TrackMetric(ClientPhase.TRACK_SUPPLY,(metric.afterBoot-metric.beforeBoot)*1_000_000,metric.valid,
                nativeTrackSerial=serial,supply=metric,writtenFrames=metric.written-metric.base,playedFrames=metric.headAfter,snapshotValid=metric.valid))}catch(_:Throwable){}
        }
    companion object {private val nextSerial=java.util.concurrent.atomic.AtomicLong()}
    private fun underruns():Int=try{track.underrunCount}catch(_:Throwable){-1}
    private fun observedHead():Long=try{track.playbackHeadPosition.toLong() and 0xffffffffL}catch(_:Throwable){-1}
    private fun report(kind:ClientPhase,success:Boolean,duration:Long=-1,releaseUnderruns:Int=-1,releaseHead:Long=-1) {
        if(phase==null)return
        try{phase.invoke(TrackMetric(kind,duration,success,nativeTrackSerial=serial,startUnderruns=startUnderruns,
            afterPlayUnderruns=afterPlayUnderruns,endUnderruns=endUnderruns,releaseUnderruns=releaseUnderruns,
            contentUnderruns=contentUnderruns,contentBootMs=contentBoot,contentHead=contentHead,supply=supplyTrace?.last,
            writtenFrames=written,playedFrames=if(kind==ClientPhase.TRACK_CONTENT_END)contentHead else endHead,headBeforeRelease=releaseHead,endReason=endReason,
            snapshotValid=if(kind==ClientPhase.TRACK_CONTENT_END)contentUnderruns>=0 && contentHead>=0 else if(kind==ClientPhase.TRACK_RELEASE)endUnderruns>=0 && endHead>=0 && releaseUnderruns>=0 && releaseHead>=0 else endUnderruns>=0 && endHead>=0))}catch(_:Throwable){}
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
    override val head get() = (track.playbackHeadPosition.toLong() and 0xffffffffL).also { render?.head(it) }
    override fun write(pcm: ShortArray, offset: Int):Int {
        val diagnostic=if(supplyEnabled())supplyTrace else null
        val before=if(diagnostic!=null)android.os.SystemClock.elapsedRealtime() else -1L
        val count=track.write(pcm,offset,pcm.size-offset,AudioTrack.WRITE_NON_BLOCKING)
        if(count>0)render?.write(pcm,offset,count)
        if(diagnostic!=null)diagnostic.write(count,pcm.size-offset,before,android.os.SystemClock.elapsedRealtime())
        if(phase!=null && count in 1..(pcm.size-offset))written+=count
        return count
    }
    override fun play() {
        if(!supplyEnabled())supplyTrace=null
        val first=phase!=null && !sampledPlay
        if(first){sampledPlay=true;startUnderruns=underruns();supplyTrace?.seed(startUnderruns,written)}
        measured(ClientPhase.TRACK_PLAY) { track.play();if(first)afterPlayUnderruns=underruns() }
        measured(ClientPhase.TRACK_PARAMS) { track.playbackParams = android.media.PlaybackParams().setSpeed(settings.rate / 100f).setPitch(1f) }
        startedPlayback=true
        updateRenderState()
    }
    private inline fun measured(stage:ClientPhase,block:()->Unit) {
        val before=if(phase!=null)System.nanoTime() else 0L;var success=false
        try{block();success=true}finally{
            if(phase!=null)try{phase.invoke(TrackMetric(stage,System.nanoTime()-before,success,nativeTrackSerial=serial,
                startUnderruns=startUnderruns,afterPlayUnderruns=afterPlayUnderruns,writtenFrames=written,playedFrames=observedHead(),
                snapshotValid=startUnderruns>=0 && afterPlayUnderruns>=0))}catch(_:Throwable){}
        }
    }
    private fun updateRenderState() { render?.playing(startedPlayback && !muted && volume>0 && settings.rate==100) }
    override fun pause() { startedPlayback=false; updateRenderState(); track.pause() }
    override fun setVolume(percent: Int): Boolean {
        require(percent in 0..100)
        if (!muted && track.setVolume(percent/100f)!=AudioTrack.SUCCESS) return false
        volume=percent
        updateRenderState()
        return true
    }
    override fun mute() { muted=true; render?.playing(false); check(track.setVolume(0f) == AudioTrack.SUCCESS) }
    override fun flush() { render?.clear(); track.flush() }
    override fun stop() { startedPlayback=false; updateRenderState(); track.stop(); check(track.playState == AudioTrack.PLAYSTATE_STOPPED) }
    private fun supplyEnabled():Boolean=try{phase!=null && phaseAlive()}catch(_:Throwable){false}
    override fun supply(point:SupplyPoint,written:Long,queueEnd:Long,base:Long,suspended:Boolean) {
        if(!supplyEnabled()){supplyTrace=null;return}
        if(supplyTrace==null)return
        supplyQueueEnd=queueEnd;supplyBase=base;supplySuspended=suspended
        if(sampledPlay)supplyTrace?.poll(point,written,queueEnd,base,suspended)
    }
    private fun sampleFinal(point:SupplyPoint) {
        if(!supplyEnabled()){supplyTrace=null;return}
        if(sampledPlay)supplyTrace?.poll(point,supplyBase+written,supplyQueueEnd,supplyBase,supplySuspended,true)
    }
    override fun contentEnded() {
        if(phase==null || contentBoot>=0)return
        sampleFinal(SupplyPoint.CONTENT_CONFIRMED)
        contentUnderruns=underruns();contentHead=observedHead();contentBoot=android.os.SystemClock.elapsedRealtime()
        report(ClientPhase.TRACK_CONTENT_END,true)
    }
    override fun ending(reason:TrackEndReason) {
        if(phase==null || endReason!=TrackEndReason.NONE)return
        if(reason==TrackEndReason.NATURAL)sampleFinal(SupplyPoint.END)
        else if(!supplyEnabled())supplyTrace=null
        endReason=reason;endUnderruns=underruns();endHead=observedHead()
        report(ClientPhase.TRACK_END,true)
    }
    override fun release() {
        render?.clear()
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

/** Only scalar snapshots, sampled at most20Hz; at most4 increment events/native owner.
 * Getter windows are non-atomic: retain both heads and BOOT bounds, never infer audible causality here.
 */
internal class TrackSupplySampler(private val boot:()->Long,private val count:()->Int,
    private val head:()->Long,private val emit:(SupplyMetric)->Unit) {
    var last:SupplyMetric?=null;private set
    private var previousCount=-1
    private var previousBoot=-1L
    private var previousHead=-1L
    private var previousWritten=-1L
    private var previousQueueEnd=-1L
    private var lastPoll=-1L
    private var writeBefore=-1L;private var writeAfter=-1L;private var writeFrames=-1
    private var zeros=0L;private var partials=0L;private var changes=0L;private var rows=0;private var failures=0L
    fun seed(value:Int,written:Long){previousCount=value;previousBoot=-1;previousHead=-1;previousWritten=-1}
    fun write(frames:Int,requested:Int,before:Long,after:Long){
        writeBefore=before;writeAfter=after;writeFrames=frames
        if(frames==0)zeros++;if(frames in 1 until requested)partials++
    }
    fun poll(point:SupplyPoint,written:Long,queueEnd:Long,base:Long,suspended:Boolean,force:Boolean=false) {
        try {
            val before=boot()
            if(!force && lastPoll>=0 && before-lastPoll<50)return
            val first=head();val current=count();val second=head();val after=boot()
            val valid=after>=before && (previousBoot<0 || before>=previousBoot) && (previousHead<0 || first>=previousHead) && previousCount>=0 && current>=previousCount && first>=0 && second>=first &&
                base>=0 && written>=base && second<=written-base && queueEnd>=written
            val delta=if(valid)current-previousCount else 0
            if(!valid)failures++
            changes+=delta.toLong()
            val deliver=delta>0 && rows<4
            if(deliver)rows++
            val metric=SupplyMetric(point,previousBoot,before,after,previousHead,previousWritten,previousQueueEnd,
                first,second,written,queueEnd,base,previousCount,current,delta,valid,suspended,
                writeBefore,writeAfter,writeFrames,zeros,partials,changes,rows,failures)
            last=metric;lastPoll=after;previousCount=current;previousBoot=before;previousHead=first
            previousWritten=written;previousQueueEnd=queueEnd
            if(deliver)try{emit(metric)}catch(_:Throwable){}
        }catch(_:Throwable){failures++} // Diagnostic getters/observers never stop or release a business owner.
    }
}
