package com.littlebuddy.v2

/** All coordinates count mono 24kHz PCM frames, never bytes or wall time. */
internal enum class TrackEndReason { NONE, NATURAL, CANCELLED, RECONNECT, FAILURE, CONSTRUCTION_FAILURE }

internal interface TrackPort {
    val head: Long
    fun write(pcm: ShortArray, offset: Int): Int
    fun setVolume(percent: Int): Boolean = false
    fun play()
    fun pause()
    fun mute()
    fun flush()
    fun stop()
    fun ending(reason:TrackEndReason) {}
    fun contentEnded() {}
    fun supply(point:SupplyPoint,written:Long,queueEnd:Long,base:Long,suspended:Boolean) {}
    fun release()
}

internal data class Binding(val epoch: Long, val player: String, val stream: Int)
internal data class AudioPacket(val binding: Binding, val segment: String, val start: Long,
                               val end: Long, val pcm: ShortArray)
internal data class PlaybackAck(val binding: Binding, val segment: String, val head: Long, val completed: Boolean = false)
internal data class StopResult(val stopped: Boolean, val released: Boolean)

/** Production queue/pump; AndroidTrack supplies the actual playback head.
 * Owner is the audio Handler. Cancellation precedes upstream cancellation.
 */
internal class Playback(private val factory: () -> TrackPort, private val now: () -> Long,
                        private val ack: (PlaybackAck) -> Unit) {
    private var releasedBinding: Binding? = null
    private var lastStop: StopResult? = null
    fun nativeProof() = PlayerProof(binding, head, releasedBinding, lastStop)
    private data class Local(val ticket:Long,val pcm:ShortArray,val deadline:Long,
        val head:()->Unit,val finished:()->Unit,val cancelled:()->Unit,val allowed:()->Boolean,var offset:Int=0,var progressed:Boolean=false)
    private var local:Local?=null
    private var naturalCompleted=false
    private var stopping=false
    val localActive get()=local!=null
    val hasPending get() = queue.isNotEmpty() || local!=null

    /** A distinct purpose in the SAME native slot; never a server Binding or ACK. Takes ownership of PCM. */
    fun clarify(ticket:Long,pcm:ShortArray,onHead:()->Unit,onFinished:()->Unit,onCancelled:()->Unit,allowed:()->Boolean={true}) {
        try {
            check(!stopping && !quarantined && binding==null && track==null && local==null)
            require(pcm.size in 240..144000) // mono24k, at most6s; no arbitrary path or duration
        } catch(error:Throwable){pcm.fill(0);throw error} // never stop another purpose on rejected acquisition
        try {
            naturalCompleted=false
            local=Local(ticket,pcm,now()+10000,onHead,onFinished,onCancelled,allowed)
            track=factory(); nativeBase=0;written=0;head=0;started=false;progress=now()
        } catch(error:Throwable) {pcm.fill(0);stop();throw error}
    }
    private fun localAllowed(value:Local):Boolean {
        if(value.allowed())return true
        val proof=stop();check(proof.stopped && proof.released)
        return false
    }
    private fun tickLocal(value:Local) {
        if(!localAllowed(value))return
        check(now()<value.deadline)
        val native=checkNotNull(track)
        val position=native.head
        if(!localAllowed(value))return // permission may change while a native accessor is in flight
        check(now()<value.deadline && position>=head && position<=written)
        head=position
        try{native.supply(SupplyPoint.LOCAL_REFILL,written,value.pcm.size.toLong(),0,false)}catch(_:Throwable){}
        if(position>0 && !value.progressed){value.progressed=true;reportOutput(true);value.head()}
        if(local!==value || track!==native)return // synchronous cancellation wins over this tick
        if(value.offset==value.pcm.size && position==value.pcm.size.toLong()) {
            local=null // revoke before fallible release or callback
            value.pcm.fill(0)
            val proof=stop(TrackEndReason.NATURAL)
            check(proof.stopped && proof.released)
            value.finished();return
        }
        if(value.offset<value.pcm.size) {
            if(!localAllowed(value))return
            val count=native.write(value.pcm,value.offset)
            check(count in 0..value.pcm.size-value.offset)
            value.offset+=count;written+=count
            if(!localAllowed(value))return
            if(count>0 && !started){native.play();started=true}
        }
        check(now()<value.deadline)
    }
    var binding: Binding? = null; private set
    var quarantined = false; private set
    var suspended = false; private set
    private var track: TrackPort? = null
    private val queue = ArrayDeque<AudioPacket>()
    private var nativeBase = 0L
    private var written = 0L
    private var head = 0L
    private var progress = 0L
    private var actualOutput:(Boolean)->Unit={}
    fun observeOutput(observer:(Boolean)->Unit){actualOutput=observer}
    private var audible=false
    private fun reportOutput(value:Boolean){if(audible!=value){audible=value;actualOutput(value)}}
    private var started = false
    private var reported = -1L

    fun bind(value: Binding,initialHead:Long=0) {
        require(initialHead in 0..Int.MAX_VALUE.toLong())
        check(!stopping && !quarantined && binding == null && track == null && local==null)
        reportOutput(false)
        val native = factory()
        track = native
        binding = value
        naturalCompleted=false
        nativeBase=initialHead; written = initialHead; head = initialHead; reported = -1; started = false; progress = now()
    }

    fun enqueue(packet: AudioPacket): Boolean {
        if (packet.binding != binding || quarantined) { packet.pcm.fill(0); return false }
        require(packet.segment.isNotEmpty() && packet.pcm.isNotEmpty() && packet.pcm.size <= 2400)
        require(packet.start == (queue.lastOrNull()?.end ?: written) &&
                packet.end == packet.start + packet.pcm.size)
        check(queue.sumOf { it.pcm.size } + packet.pcm.size <= 24000 && queue.size < 10)
        queue.addLast(packet)
        return true
    }

    fun tick() {
        val native = track ?: return
        try {
            local?.let { tickLocal(it);return }
            // Reject an expired owner tick before reading a late native head, writing
            // samples or acknowledging anything. The old deadline is authoritative.
            if (queue.isNotEmpty()) check(now() - progress < 60_000)
            val rawPosition=native.head
            check(rawPosition>=0 && rawPosition<=Int.MAX_VALUE.toLong()-nativeBase)
            val position = nativeBase+rawPosition
            if (queue.isNotEmpty()) check(now() - progress < 60_000)
            // A native counter reset/wrap or impossible head invalidates the stream.
            check(position >= head && position <= written)
            if(position>head && !suspended && queue.isNotEmpty())reportOutput(true)
            if (position > head) { head = position; progress = now() }
            // Confirmation and submission are independent cursors. A queued packet
            // remains owned until its REAL native head completes it, even when later
            // packets have already been submitted to the same native FIFO.
            while (true) {
                val packet = queue.firstOrNull() ?: break
                val confirmed = minOf(position, packet.end)
                if (confirmed != reported) {
                    ack(PlaybackAck(packet.binding, packet.segment, confirmed, position >= packet.end))
                    if (track !== native || binding != packet.binding) return
                    reported = confirmed
                }
                if (position < packet.end) break
                queue.removeFirst().pcm.fill(0)
                reported = -1
                if (queue.isEmpty()) reportOutput(false)
                if (track !== native) return
            }
            try{native.supply(SupplyPoint.BEFORE_REFILL,written,queue.lastOrNull()?.end ?: written,nativeBase,suspended)}catch(_:Throwable){}
            if (!suspended) {
                // At most the bounded queue (10 packets) is visited per tick.
                // Stop on zero/partial writes; never spin waiting for native room.
                for (next in queue) {
                    if (written >= next.end) continue
                    val offset = (written - next.start).toInt()
                    check(offset in 0 until next.pcm.size)
                    val count = native.write(next.pcm, offset)
                    check(count in 0..(next.pcm.size - offset))
                    if (track !== native || binding != next.binding) return
                    written += count
                    if (count > 0 && !started) { native.play(); started = true }
                    if (track !== native || binding != next.binding) return
                    if (count < next.pcm.size - offset) break
                }
            }
            try{native.supply(SupplyPoint.AFTER_REFILL,written,queue.lastOrNull()?.end ?: written,nativeBase,suspended)}catch(_:Throwable){}
            // Writes, duplicate ACKs, network pings and pauses never renew this clock.
            if (queue.isNotEmpty()) check(now() - progress < 60_000)
        } catch (failure: Throwable) {
            stop(TrackEndReason.FAILURE)
            throw failure
        }
    }

    fun setVolume(percent: Int) {
        require(percent in 0..100)
        check(!quarantined)
        // This operation never play/resume/unmutes a native track.
        track?.let { check(it.setVolume(percent)) }
    }

    /** Stop physical advancement before comparing the native head with the already sent ACK.
     * Caller MUST run stop() even when this accessor throws or the result is rejected. */
    fun freezeContinuationHead():Long {
        check(binding!=null && local==null && !suspended && !quarantined)
        val native=checkNotNull(track)
        native.mute();native.pause()
        val raw=native.head;check(raw>=0 && raw<=Int.MAX_VALUE.toLong()-nativeBase)
        val actual=nativeBase+raw;check(actual>=head && actual<=written)
        suspended=true
        return actual
    }

    fun suspendOutput() { reportOutput(false); track?.pause(); suspended = true }
    fun resumeConfirmedNoise() { check(suspended); track?.play(); suspended = false }

    /** Classification only; no media stop, ACK, timer renewal or context mutation. */
    fun completed(headEnd:Long) {
        if(binding!=null && local==null && !suspended && queue.isEmpty() && head==written && headEnd==head){naturalCompleted=true;try{track?.contentEnded()}catch(_:Throwable){}}
    }
    fun stop():StopResult=stop(if(naturalCompleted)TrackEndReason.NATURAL else TrackEndReason.CANCELLED)
    fun stop(reason:TrackEndReason): StopResult {
        if(stopping)return StopResult(false,false) // no reentrant acquisition during cleanup/notification
        stopping=true
        val retiredLocal=local
        local=null
        retiredLocal?.pcm?.fill(0)
        val previousBinding=binding
        binding=null
        val native=track
        track=null
        queue.forEach{it.pcm.fill(0)};queue.clear();suspended=false
        try {
            var stopped=!quarantined
            var released=!quarantined
            if(native!=null) {
                stopped=true;released=true
                try{native.ending(reason)}catch(_:Throwable){} // Diagnostics can never skip actual cleanup.
                // No observer executes before all independent native cleanup attempts.
                for(action in listOf<()->Unit>(native::mute,native::pause,native::flush,native::stop)) {
                    try{action()}catch(_:Exception){stopped=false}
                }
                try{native.release()}catch(_:Exception){released=false}
                quarantined=quarantined || !stopped || !released
            }
            val result=StopResult(stopped,released)
            if(native!=null){releasedBinding=previousBinding;lastStop=result}
            try{reportOutput(false)}catch(_:Throwable){}
            try{retiredLocal?.cancelled?.invoke()}catch(_:Throwable){}
            return result
        } finally {stopping=false}
    }
}
