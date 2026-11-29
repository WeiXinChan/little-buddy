package com.littlebuddy.v2
import org.junit.Assert.*
import org.junit.Test
import android.media.AudioRecord
import android.content.res.AssetManager
import android.os.Handler
import com.littlebuddy.SherpaWake
import com.littlebuddy.v2.parent.PinDiagnostic
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RetiredCaptureDiagnosticTest {
 @Test fun replacementRecorderFeedsItsOwnDecoderAndOldWorkerStaysStopped(){
  AudioRecord.reset(4)
  SherpaWake.detectAfter=2
  val initialized=AbsoluteWake.initialized
  val owner=Handler()
  for (generation in 1..2) {
   val client=VoiceClient()
   var failures=0
   val capture=Capture(AssetManager(),owner,client,{true},
       diagnosticScope=PinDiagnostic.Scope(1,0,generation.toLong())){failures++}
   try {
    capture.start()
    val until=System.nanoTime()+3_000_000_000L
    while(client.wakes.isEmpty() && System.nanoTime()<until){owner.drain();Thread.sleep(1)}
    assertEquals(1,client.wakes.size)
    assertEquals(initialized+generation,AbsoluteWake.initialized)
    assertEquals(generation,capture.nativeProof.session)
    assertTrue(capture.nativeProof.frames>=640)
    assertEquals(0,failures)
   } finally {capture.close();owner.drain()}
   assertTrue(capture.nativeProof.released)
   assertEquals(0,AudioRecord.active.get())
  }
  assertEquals(1,AudioRecord.maximum.get())
 }
 @Test fun rebuiltRecorderCountsRemainIndependentAfterTenMinutes(){
  var now=1_000_000L
  val rows=mutableListOf<String>()
  PinDiagnostic.inputSummary={rows.add(it)}
  try {
   val first=PinDiagnostic.InputWindow(PinDiagnostic.Scope(1,0,1),6121){now}
   first.decoded(320,true)
   first.read(ShortArray(320){512},320,1,320)
   now+=605_287_000_000L
   val second=PinDiagnostic.InputWindow(PinDiagnostic.Scope(1,0,2),6137){now}
   second.read(shortArrayOf(),0,1,0)
   second.decoded(64,false)
   now+=5_000_000_000L
   second.read(ShortArray(64),64,2,64)
   second.decoded(320,false)
   now+=5_000_000_000L
   second.read(ShortArray(320){512},320,3,384)
   assertEquals(4,rows.size)
   assertTrue(rows[0].contains("kws_frames=320 hits=1") && rows[0].endsWith("session=6121"))
   assertTrue(rows.drop(1).all { it.contains("capture=2 ") && it.endsWith("session=6137") })
   assertTrue(rows[1].contains("rms_band=NO_DATA kws_frames=0 hits=0"))
   assertTrue(rows[2].contains("rms_band=ZERO kws_frames=64 hits=0"))
   assertTrue(rows[3].contains("rms_band=MID kws_frames=384 hits=0"))
  } finally {PinDiagnostic.inputSummary=null}
 }
 @Test fun callerCancelDuringTimestampKeepsTypedOldScopeAndNeverPostsFailureOrPcm(){
  AudioRecord.reset(6);SherpaWake.detectAfter=100
  val owner=Handler();val client=VoiceClient();var uiFailures=0
  val seen=AtomicReference<CaptureClockFailure?>();val emitted=CountDownLatch(1)
  val scope=PinDiagnostic.Scope(3,2,7)
  val capture=Capture(AssetManager(),owner,client,{true},diagnosticScope=scope){uiFailures++}
  CaptureClockDiagnostic.install{error->if(error.reason==CaptureClockReason.TIMESTAMP_STALE){seen.set(error);emitted.countDown()}}
  AudioRecord.onRead={n->if(n==3)AudioRecord.beforeTimestamp={
    AudioRecord.beforeTimestamp={};capture.requestCancel();android.os.SystemClock.manualNow+=113
  }}
  try {
   capture.start();assertTrue(emitted.await(3,TimeUnit.SECONDS))
   capture.close();owner.drain()
   val error=checkNotNull(seen.get());assertEquals(CaptureClockReason.TIMESTAMP_STALE,error.reason)
   assertTrue(error.context!!.cancelled);assertTrue(error.context!!.stopRequested)
   assertEquals(3L,error.context!!.activity);assertEquals(2L,error.context!!.transport);assertEquals(7L,error.context!!.capture)
   assertEquals(CaptureReadStep.POST_READ,error.context!!.step);assertEquals(0,uiFailures)
   assertTrue(client.received.isEmpty());assertTrue(client.wakes.isEmpty());assertEquals(0,AudioRecord.active.get())
  } finally {AudioRecord.beforeTimestamp={};capture.close();owner.drain();CaptureClockDiagnostic.install(null)}
 }
}
