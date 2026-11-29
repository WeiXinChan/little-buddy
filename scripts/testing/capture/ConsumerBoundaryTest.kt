package com.littlebuddy.v2
import org.junit.Assert.*
import org.junit.Test
import android.media.AudioRecord
import android.os.Handler
import android.content.res.AssetManager
import com.littlebuddy.SherpaWake
import com.littlebuddy.v2.parent.PinDiagnostic
class ConsumerBoundaryTest {
 private fun run(cumulative:Boolean,recovery:Boolean,retire:Boolean=false,interrupt:Boolean=false,permissionError:Boolean=false){
  val positive=if(cumulative)24414 else 5
  val totalCalls=if(cumulative)26577L else 6L
  AudioRecord.reset(positive);AudioRecord.maxReturn=if(cumulative)160 else 320;AudioRecord.silent=true
  SherpaWake.detectAfter=1;AbsoluteWake.initializeHook={};AbsoluteWake.rearmHook={}
  val owner=Handler();val client=VoiceClient();client.inputSerial=6
  var revoked=false;var permissionChecks=0;var permissionThrown=false;var failures=0;var handoff:RecoveryHandoff?=null
  val events=java.util.concurrent.CopyOnWriteArrayList<PinDiagnostic.RuntimeEvent>()
  PinDiagnostic.installRuntime{events+=it}
  val custom=object:CaptureSessionPort {
   override val idleSerial=0L;override val inputSerial get()=if(revoked)0L else 6L
   override fun wake(boundary:WakeBoundary){}
   override fun frame(pcm:ShortArray,speech:Boolean,capturedAt:Long){pcm.fill(0)}
   override fun quiet(){}
   override fun check(){if(revoked)error("controlled consumer rejection")}
  }
  val port=if(recovery)RecoveryHandoff(android.os.SystemClock::elapsedRealtime,{owner.post(it)},{true},
    {handoff!!.ready(client)},{},{},{}) .also{handoff=it} else custom
  AudioRecord.onReturn={_,calls->if(calls==totalCalls){revoked=true;handoff?.cancel();if(interrupt)Thread.currentThread().interrupt()}}
  val cap=Capture(AssetManager(),owner,port,{
   if(permissionError && revoked && !permissionThrown && Thread.currentThread().name=="v2-capture"){permissionChecks++;if(permissionChecks==2){permissionThrown=true;error("controlled permission check")}}
   !retire || !revoked
  },diagnosticScope=PinDiagnostic.Scope(1,3,8),
    currentScope={PinDiagnostic.Scope(1,4,if(retire)9 else 8)}){failures++}
  cap.start()
  try{
   val end=System.nanoTime()+25_000_000_000
   while(System.nanoTime()<end && events.none{it.stage==PinDiagnostic.RuntimeStage.WORKER_JOINED}){owner.drain();Thread.sleep(1)}
   owner.drain();assertTrue(cap.nativeProof.released);assertTrue(ProcessRecorders.released())
   if(retire){
    assertEquals(0,failures);assertFalse(cap.terminalFailureObserved)
    AudioRecord.reset(5);val nextClient=VoiceClient();var nextFailures=0
    val next=Capture(AssetManager(),owner,nextClient,{true},diagnosticScope=PinDiagnostic.Scope(1,4,9)){nextFailures++}
    try{next.start();val until=System.nanoTime()+2_000_000_000
     while(next.nativeProof.frames<1600 && System.nanoTime()<until){owner.drain();Thread.sleep(1)}
     owner.drain();assertEquals(1600,next.nativeProof.frames);assertEquals(0,nextFailures);assertEquals(1,AudioRecord.maximum.get())
    }finally{next.close();owner.drain()}
    assertTrue(ProcessRecorders.released());return
   }
   val e=events.single{it.stage==PinDiagnostic.RuntimeStage.CAPTURE_FAILURE}
   println("CONSUMER_BOUNDARY cumulative=$cumulative recovery=$recovery stage=${e.captureStage} step=${e.readStep} native=${e.nativeReturnedSamples} calls=${e.nativeReadCalls} port=${e.capturePort} state=${e.consumerState} reason=${e.consumerReason} sealed=${e.sealedSerial} input=${e.inputSerial}")
   assertEquals(if(interrupt)PinDiagnostic.Stage.CAPTURE_READ else PinDiagnostic.Stage.CAPTURE_CONSUMER,e.captureStage);assertEquals(if(interrupt)CaptureReadStep.ZERO_READ_WAIT else if(permissionError)CaptureReadStep.PERMISSION_CHECK else CaptureReadStep.CONSUMER_CHECK,e.readStep)
   if(interrupt)assertEquals(PinDiagnostic.Reason.THREAD_INTERRUPTED,e.errorKind)
   assertNull(e.clockReason);assertNull(cap.lastClockFailure);assertTrue(cap.terminalFailureObserved)
   assertEquals(0,e.lastReadCount);assertEquals(totalCalls,e.nativeReadCalls)
   assertEquals(positive*(if(cumulative)160L else 320L),e.nativeReturnedSamples)
   assertEquals(e.nativeReturnedSamples,e.ledgerReads);assertEquals(6,e.sealedSerial);assertEquals(0,e.inputSerial)
   assertEquals(4,e.currentTransport);assertEquals(8,e.currentCapture)
   if(recovery){assertEquals(PinDiagnostic.CapturePortKind.RECOVERY,e.capturePort);assertEquals(PinDiagnostic.ConsumerState.CANCELLED,e.consumerState);assertEquals(PinDiagnostic.ConsumerReason.CANCELLED,e.consumerReason)}
  }finally{cap.close();owner.drain();PinDiagnostic.installRuntime(null);assertTrue(ProcessRecorders.released())}
 }
 @Test fun ownerFrameFailureIsIdentifiedBeforeNativeCleanup(){
  AudioRecord.reset(12);SherpaWake.detectAfter=1
  val owner=Handler();val scope=PinDiagnostic.Scope(1,0,1)
  val events=java.util.concurrent.CopyOnWriteArrayList<PinDiagnostic.RuntimeEvent>()
  val port=object:CaptureSessionPort {
   override val idleSerial=0L;override val inputSerial=0L
   override fun wake(boundary:WakeBoundary){}
   override fun quiet(){}
   override fun frame(pcm:ShortArray,speech:Boolean,capturedAt:Long){error("test consumer")}
  }
  PinDiagnostic.installRuntime{events+=it}
  val cap=Capture(AssetManager(),owner,port,{true},diagnosticScope=scope){}
  try {
   cap.start()
   val deadline=System.nanoTime()+2_000_000_000
   while(System.nanoTime()<deadline && events.none{it.stage==PinDiagnostic.RuntimeStage.WORKER_JOINED}){owner.drain();Thread.sleep(1)}
   val failure=events.indexOfFirst{it.scope==scope && it.capturePredicate==CapturePredicate.UPLOAD_CONSUMER}
   assertTrue("scoped owner failure",failure>=0)
   assertTrue(events.indexOfFirst{it.stage==PinDiagnostic.RuntimeStage.CAPTURE_RELEASE}>failure)
   assertTrue(cap.nativeProof.released);assertTrue(cap.terminalFailureObserved)
  } finally {cap.close();owner.drain();PinDiagnostic.installRuntime(null)}
 }
 @Test fun whilePermissionErrorCannotBorrowPreviousReadLabel()=run(false,false,permissionError=true)
 @Test fun zeroReadSleepInterruptionIsNotAClockFailure()=run(false,false,interrupt=true)
 @Test fun zeroReadThenConsumerErrorCannotBorrowClockLabel()=run(false,false)
 @Test fun exactDeviceCumulativeCountsAcrossRecoveryPortRetirement()=run(true,true)
 @Test fun retiredConsumerCannotFaultNextCaptureScope()=run(false,true,true)
}
