package com.littlebuddy.v2
import org.junit.Assert.*
import org.junit.Test
class SupplySamplerTest {
 @Test fun knownFutureQueueAndWriteTimingRemainVisible(){
  var boot=0L;var head=0L;var count=0;val rows=mutableListOf<SupplyMetric>()
  val s=TrackSupplySampler({boot},{count},{head},rows::add);s.seed(0,2400)
  s.poll(SupplyPoint.AFTER_REFILL,2400,4800,0,false)
  s.write(120,2400,5,7);s.write(0,100,8,9);boot=60;head=1200;count=1
  s.poll(SupplyPoint.BEFORE_REFILL,2400,4800,0,false)
  val e=rows.single();assertTrue(e.valid);assertEquals(1,e.delta);assertEquals(4800,e.previousQueueEnd)
  assertEquals(1,e.partialWrites);assertEquals(1,e.zeroWrites);assertEquals(8,e.writeBefore);assertEquals(9,e.writeAfter)
  assertEquals(1200,e.headAfter);assertEquals(2400,e.written);assertEquals(4800,e.queueEnd)
 }
 @Test fun getterWindowCrossingTailIsExplicitlyAmbiguous(){
  var boot=0L;var reads=0;val rows=mutableListOf<SupplyMetric>()
  val s=TrackSupplySampler({boot},{boot+=3;1},{if(reads++==0)1200 else 2400},rows::add)
  s.seed(0,2400);s.poll(SupplyPoint.CONTENT_CONFIRMED,2400,2400,0,false,true)
  val e=rows.single();assertEquals(1200,e.headBefore);assertEquals(2400,e.headAfter);assertEquals(3,e.afterBoot-e.beforeBoot)
  assertFalse(e.headAfter<2400) // Cannot call this a proven interior event.
 }
 @Test fun incrementAfterCountBeforeLastHeadStaysInsideNextConservativeWindow(){
  var time=0L;var count=0;var calls=0;var physicalHead=100L;val rows=mutableListOf<SupplyMetric>()
  val s=TrackSupplySampler({time},{count},{
   calls++
   if(calls==2){time=10;count=1;physicalHead=1000;time=20}
   physicalHead
  },rows::add)
  s.seed(0,2400);s.poll(SupplyPoint.BEFORE_REFILL,2400,4800,0,false)
  assertTrue(rows.isEmpty()) // First count returned0; the increment happened before its second head.
  time=100;physicalHead=1200;s.poll(SupplyPoint.BEFORE_REFILL,2400,4800,0,false)
  val e=rows.single();assertEquals(0,e.previousBoot);assertEquals(100,e.previousHead)
  assertTrue(e.previousBoot<=10 && e.previousHead<=500 && e.headAfter>=500)
  assertEquals(1,e.delta);assertTrue(e.valid)
 }
 @Test fun seedCountHasNoInventedTimeOrHeadLowerBound(){
  var time=100L;val rows=mutableListOf<SupplyMetric>()
  val s=TrackSupplySampler({time},{1},{1200},rows::add);s.seed(0,2400)
  time=200;s.poll(SupplyPoint.AFTER_REFILL,2400,2400,0,false)
  val e=rows.single();assertEquals(-1,e.previousBoot);assertEquals(-1,e.previousHead)
  assertTrue(e.format().contains("supply_lower_bound_known=false"))
 }
 @Test fun samplingAndIncrementRowsStayBoundedWithTerminalSummary(){
  var boot=0L;var count=0;var reads=0;val rows=mutableListOf<SupplyMetric>()
  val s=TrackSupplySampler({boot},{reads++;count},{0},rows::add);s.seed(0,2400)
  s.poll(SupplyPoint.AFTER_REFILL,2400,2400,0,false);boot=49;s.poll(SupplyPoint.AFTER_REFILL,2400,2400,0,false);assertEquals(1,reads)
  for(i in 1..10){boot=i*50L;count=i;s.poll(SupplyPoint.BEFORE_REFILL,2400,2400,0,false)}
  assertEquals(4,rows.size);assertEquals(10,s.last!!.changes);assertEquals(4,s.last!!.rows)
 }
 @Test fun resetOrUnavailableCountersAreNotReportedAsZeroGaps(){
  var boot=0L;var count=2;val rows=mutableListOf<SupplyMetric>()
  val s=TrackSupplySampler({boot},{count},{0},rows::add);s.seed(2,2400)
  count=1;s.poll(SupplyPoint.END,2400,2400,0,false,true);assertFalse(s.last!!.valid);assertEquals(1,s.last!!.readFailures)
  boot=60;count=-1;s.poll(SupplyPoint.END,2400,2400,0,false,true);assertFalse(s.last!!.valid);assertEquals(2,s.last!!.readFailures);assertTrue(rows.isEmpty())
 }
 @Test fun numericVocabularyIsClosedAndObserverThrowsAreIsolated(){
  val s=TrackSupplySampler({0},{1},{0},{error("observer")});s.seed(0,2400)
  s.poll(SupplyPoint.END,2400,2400,0,false,true)
  val keys=s.last!!.format().trim().split(' ').map{it.substringBefore('=')}.toSet()
  assertEquals(setOf("supply_point","previous_sample_boot_ms","sample_before_boot_ms","sample_after_boot_ms","previous_head","previous_written","previous_queue_end","sample_head_before","sample_head_after","sample_written","sample_queue_end","sample_native_base","sample_pending_frames","previous_underruns","sample_underruns","underrun_delta","supply_lower_bound_known","supply_valid","supply_suspended","last_write_before_boot_ms","last_write_after_boot_ms","last_write_frames","zero_writes","partial_writes","observed_changes","increment_rows","supply_read_failures"),keys)
 }
}
