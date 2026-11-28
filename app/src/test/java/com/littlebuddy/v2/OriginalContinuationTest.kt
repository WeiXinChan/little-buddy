package com.littlebuddy.v2

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OriginalContinuationTest {
    private val scope=ManagementScope("a".repeat(32),0,1,1)
    private val binding=Binding(1,"fixture-player",1)
    private fun offer(phase:String="bound",wait:Any=4000)=JSONObject().put("r11_ticket","T".repeat(43)).put("r11_wait_ms",wait)
        .put("r11_phase",phase).put("session",scope.session).put("turn",0).put("epoch",1).put("revision",1).put("stream",if(phase=="probe")-1 else 1).put("head",0)
    private fun resumed(phase:String="bound",head:Long=720)=JSONObject().put("v",2).put("type","resumed").put("phase",phase).put("session",scope.session)
        .put("turn",0).put("epoch",1).put("revision",1).put("stream",if(phase=="probe")-1 else 1).put("head",head).put("next_seq",7).put("next_ack_seq",if(phase=="probe")0 else 2)
    private fun rejects(action:()->Unit){try{action();fail("expected refusal")}catch(_:IllegalArgumentException){}}
    private fun ready(gate:OriginalContinuation){gate.checkpoint(offer(),scope,binding,6000,900);gate.queued(binding,960);gate.heard(PlaybackAck(binding,"part",720))}
    @Test fun midSentenceKeepsRealHeadAndOriginalAbsoluteDeadline(){
        var time=1000L;val gate=OriginalContinuation{time};ready(gate)
        time=2500;val request=gate.begin(scope,binding,720)!!
        assertEquals(720,request.getLong("head"));assertEquals("bound",request.getString("phase"));assertEquals(5000,gate.deadline)
        time=4500;val proof=gate.accepted(resumed(),9,2)
        assertEquals(5000,proof.deadline);assertEquals(720,proof.head);assertEquals(binding,proof.binding)
        gate.checkpoint(offer(),scope,binding,6000,900)
        assertNull(gate.begin(scope,binding,0))
    }
    @Test fun expiredAndUnverifiedNewerNativeHeadCannotResume(){
        var time=1000L;val gate=OriginalContinuation{time};ready(gate)
        assertNull(gate.begin(scope,binding,721));time=5000;assertNull(gate.begin(scope,binding,720))
        time=1000;gate.reset();gate.checkpoint(offer(),scope,binding,6000,900);gate.queued(binding,480)
        assertNull(gate.begin(scope,binding,0)) // Outstanding PCM without any native evidence is ambiguous.
    }
    @Test fun staleOwnerOrBindingCannotAcquire(){
        val gate=OriginalContinuation{1000};ready(gate)
        assertNull(gate.begin(scope.copy(revision=2),binding,720));assertNull(gate.begin(scope,binding.copy(stream=2),720))
        assertNotNull(gate.begin(scope,binding,720))
    }
    @Test fun acceptedMustMatchOriginalFieldsAndCannotInventSequence(){
        val gate=OriginalContinuation{1000};ready(gate);gate.begin(scope,binding,720)
        for(field in listOf("turn","epoch","revision","stream","head"))rejects{gate.accepted(resumed().put(field,999),9,2)}
        rejects{gate.accepted(resumed().put("session","b".repeat(32)),9,2)}
        rejects{gate.accepted(resumed().put("phase","probe"),9,2)}
        rejects{gate.accepted(resumed().put("next_seq",10),9,2)}
        rejects{gate.accepted(resumed().put("next_ack_seq",3),9,2)}
        rejects{gate.accepted(resumed().put("extra",true),9,2)}
        assertTrue(gate.waiting)
    }
    @Test fun exactTypesAndBoundsRequired(){
        val gate=OriginalContinuation{1000}
        for(wait in listOf<Any>(true,0,-1,15001,1.5,"4000"))rejects{gate.checkpoint(offer(wait=wait),scope,binding,6000,900)}
        rejects{gate.checkpoint(offer().put("r11_ticket","arbitrary"),scope,binding,6000,900)}
        rejects{gate.checkpoint(offer().put("r11_phase","arbitrary"),scope,binding,6000,900)}
    }
    @Test fun probeContinuationSpendsSameRequestAcrossStopAndBind(){
        val gate=OriginalContinuation{1000};gate.checkpoint(offer("probe"),scope,null,6000,900)
        assertTrue(gate.freezesInput);assertNotNull(gate.begin(scope,null,0))
        val proof=gate.accepted(resumed("probe",0),9,0);assertNull(proof.binding);assertEquals(1L,gate.followingRevision)
        gate.finish();assertTrue(gate.freezesInput) // Silence cannot become another original input after reply_end.
        val migrated=scope.copy(epoch=2)
        gate.checkpoint(offer().put("epoch",2),migrated,binding.copy(epoch=2),6000,900)
        assertNull(gate.begin(migrated,binding.copy(epoch=2),0))
        gate.clear();assertFalse(gate.freezesInput)
    }
    @Test fun controlSendInvalidatesAmbiguousCheckpointAndLeaseNeverExtends(){
        var time=1000L;val gate=OriginalContinuation{time};gate.checkpoint(offer("probe"),scope,null,10000,900)
        assertEquals(5000,gate.deadline);gate.sent("seal");assertNull(gate.begin(scope,null,0))
        time=2000;gate.checkpoint(offer(),scope,binding,10000,900);assertEquals(5000,gate.deadline)
        gate.discardOffer();assertNull(gate.begin(scope,binding,0))
        gate.checkpoint(offer("endpoint"),scope,null,10000,900);assertNull(gate.begin(scope,null,0))
    }
}
