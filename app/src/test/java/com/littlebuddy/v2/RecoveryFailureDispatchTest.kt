package com.littlebuddy.v2
import org.junit.Assert.*
import org.junit.Test
import com.littlebuddy.v2.parent.PinDiagnostic
class RecoveryFailureDispatchTest {
 private class Queue {val jobs=ArrayDeque<()->Unit>();fun post(f:()->Unit){jobs.addLast(f)};fun drain(){while(jobs.isNotEmpty())jobs.removeFirst()()}}
 @Test fun delayedFailureCannotFaultNewRecorder(){
  val ui=Queue();var transport=4L;var capture=8L;var holds=0;var retired=0
  CaptureFailureGate.deliver(4,8,ui::post,{transport},{capture},{true},{holds++},{retired++})
  transport=5;capture=9;ui.drain();assertEquals(0,holds);assertEquals(1,retired)
 }
 @Test fun oldPhysicalTransportIsStillCurrentWhenRecoveryRetainsRecorder(){
  val ui=Queue();val physical=PinDiagnostic.Scope(1,3,8);var applied:PinDiagnostic.Scope?=null
  CaptureFailureGate.deliver(4,8,ui::post,{4},{8},{true},{applied=physical},{fail("current recorder was hidden")})
  ui.drain();assertEquals(3,applied!!.transport);assertEquals(8,applied!!.capture)
 }
 @Test fun grantOrPageChangeWithoutANewRecorderAlsoRetiresCallback(){
  for(change in 0..3){val ui=Queue();var grant=true;var page=true;var foreground=true;var focused=true;var fault=0;var retired=0
   CaptureFailureGate.deliver(4,8,ui::post,{4},{8},{grant && page && foreground && focused},{fault++},{retired++})
   when(change){0->grant=false;1->page=false;2->foreground=false;else->focused=false}
   ui.drain();assertEquals(0,fault);assertEquals(1,retired)
  }
 }
 @Test fun fixedSiteAndCategoryNeverEmitExceptionBody(){
  val rows=mutableListOf<Pair<PinDiagnostic.Stage,PinDiagnostic.Reason>>()
  PinDiagnostic.install{_,_,stage,reason->rows+=stage to reason}
  try{val error=IllegalStateException("NOT_FOR_OUTPUT")
   error.stackTrace=arrayOf(StackTraceElement("com.littlebuddy.v2.RecoveryHandoff","check","ignored",58))
   PinDiagnostic.runtimeError(PinDiagnostic.Stage.CAPTURE_CONSUMER,error)
   assertTrue(rows.contains(PinDiagnostic.Stage.ERROR_SITE to PinDiagnostic.Reason.SITE_HANDOFF))
   assertTrue(rows.contains(PinDiagnostic.Stage.CAPTURE_CONSUMER to PinDiagnostic.Reason.STATE_ERROR))
   assertFalse(rows.toString().contains("NOT_FOR_OUTPUT"))
  }finally{PinDiagnostic.install(null)}
 }
}
