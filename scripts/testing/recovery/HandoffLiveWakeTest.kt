package com.littlebuddy.v2
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

class HandoffLiveWakeTest {
    private class Rig {
        var now=100000L;var allowed=true;var connects=0;var errors=0;var imported=0
        val jobs=ArrayDeque<Runnable>();val client=VoiceClient()
        val handoff=RecoveryHandoff({now},{jobs.add(it);true},{allowed},{connects++},{},{errors++},{imported++})
        val first=WakeBoundary(now,320,640,20)
        init {handoff.stageWake(first);handoff.wake(first);assertTrue(handoff.ready(client));drain();assertEquals(RecoveryHandoff.State.LIVE,handoff.state)}
        fun drain(){while(jobs.isNotEmpty())jobs.removeFirst().run()}
        fun next():WakeBoundary {client.idleSerial++;now+=100;return WakeBoundary(now,client.idleSerial*1600+320,client.idleSerial*1600+640,client.idleSerial*100+20)}
    }
    @Test fun localImportLiveIdleSecondThirdWakeKeepCoordinatesWithoutReconnectOrReimport() {
        val r=Rig()
        repeat(2) {
            val b=r.next()
            val worker=Thread{r.handoff.stageWake(b)};worker.start();worker.join(1000);assertFalse(worker.isAlive)
            assertEquals(it+1,r.client.wakes.size) // worker stages only; consumer stays on owner
            r.handoff.wake(b);r.handoff.wake(b);r.handoff.stageWake(b);r.handoff.wake(b)
            assertEquals(b,r.client.boundaries.last())
        }
        assertEquals(3,r.client.wakes.size);assertEquals(1,r.connects)
        assertEquals(1,r.imported);assertEquals(1,r.client.imports);assertEquals(1,r.client.importEnds)
        assertEquals(0,r.errors);assertEquals(0,r.handoff.retainedSamples())
    }
    @Test fun idleGenerationChangeAndOldBoundaryCannotWakeNewScope() {
        val r=Rig();val old=r.next();r.handoff.stageWake(old)
        val current=r.next();r.handoff.wake(old);assertEquals(1,r.client.wakes.size)
        r.handoff.stageWake(current);r.handoff.wake(old);assertEquals(1,r.client.wakes.size)
        r.handoff.wake(current);assertEquals(2,r.client.wakes.size)
        r.client.idleSerial++
        r.handoff.stageWake(old);r.handoff.wake(old);r.handoff.wake(r.first)
        assertEquals(2,r.client.wakes.size);assertEquals(0,r.errors)
    }
    @Test fun cancelOrPermissionLossBetweenWorkerAndOwnerCannotForwardOrReimport() {
        for(cancel in listOf(true,false)) {
            val r=Rig();val b=r.next();r.handoff.stageWake(b)
            if(cancel)r.handoff.cancel() else r.allowed=false
            r.handoff.wake(b);r.drain()
            assertEquals(1,r.client.wakes.size);assertEquals(1,r.connects);assertEquals(1,r.imported)
            assertEquals(RecoveryHandoff.State.CANCELLED,r.handoff.state)
            assertEquals(if(cancel)0 else 1,r.errors)
        }
    }
    @Test fun liveWakePreservesOldCaptureBootEvenWhenOwnerRunsLate() {
        val r=Rig();val b=r.next();r.handoff.stageWake(b);r.now+=16000
        r.handoff.wake(b)
        assertEquals(b,r.client.boundaries.last()) // VoiceClient must enforce original deadline, never now.
        assertEquals(1,r.client.imports);assertEquals(1,r.imported)
    }
}
