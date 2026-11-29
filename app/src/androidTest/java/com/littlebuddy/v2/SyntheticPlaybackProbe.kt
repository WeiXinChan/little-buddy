package com.littlebuddy.v2

import java.security.MessageDigest
import java.util.IdentityHashMap

/** Test sources only. All arrays are deterministic non-voice PCM. No capture/network API. */
internal object SyntheticPlaybackProbe {
    const val TOTAL=24000
    const val BLOCK=960
    val cases=listOf("normal","short_write","reordered_pcm","missing_frames","interior_supply_gap","natural_tail")
    fun reference():ShortArray {
        var x=4217
        return ShortArray(TOTAL) { x=x xor (x shl 13);x=x xor (x ushr 17);x=x xor (x shl 5);((x ushr 16)%12001-6000).toShort() }
    }
    fun digest(a:ShortArray):String {
        val h=MessageDigest.getInstance("SHA-256")
        for(v in a){h.update((v.toInt() and 255).toByte());h.update((v.toInt() ushr 8).toByte())}
        return h.digest().joinToString(""){"%02x".format(it)}
    }
    data class Write(val before:Long,val after:Long,val packet:Int,val offset:Int,val requested:Int,val offered:Int,val accepted:Int,val cumulative:Int,val head:Long,val acceptedSha:String)
    data class Result(val mode:String,val referenceSha:String,val acceptedSha:String,val accepted:Int,val expected:Int,val mismatchFirst:Int?,val mismatchLast:Int?,val zeroWrites:Int,val shortWrites:Int,val head:Long,val ackHead:Long,val contentBoot:Long,val endBoot:Long,val releaseConfirmed:Boolean,val injectedGapMs:Long,val writes:List<Write>) {
        val pcmMatches get()=accepted==expected && referenceSha==acceptedSha
    }
    class RecordingPort(private val native:TrackPort,private val now:()->Long,private val limit:Int):TrackPort by native {
        val packets=IdentityHashMap<ShortArray,Int>();val data=ArrayList<Short>(TOTAL);val writes=ArrayList<Write>()
        var zeros=0;var partials=0
        override fun write(pcm:ShortArray,offset:Int):Int {
            check(writes.size<4096)
            val requested=pcm.size-offset;val offered=minOf(limit,requested)
            // Non-blocking short offer goes through the real AndroidTrack.write on device.
            val window=if(offered<requested)pcm.copyOfRange(0,offset+offered)else pcm
            val before=now();val n=native.write(window,offset);val after=now()
            check(n in 0..offered);check(data.size+n<=TOTAL)
            repeat(n){data.add(window[offset+it])};val acceptedSha=digest(window.copyOfRange(offset,offset+n));if(window!==pcm)window.fill(0)
            if(n==0)zeros++ else if(n<requested)partials++
            writes.add(Write(before,after,checkNotNull(packets[pcm]),offset,requested,offered,n,data.size,native.head,acceptedSha))
            return n
        }
    }
    fun run(mode:String,now:()->Long,step:()->Unit,factory:()->TrackPort,recording:(RecordingPort)->Unit={}):Result {
        require(mode in cases)
        val ref=reference();val payload=when(mode){
            "missing_frames" -> ref.copyOfRange(0,9600)+ref.copyOfRange(10080,ref.size)
            "reordered_pcm" -> ref.copyOf().also {ref.copyInto(it,9600,10560,11520);ref.copyInto(it,10560,9600,10560)}
            else -> ref.copyOf()
        }
        var ackHead=0L;var acknowledged=0;var cursor=0;var packet=0
        val binding=Binding(1,"dedicated-synthetic-no-network",1)
        val recorder=RecordingPort(factory(),now,if(mode=="short_write")120 else Int.MAX_VALUE)
        recording(recorder)
        val player=Playback({recorder},now){a->ackHead=maxOf(ackHead,a.head);if(a.completed)acknowledged++}
        val started=now();var holdStart=-1L;var holdEnd=-1L;var holdResumed=-1L;var content=-1L;var lastHead=0L;var clean=false
        try {
            player.bind(binding)
            while(ackHead<payload.size || cursor<payload.size) {
                check(now()-started<15000){"SYNTHETIC_PROBE_DEADLINE"}
                if(mode=="interior_supply_gap" && packet>=10 && holdStart<0){holdStart=now();holdEnd=holdStart+300}
                if(holdStart<0 || now()>=holdEnd) {
                    if(holdStart>=0 && holdResumed<0)holdResumed=now()
                    val cap=if(mode=="interior_supply_gap")2 else 8
                    while(cursor<payload.size && packet-acknowledged<cap) {
                        // Stop exactly at the injection boundary; do not pre-submit the hold region.
                        if(mode=="interior_supply_gap" && packet==10 && holdStart<0)break
                        val count=minOf(BLOCK,payload.size-cursor);val chunk=payload.copyOfRange(cursor,cursor+count)
                        recorder.packets[chunk]=packet
                        check(player.enqueue(AudioPacket(binding,"synthetic-$packet",cursor.toLong(),(cursor+count).toLong(),chunk)))
                        cursor+=count;packet++
                    }
                }
                player.tick();lastHead=recorder.head;step()
            }
            player.tick();lastHead=recorder.head;player.completed(payload.size.toLong());content=now()
            if(mode=="natural_tail")while(now()-content<250){check(now()-started<15000);player.tick();step()}
            val stop=player.stop();clean=stop.stopped && stop.released
            val actual=recorder.data.toShortArray();val differences=(0 until minOf(ref.size,actual.size)).filter{ref[it]!=actual[it]}
            val first=differences.firstOrNull() ?: if(ref.size!=actual.size)minOf(ref.size,actual.size) else null
            val last=differences.lastOrNull()?.plus(1) ?: if(ref.size!=actual.size)maxOf(ref.size,actual.size) else null
            return Result(mode,digest(ref),digest(actual),actual.size,ref.size,first,last,recorder.zeros,recorder.partials,lastHead,ackHead,content,now(),clean,if(holdResumed>=0)holdResumed-holdStart else 0,recorder.writes.toList())
        } finally {if(!clean)player.stop();payload.fill(0);ref.fill(0);recorder.data.fill(0)}
    }
}
