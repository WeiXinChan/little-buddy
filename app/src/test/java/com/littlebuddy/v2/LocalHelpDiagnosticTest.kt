package com.littlebuddy.v2

import com.littlebuddy.v2.parent.PinDiagnostic
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalHelpDiagnosticTest {
    @Test fun onlyAcceptedScopedHelpEmitsOneTypedFailure() {
        val id = "a".repeat(32)
        val physical = PinDiagnostic.Scope(3, 7, 0)
        val rows = mutableListOf<PinDiagnostic.RuntimeEvent>()
        val gate = LocalHelpScope()
        fun frame(session: String=id, turn: Long=4, epoch: Long=2, revision: Long=6,
            reason: String?="content_blocked", code: String="safety"): JSONObject {
            val event = JSONObject().put("session",session).put("turn",turn).put("epoch",epoch)
                .put("revision",revision).put("code",code)
            if (reason != null) event.put("local_help",JSONObject().put("v",1)
                .put("prompt_id","safety_support_v1").put("reason",reason))
            return event
        }
        PinDiagnostic.installRuntime { rows.add(it) }
        try {
            gate.bind(id,4,2,6)
            for (bad in listOf(frame(session="b".repeat(32)), frame(epoch=1), frame(turn=3),
                frame(revision=5), frame(reason="raw text"), frame(reason=null), frame(code="voice"))) {
                assertNull(gate.acceptLocalHelpFailure(bad,2,6,physical))
            }
            assertTrue(rows.isEmpty())
            LocalHelpReason.entries.forEachIndexed { i, reason ->
                val turn = 4L+i
                gate.bind(id,turn,2,6)
                val wire = frame(turn=turn,reason=reason.name.lowercase())
                assertEquals(reason,gate.acceptLocalHelpFailure(wire,2,6,physical))
                assertNull(gate.acceptLocalHelpFailure(wire,2,6,physical))
                val row = rows.last()
                assertEquals(physical,row.scope)
                assertEquals(PinDiagnostic.AcceptedHelp(PinDiagnostic.HelpReason.valueOf(reason.name),2,turn,6),row.acceptedHelp)
                assertEquals(PinDiagnostic.FailSource.SERVER_SAFETY,row.source)
            }
            assertEquals(2,rows.size)
        } finally { PinDiagnostic.installRuntime(null) }
    }
}
