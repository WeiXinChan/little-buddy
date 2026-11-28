package com.littlebuddy.v2
import android.media.AudioTrack
import android.os.Handler
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test

/** Real production Playback + AndroidTrack; virtual device consumes 24kHz PCM, bounded native FIFO. */
class SupplyControlsTest {
 private data class Result(val rows:List<TrackMetric>,val firstHead:Long,val total:Long,val stopped:Long,val emptyMs:Int,val interiorEmptyMs:Int)
 private fun run(arrivals:List<Int>,prefill:Int=1,replyDelay:Int=100,cancelAt:Int?=null,limit:Int=Int.MAX_VALUE,releaseDelay:Int=0):Result {
  val owner=Handler();val rows=mutableListOf<TrackMetric>();var now=0L;var first=-1L;var completeAt:Long?=null
  val binding=Binding(1,"controlled",1);var stopped=-1L;var confirmed=false;var stopAt=Long.MAX_VALUE
  val player=Playback({AndroidTrack(owner,phase=rows::add,routeLost={})},{now}) {ack->
   if(ack.head>0 && first<0)first=now
   if(ack.completed && ack.head==arrivals.size*2400L && completeAt==null)completeAt=now+replyDelay
  }
  SystemClock.now=0;player.bind(binding);val native=AudioTrack.instances.last();native.writeLimit=limit;native.expectedTotal=arrivals.size*2400
  val arrays=mutableListOf<ShortArray>();var admitted=0;var pumping=false
  try {
   for(t in 0..(2200+releaseDelay) step 10){
    now=t.toLong();SystemClock.now=now
    if(t>0)native.advance(10)
    while(admitted<arrivals.size && arrivals[admitted]<=t){
     val raw=ShortArray(2400){7};arrays.add(raw);player.enqueue(AudioPacket(binding,"fixed",admitted*2400L,(admitted+1)*2400L,raw));admitted++
    }
    if(cancelAt!=null && t>=cancelAt){player.suspendOutput();val proof=player.stop();assertTrue(proof.stopped && proof.released);stopped=now;break}
    if(admitted>=prefill)pumping=true
    if(pumping)player.tick()
    if(!confirmed && completeAt?.let{now>=it}==true){player.completed(arrivals.size*2400L);confirmed=true;stopAt=now+releaseDelay}
    if(confirmed && now>=stopAt){player.stop();stopped=now;break}
   }
   assertEquals(0,native.state);assertTrue(arrays.all{a->a.all{it==0.toShort()}})
   return Result(rows,first,native.playbackHeadPosition.toLong(),stopped,native.emptyMs,native.interiorEmptyMs)
  }finally{player.stop();owner.close()}
 }
 @Test fun sameContentCounterCanMeanNaturalTailOrInteriorGap(){
  val natural=run(listOf(0,100,200,300,400),replyDelay=100)
  val gap=run(listOf(0,100,472,572,672),replyDelay=0)
  val a=natural.rows.single{it.phase==ClientPhase.TRACK_CONTENT_END};val b=gap.rows.single{it.phase==ClientPhase.TRACK_CONTENT_END}
  assertEquals(1,a.contentUnderruns);assertEquals(1,b.contentUnderruns)
  assertEquals(12000,a.contentHead);assertEquals(12000,b.contentHead)
  val naturalChanges=natural.rows.filter{it.phase==ClientPhase.TRACK_SUPPLY}.map{it.supply!!}
  val gapChanges=gap.rows.filter{it.phase==ClientPhase.TRACK_SUPPLY}.map{it.supply!!}
  assertTrue(naturalChanges.all{it.headBefore==12000L && it.headAfter==12000L})
  assertTrue(gapChanges.any{it.headAfter<12000 && it.delta>0 && it.valid})
  println("SUPPLY_CONTROL same_counter=1 natural_interior=0 gap_interior=1")
 }
 @Test fun retainedNaturalTrackReproducesZeroOneOneWithoutAnInteriorGap(){
  val tail=run(listOf(0,100,200,300,400),replyDelay=100,releaseDelay=60000)
  val gap=run(listOf(0,100,472,572,672),replyDelay=0,releaseDelay=60000)
  assertEquals(0,tail.rows.first{it.phase==ClientPhase.TRACK_PLAY}.startUnderruns)
  assertEquals(1,tail.rows.single{it.phase==ClientPhase.TRACK_CONTENT_END}.contentUnderruns)
  assertEquals(1,tail.rows.last().endUnderruns);assertEquals(0,tail.interiorEmptyMs)
  assertEquals(1,gap.rows.single{it.phase==ClientPhase.TRACK_CONTENT_END}.contentUnderruns)
  assertEquals(2,gap.rows.last().endUnderruns);assertTrue(gap.interiorEmptyMs>0)
  println("SUPPLY_RETAINED_CONTROL held_ms=60000 tail_start_content_end=0,1,1 gap_start_content_end=0,1,2")
 }
 @Test fun prebufferTradeoffIsMeasuredNotAppliedToProduction(){
  val arrivals=listOf(0,100,472,572,672)
  val normal=run(arrivals,replyDelay=100);val two=run(arrivals,2,100);val four=run(arrivals,4,100)
  fun interior(r:Result)=r.rows.count{it.phase==ClientPhase.TRACK_SUPPLY && it.supply!!.headAfter<12000}
  assertTrue(interior(normal)>0 && interior(two)>0);assertEquals(0,interior(four));assertEquals(0,four.interiorEmptyMs)
  assertTrue(four.firstHead-normal.firstHead>=570)
  val cancelled=run(arrivals,4,100,cancelAt=600);assertEquals(600,cancelled.stopped);assertTrue(cancelled.total<12000)
  assertEquals(TrackEndReason.CANCELLED,cancelled.rows.last().endReason)
  println("SUPPLY_TRADEOFF first_head_ms=${normal.firstHead},${two.firstHead},${four.firstHead} empty_ms=${normal.emptyMs},${two.emptyMs},${four.emptyMs} interior_empty_ms=${normal.interiorEmptyMs},${two.interiorEmptyMs},${four.interiorEmptyMs} interrupt_release_ms=${cancelled.stopped-600}")
 }
 @Test fun partialWritesAreObservedWithoutFakingCompletion(){
  val r=run(listOf(0,100),replyDelay=100,limit=120)
  assertEquals(4800,r.total);assertTrue(r.rows.last().supply!!.partialWrites>0)
  assertEquals(TrackEndReason.NATURAL,r.rows.last().endReason)
 }
 @Test fun failedObserverCannotPreventPhysicalCleanup(){
  val owner=Handler();try{
   SystemClock.now=0;val track=AndroidTrack(owner,phase={error("controlled observer")},routeLost={})
   track.write(ShortArray(2400),0);track.play();val n=AudioTrack.instances.last();n.advance(200);SystemClock.now=200
   track.supply(SupplyPoint.BEFORE_REFILL,2400,4800,0,false);track.ending(TrackEndReason.CANCELLED);track.stop();track.release();assertEquals(0,n.state)
  }finally{owner.close()}
 }
 @Test fun cancellationAddsNoForcedSupplyQueriesAndStaleLeaseCannotSampleNewOwner(){
  val owner=Handler();val rows=mutableListOf<TrackMetric>();val slot=OutputSlot()
  try{SystemClock.now=0
   val old=slot.acquire(OutputSlot.Purpose.NORMAL,{AndroidTrack(owner,phase=rows::add,routeLost=it)},{})
   old.write(ShortArray(2400),0);old.play();val first=AudioTrack.instances.last();val before=first.underrunReads
   old.ending(TrackEndReason.CANCELLED);assertEquals(before+1,first.underrunReads)
   old.stop();old.release();assertTrue(slot.idle)
   val next=slot.acquire(OutputSlot.Purpose.NORMAL,{AndroidTrack(owner,phase=rows::add,routeLost=it)},{})
   val second=AudioTrack.instances.last();val events=rows.size
   old.supply(SupplyPoint.BEFORE_REFILL,2400,4800,0,false)
   assertEquals(events,rows.size);assertEquals(0,second.underrunReads)
   next.stop();next.release();assertTrue(slot.idle)
  }finally{owner.close()}
 }
 @Test fun expiredDiagnosticSinkDropsSamplerState(){
  val owner=Handler();val rows=mutableListOf<TrackMetric>();var alive=true
  try{SystemClock.now=0;val track=AndroidTrack(owner,phase=rows::add,phaseAlive={alive},routeLost={})
   track.write(ShortArray(2400),0);track.play();track.supply(SupplyPoint.AFTER_REFILL,2400,2400,0,false)
   alive=false;val n=AudioTrack.instances.last();n.advance(200);SystemClock.now=200
   track.supply(SupplyPoint.BEFORE_REFILL,2400,4800,0,false);track.ending(TrackEndReason.CANCELLED);track.stop();track.release()
   assertTrue(rows.none{it.phase==ClientPhase.TRACK_SUPPLY});assertNull(rows.last().supply)
  }finally{owner.close()}
 }
}
