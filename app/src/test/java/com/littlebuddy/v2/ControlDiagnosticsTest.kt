package com.littlebuddy.v2

import com.littlebuddy.v2.parent.PinDiagnostic as D
import com.littlebuddy.v2.parent.ConfigurationEventBudget
import org.junit.Assert.*
import org.junit.After
import org.junit.Test

class ControlDiagnosticsTest {
    @After fun reset(){D.installRuntime(null)}
    @Test fun closeCodesAreClosedVocabulary() {
        assertEquals(D.CloseKind.ABSENT,D.closeKind(null))
        assertEquals(D.CloseKind.NORMAL,D.closeKind(1000))
        assertEquals(D.CloseKind.RESTART,D.closeKind(1012))
        assertEquals(D.CloseKind.OTHER,D.closeKind(4999))
        assertEquals(D.CloseKind.OTHER,D.closeKind(Int.MIN_VALUE))
    }
    @Test fun fieldsCannotCarryReasonIntentOrIdentity() {
        val text=D.controlFields(D.RuntimeEvent(D.RuntimeStage.SOCKET_CLOSE,D.Scope(1,2,3),
            closePresent=true,closeKind=D.closeKind(4999),protocolReady=false,
            controlEpoch=7,controlRevision=8,controlSeq=9))
        assertTrue(text.contains("close_kind=OTHER"));assertFalse(text.contains("4999"))
        val keys=text.split(" ").map{it.substringBefore("=")}.toSet()
        assertEquals(setOf("close_present","close_kind","close_callback","protocol_ready","output_cause",
            "control_epoch","control_revision","control_seq","binding_present","output_suspended"),keys)
    }
    @Test fun beforeReadyAndReadyAreNotInferredFromCloseCode() {
        for(ready in listOf(false,true)) {
            val e=D.RuntimeEvent(D.RuntimeStage.SOCKET_CLOSE,D.Scope(1,0,1),closePresent=true,
                closeKind=D.closeKind(1000),protocolReady=ready)
            assertTrue(D.controlFields(e).contains("protocol_ready=$ready"))
        }
    }
    @Test fun causalReceiptKeepsPreMigrationScope() {
        val e=D.RuntimeEvent(D.RuntimeStage.OUTPUT_CONTROL,D.Scope(1,0,1),
            outputCause=D.OutputCause.SERVER_UNKNOWN,controlEpoch=2,controlRevision=5,controlSeq=18,
            bindingPresent=true,outputSuspended=true)
        val t=D.controlFields(e)
        assertTrue(t.contains("output_cause=SERVER_UNKNOWN"));assertTrue(t.contains("control_epoch=2"))
        assertEquals(D.Scope(1,0,1),e.scope)
    }
    @Test fun sinkFailureCannotBlockCancellation() {
        D.installRuntime{throw IllegalStateException("private diagnostic failure")}
        var cleaned=false
        D.runtime(D.RuntimeEvent(D.RuntimeStage.OUTPUT_CONTROL,D.Scope(),outputCause=D.OutputCause.CLIENT_CLOSE))
        cleaned=true
        assertTrue(cleaned)
    }
    @Test fun controlReservationFiniteAndDoesNotConsumeFailureOrPhase() {
        for(config in listOf(false,true)) {
            val b=ConfigurationEventBudget(config)
            var general=0;while(b.general())general++
            assertEquals(if(config)26 else 122,general)
            repeat(16){assertTrue(b.control())};assertFalse(b.control())
            repeat(2){assertTrue(b.failure())};assertFalse(b.failure())
            repeat(48){assertTrue(b.phase())};assertFalse(b.phase())
            // Other reservations unchanged: critical16,operation32,help4,stop8,retire8,configuration96.
            val total=general+16+2+48+16+32+4+8+8+(if(config)96 else 0)
            assertEquals(256,total)
        }
    }
}
