package com.littlebuddy.v2

import com.littlebuddy.v2.parent.PinDiagnostic

/** Diagnostic-only, owner-thread, one numeric binding. No identity strings/history or business timers. */
internal enum class ClientPhase { LOCAL_CLARIFY_BEGIN, LOCAL_CLARIFY_HEAD, LOCAL_CLARIFY_END, LOCAL_CLARIFY_CANCEL, INPUT_UNRECOGNIZED, PROBE_SENT, ENDPOINT_RECEIVED, SEAL_SENT, OPEN_RECEIVED, BIND_SENT, BOUND_RECEIVED,
    FIRST_AUDIO_ACCEPTED, FIRST_NATIVE_HEAD_PROGRESS, TRACK_BUILT, TRACK_PLAY, TRACK_PARAMS, TRACK_END, TRACK_RELEASE, TRACK_SUPPLY, TRACK_CONTENT_END }
internal data class ClientPhaseEvent(val scope:PinDiagnostic.Scope,val phase:ClientPhase,val phaseBootMs:Long,
    val epoch:Long,val revision:Long,val wireRevision:Long=-1,val wireSequence:Long=-1,
    val receivedBootMs:Long=-1,val capturedLastSpeechBootMs:Long=-1,val stream:Int=-1,val accepted:Boolean=true,
    val durationNs:Long=-1,val minBufferBytes:Int=-1,val configuredBufferBytes:Int=-1,val actualBufferFrames:Int=-1,val startThresholdFrames:Int=-1,
    val nativeTrackSerial:Long=-1,val startUnderruns:Int=-1,val afterPlayUnderruns:Int=-1,val endUnderruns:Int=-1,val releaseUnderruns:Int=-1,
    val contentUnderruns:Int=-1,val contentBootMs:Long=-1,val contentHead:Long=-1,
    val writtenFrames:Long=-1,val playedFrames:Long=-1,val headBeforeRelease:Long=-1,val endReason:TrackEndReason=TrackEndReason.NONE,val snapshotValid:Boolean=false,val supply:SupplyMetric?=null) {
    fun format(monoMs:Long)="mono_ms=$monoMs stage=CLIENT_PHASE phase=${phase.name} phase_boot_ms=$phaseBootMs captured_last_speech_boot_ms=$capturedLastSpeechBootMs received_boot_ms=$receivedBootMs activity=${scope.activity} transport=${scope.transport} capture=${scope.capture} epoch=$epoch revision=$revision wire_revision=$wireRevision wire_seq=$wireSequence stream=$stream accepted=$accepted duration_ns=$durationNs min_buffer_bytes=$minBufferBytes configured_buffer_bytes=$configuredBufferBytes actual_buffer_frames=$actualBufferFrames start_threshold_frames=$startThresholdFrames native_track=$nativeTrackSerial start_underruns=$startUnderruns after_play_underruns=$afterPlayUnderruns end_underruns=$endUnderruns release_underruns=$releaseUnderruns content_underruns=$contentUnderruns content_boot_ms=$contentBootMs content_head=$contentHead written_frames=$writtenFrames played_frames=$playedFrames head_before_release=$headBeforeRelease end_reason=${endReason.name} snapshot_valid=$snapshotValid" + (supply?.format() ?: "")
}
internal data class TrackMetric(val phase:ClientPhase,val durationNs:Long,val success:Boolean,
    val minBufferBytes:Int=-1,val configuredBufferBytes:Int=-1,val actualBufferFrames:Int=-1,val startThresholdFrames:Int=-1,
    val nativeTrackSerial:Long=-1,val startUnderruns:Int=-1,val afterPlayUnderruns:Int=-1,val endUnderruns:Int=-1,val releaseUnderruns:Int=-1,
    val contentUnderruns:Int=-1,val contentBootMs:Long=-1,val contentHead:Long=-1,
    val writtenFrames:Long=-1,val playedFrames:Long=-1,val headBeforeRelease:Long=-1,val endReason:TrackEndReason=TrackEndReason.NONE,val snapshotValid:Boolean=false,val supply:SupplyMetric?=null)
internal object ClientPhasePort {
    @Volatile private var sink:((ClientPhaseEvent)->Unit)?=null
    fun install(value:((ClientPhaseEvent)->Unit)?){sink=value}
    fun enabled()=sink!=null
    fun emit(value:ClientPhaseEvent){try{sink?.invoke(value)}catch(_:Throwable){}}
}
internal class ClientPhases(private val scope:PinDiagnostic.Scope,private val boot:()->Long) {
    data class Key(val epoch:Long,val revision:Long,val stream:Int)
    var bindingKey:Key?=null;private set
    private var audio=false;private var head=false
    fun clear(){bindingKey=null;audio=false;head=false}
    fun event(phase:ClientPhase,epoch:Long,revision:Long,lastSpeech:Long,wireRevision:Long=-1,
              wireSeq:Long=-1,receivedBoot:Long=-1,accepted:Boolean=true) {
        try {if(!ClientPhasePort.enabled()){clear();return}
            ClientPhasePort.emit(ClientPhaseEvent(scope,phase,boot(),epoch,revision,wireRevision,wireSeq,
                receivedBoot,lastSpeech,bindingKey?.takeIf{it.epoch==epoch && it.revision==revision}?.stream ?: -1,accepted))
        }catch(_:Throwable){} // No diagnostic may fail a conversation.
    }
    fun bound(epoch:Long,revision:Long,stream:Int,lastSpeech:Long,receivedBoot:Long) {
        if(!ClientPhasePort.enabled()){clear();return}
        bindingKey=Key(epoch,revision,stream);audio=false;head=false
        event(ClientPhase.BOUND_RECEIVED,epoch,revision,lastSpeech,revision,receivedBoot=receivedBoot)
    }
    private fun matches(epoch:Long,revision:Long,stream:Int)=bindingKey==Key(epoch,revision,stream)
    fun firstAudio(epoch:Long,revision:Long,stream:Int,lastSpeech:Long,receivedBoot:Long) {
        if(!ClientPhasePort.enabled()){clear();return}
        if(audio || !matches(epoch,revision,stream))return
        audio=true;event(ClientPhase.FIRST_AUDIO_ACCEPTED,epoch,revision,lastSpeech,receivedBoot=receivedBoot)
    }
    fun firstHead(epoch:Long,revision:Long,stream:Int,lastSpeech:Long) {
        if(!ClientPhasePort.enabled()){clear();return}
        if(head || !matches(epoch,revision,stream))return
        head=true;event(ClientPhase.FIRST_NATIVE_HEAD_PROGRESS,epoch,revision,lastSpeech)
    }
    fun track(key:Key,metric:TrackMetric,lastSpeech:Long) {
        if(!ClientPhasePort.enabled()){clear();return}
        if(bindingKey!=key)return
        trackOwned(key,metric,lastSpeech)
    }
    /** Immutable owner key: release telemetry remains attributable after cancellation, never acts on a new binding. */
    fun trackOwned(key:Key,metric:TrackMetric,lastSpeech:Long) {
        try {if(!ClientPhasePort.enabled()){clear();return}
            ClientPhasePort.emit(ClientPhaseEvent(scope,metric.phase,boot(),key.epoch,key.revision,
                capturedLastSpeechBootMs=lastSpeech,stream=key.stream,accepted=metric.success,durationNs=metric.durationNs,
                minBufferBytes=metric.minBufferBytes,configuredBufferBytes=metric.configuredBufferBytes,
                actualBufferFrames=metric.actualBufferFrames,startThresholdFrames=metric.startThresholdFrames,
                nativeTrackSerial=metric.nativeTrackSerial,startUnderruns=metric.startUnderruns,afterPlayUnderruns=metric.afterPlayUnderruns,
                contentUnderruns=metric.contentUnderruns,contentBootMs=metric.contentBootMs,contentHead=metric.contentHead,endUnderruns=metric.endUnderruns,releaseUnderruns=metric.releaseUnderruns,writtenFrames=metric.writtenFrames,
                playedFrames=metric.playedFrames,headBeforeRelease=metric.headBeforeRelease,endReason=metric.endReason,snapshotValid=metric.snapshotValid,supply=metric.supply))
        }catch(_:Throwable){}
    }
}

/** At most four increment rows per native owner; no audio or unbounded history. BOOT timestamps bracket getters. */
internal enum class SupplyPoint { BEFORE_REFILL, AFTER_REFILL, LOCAL_REFILL, CONTENT_CONFIRMED, END }
internal data class SupplyMetric(val point:SupplyPoint,val previousBoot:Long,val beforeBoot:Long,val afterBoot:Long,
    val previousHead:Long,val previousWritten:Long,val previousQueueEnd:Long,
    val headBefore:Long,val headAfter:Long,val written:Long,val queueEnd:Long,val base:Long,
    val previousCount:Int,val count:Int,val delta:Int,val valid:Boolean,val suspended:Boolean,
    val writeBefore:Long,val writeAfter:Long,val writeFrames:Int,val zeroWrites:Long,val partialWrites:Long,
    val changes:Long,val rows:Int,val readFailures:Long) {
    fun format()=" supply_point=${point.name} previous_sample_boot_ms=$previousBoot sample_before_boot_ms=$beforeBoot sample_after_boot_ms=$afterBoot previous_head=$previousHead previous_written=$previousWritten previous_queue_end=$previousQueueEnd sample_head_before=$headBefore sample_head_after=$headAfter sample_written=$written sample_queue_end=$queueEnd sample_native_base=$base sample_pending_frames=${maxOf(0L,queueEnd-written)} previous_underruns=$previousCount sample_underruns=$count underrun_delta=$delta supply_lower_bound_known=${previousBoot>=0 && previousHead>=0} supply_valid=$valid supply_suspended=$suspended last_write_before_boot_ms=$writeBefore last_write_after_boot_ms=$writeAfter last_write_frames=$writeFrames zero_writes=$zeroWrites partial_writes=$partialWrites observed_changes=$changes increment_rows=$rows supply_read_failures=$readFailures"
}
